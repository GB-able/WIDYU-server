package com.widyu.location.realtime.application;

import com.widyu.global.entity.Status;
import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.global.util.GeoUtils;
import com.widyu.location.parentlocation.repository.ParentLocationRepository;
import com.widyu.location.realtime.dto.LocationFreshness;
import com.widyu.location.realtime.dto.LocationSource;
import com.widyu.location.realtime.dto.LocationUpdateRequest;
import com.widyu.location.realtime.dto.LocationUpdateResponse;
import com.widyu.location.realtime.dto.StayInfo;
import com.widyu.location.stay.SeniorStayState;
import com.widyu.location.stay.application.SeniorStayStateService;
import com.widyu.member.Member;
import com.widyu.member.SeniorProfile;
import com.widyu.member.repository.SeniorProfileRepository;
import com.widyu.parentlocation.ParentLocation;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 위치 한 건의 판정 트랜잭션(LLD-0141, LLD-0142): 시니어 확인, 체류와 안전구역 판정, 상태 행 변경, 이탈, 복귀 알림 Outbox.
 * 이 메서드가 돌려줄 때 트랜잭션이 커밋되고 커넥션이 반납된다. Redis 반영과 방송은 호출자가 그 뒤에 한다(LLD-0121).
 *
 * <p>호출자({@link LocationIngestService})는 트랜잭션 없이 부르므로 {@code REQUIRED}가 늘 새 트랜잭션을 연다. 알림 리스너는
 * 동기 {@code @EventListener}로 같은 트랜잭션에 Outbox를 넣어 상태와 함께 커밋, 롤백된다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LocationJudgeService {

    private static final double STAY_RADIUS_METERS = 30.0; // 30m 이내면 같은 위치
    private static final double SAFE_ZONE_RADIUS_METERS = 75.0; // 안전구역 반경 75m (지름 150m)

    private final SeniorProfileRepository seniorProfileRepository;
    private final ParentLocationRepository parentLocationRepository;
    private final SeniorStayStateService stayStateService;
    private final SafeZoneAlertService safeZoneAlertService;

    /**
     * 안심구역 안에 있던 어르신이 밖으로 찍힌 뒤 이탈로 확정하기까지 기다리는 시간(LLD-0192). 이보다 짧은 GPS 튐은 알리지
     * 않는다. 0이면 기다리지 않는다.
     */
    @Value("${location.safe-zone.exit-confirm-sec:60}")
    private long exitConfirmSec;

    /** 실시간에 반영하지 않은 위치도 시니어가 보낸 것인지 확인한다. 짧은 읽기 트랜잭션에서 끝낸다(LLD-0143). */
    @Transactional(readOnly = true)
    public void requireSenior(Long memberId) {
        if (!seniorProfileRepository.existsByMemberId(memberId)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "존재하지 않는 시니어입니다.");
        }
    }

    @Transactional
    public LocationUpdateResponse judge(LocationUpdateRequest request, long receivedAtMs) {
        Long memberId = request.memberId();
        SeniorProfile seniorProfile = seniorProfileRepository.findByMemberId(memberId)
                .orElseThrow(() -> new BusinessException(ErrorCode.BAD_REQUEST, "존재하지 않는 시니어입니다."));
        Member seniorMember = seniorProfile.getMember();
        // 탈퇴 커밋 뒤 우편함에 남아 있던 위치는 체류 상태와 최신 위치를 다시 만들지 않게 거절한다(LLD-0186).
        // 커밋과 겹쳐 이미 판정을 지난 위치가 남기는 값은 4분마다 도는 비활성 회원 정리(refreshLocationTtl)가 지운다.
        if (seniorMember.getStatus() != Status.ACTIVE) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "탈퇴했거나 이용이 정지된 시니어입니다.");
        }

        // 커밋한 판정에 이미 반영한 위치보다 먼저(또는 같은 순간에) 잰 다른 측정이다. 커밋 뒤 Redis 최신 위치 쓰기가
        // 실패해 Redis 순서 검사를 통과한 옛 위치라, 판정도 최신 위치 반영도 하지 않고 생략으로 답한다(LLD-0218).
        SeniorStayState current = stayStateService.find(memberId).orElse(null);
        if (current != null && current.isChangedAfter(request.deviceId(), request.sessionId(), request.seq(),
                request.tsMs(), receivedAtMs)) {
            log.debug("판정 생략(판정에 반영한 위치보다 먼저 잰 위치) - memberId: {}", memberId);
            return LocationUpdateResponse.received(memberId, request.resolvedLatitude(), request.resolvedLongitude(),
                    LocationFreshness.of(request.tsMs(), receivedAtMs, LocationSource.REQUEST,
                            System.currentTimeMillis()));
        }

        StayInfo stayInfo = decideStay(current, request, seniorMember, receivedAtMs);

        return LocationUpdateResponse.of(
                memberId,
                seniorMember.getName(),
                seniorMember.getProfileImage(),
                request.resolvedLatitude(),
                request.resolvedLongitude(),
                stayInfo.zoneChangedAt(),
                stayInfo.locationType(),
                stayInfo.locationName(),
                LocationFreshness.of(request.tsMs(), receivedAtMs, LocationSource.LATEST, System.currentTimeMillis())
        );
    }

    /**
     * 체류 정보 계산과 체류, 안전구역 상태 저장(LLD-0141). {@code current}는 잠그지 않고 읽은 상태 행이다(없으면 null).
     * - 체류 지점에서 30m 이내면 기존 체류를 유지하고 상태 행을 쓰지도 잠그지도 않는다.
     * - 30m 넘게 움직였으면 행을 잠그고 최신 값으로 다시 판정한 뒤 새 체류로 바꾼다.
     * - 안전구역(HOME, OTHER) 75m 반경 내면 해당 타입, 아니면 null.
     * - 응답의 체류 시간은 안전구역 상태가 바뀐 시각부터 센다. 같은 구역 안이나 밖의 이동으로는 새로 세지 않는다(LLD-0191).
     * - 안전구역 이탈, 복귀 알림은 상태 행의 30분 묶음으로 정하고, 알림 Outbox는 같은 트랜잭션에 들어간다.
     * - 안전구역 안에서 밖으로 찍히면 바로 옮기지 않고 {@link #exitConfirmSec} 동안 계속 밖일 때 이탈로 확정한다. 그 전에
     *   다시 안으로 찍히면 아무 알림 없이 확정 대기만 지운다(LLD-0192).
     *
     * - 이 행을 마지막으로 바꾼 위치와 같은 측정은 다시 판정하지 않는다. 커밋 뒤 Redis 최신 위치 쓰기가 실패해 같은 위치가
     *   재전송돼도 상태와 확정 대기가 바뀌지 않고, 호출자가 최신 위치 반영만 다시 한다. 그보다 먼저 잰 위치는 {@link #judge}가
     *   이 메서드 전에 거른다(LLD-0218).
     *
     * <p>같은 회원의 처리는 JVM 순서 잠금이 한 번에 하나씩 보내고, DB 행 잠금은 상태를 바꾸는 순간의 마지막 방어선이다.
     */
    private StayInfo decideStay(SeniorStayState current, LocationUpdateRequest request, Member member,
                                long receivedAtMs) {
        Long memberId = member.getId();
        Double newLat = request.resolvedLatitude();
        Double newLng = request.resolvedLongitude();
        if (isSettled(current, request, receivedAtMs)) {
            log.debug("판정 생략(같은 자리이거나 이미 반영한 위치) - memberId: {}", memberId);
            return StayInfo.from(current);
        }

        SeniorStayState locked = stayStateService.lockForChange(memberId).orElse(null);
        if (isSettled(locked, request, receivedAtMs)) {
            return StayInfo.from(locked);
        }

        List<ParentLocation> safeZones = parentLocationRepository.findAllByMember(member);
        ParentLocation matchedZone = findSafeZone(safeZones, newLat, newLng);
        String locationType = locationTypeOf(matchedZone);
        String locationName = locationNameOf(matchedZone);
        // DATETIME(6)에 저장되는 정밀도로 자른다. Linux의 now()는 나노초까지 있어, 자르지 않으면 이 응답의 체류 시작 시각과
        // 다음 조회(DB에서 읽은 값)가 1마이크로초 미만으로 어긋난다.
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);

        String previousLocationType = null;
        if (locked == null) {
            SeniorStayState first = SeniorStayState.start(memberId, newLat, newLng, now, locationType, locationName);
            markChangedBy(first, request, receivedAtMs);
            locked = stayStateService.create(first);
        } else {
            // 여기서부터는 모든 경로(대기 시작과 유지, 취소, 이동)가 행을 쓴다.
            markChangedBy(locked, request, receivedAtMs);
            previousLocationType = locked.getLocationType();
            boolean leavingZone = previousLocationType != null && locationType == null;
            if (leavingZone && locked.holdExit(now, Duration.ofSeconds(exitConfirmSec))) {
                log.debug("안심구역 이탈 확정 대기 - memberId: {}", memberId);
                return StayInfo.from(locked);
            }
            if (!leavingZone && isSameStay(locked, newLat, newLng)) {
                // 이탈 확정 대기 중 다시 안심구역 안 같은 자리로 찍혔다. 대기만 지우고 체류는 그대로 둔다.
                locked.cancelExitHold();
                return StayInfo.from(locked);
            }
            locked.moveTo(newLat, newLng, now, locationType, locationName, !safeZones.isEmpty());
        }
        safeZoneAlertService.handleSafeZoneTransition(locked, previousLocationType, locationType, now);
        log.debug("새로운 위치로 이동 - memberId: {}, 위치 타입: {}", memberId, locationType);
        return StayInfo.from(locked);
    }

    /**
     * 판정 없이 끝낼지. 이미 반영한 위치나 그보다 먼저 잰 위치(LLD-0218), 또는 같은 자리이고 이탈 확정을 기다리지 않는
     * 위치다. 확정 대기 중에는 같은 자리여도 확정 검사를 해야 한다(LLD-0192).
     */
    private static boolean isSettled(SeniorStayState state, LocationUpdateRequest request, long receivedAtMs) {
        if (state == null) {
            return false;
        }
        if (state.isChangedAtOrAfter(request.deviceId(), request.sessionId(), request.seq(), request.tsMs(),
                receivedAtMs)) {
            return true;
        }
        return isSameStay(state, request.resolvedLatitude(), request.resolvedLongitude())
                && state.getPendingExitSince() == null;
    }

    /** 이 위치가 행을 바꿨다고 남긴다. 재전송은 측정 식별자로, 먼저 잰 위치는 순서 시각으로 알아본다(LLD-0218). */
    private static void markChangedBy(SeniorStayState state, LocationUpdateRequest request, long receivedAtMs) {
        state.markChangedBy(request.deviceId(), request.sessionId(), request.seq(), request.tsMs(), receivedAtMs);
    }

    private static boolean isSameStay(SeniorStayState state, Double newLat, Double newLng) {
        return state != null && GeoUtils.isWithinRadius(
                state.getLatitude(), state.getLongitude(), newLat, newLng, STAY_RADIUS_METERS);
    }

    /** 등록된 안전구역(HOME, OTHER) 중 75m 반경 안에 든 첫 구역. 없으면 null. */
    private static ParentLocation findSafeZone(List<ParentLocation> safeZones, Double lat, Double lng) {
        for (ParentLocation safeZone : safeZones) {
            if (GeoUtils.isWithinRadius(
                    lat, lng, safeZone.getLatitude(), safeZone.getLongitude(), SAFE_ZONE_RADIUS_METERS)) {
                return safeZone;
            }
        }
        return null;
    }

    private static String locationTypeOf(ParentLocation matchedZone) {
        if (matchedZone == null) {
            return null;
        }
        return matchedZone.getLocationType().name();
    }

    private static String locationNameOf(ParentLocation matchedZone) {
        if (matchedZone == null) {
            return null;
        }
        return matchedZone.getName();
    }
}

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

        StayInfo stayInfo = decideStay(request.resolvedLatitude(), request.resolvedLongitude(), seniorMember);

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
     * 체류 정보 계산과 체류, 안전구역 상태 저장(LLD-0141).
     * - 체류 지점에서 30m 이내면 기존 체류를 유지하고 상태 행을 쓰지도 잠그지도 않는다.
     * - 30m 넘게 움직였으면 행을 잠그고 최신 값으로 다시 판정한 뒤 새 체류로 바꾼다.
     * - 안전구역(HOME, OTHER) 75m 반경 내면 해당 타입, 아니면 null.
     * - 응답의 체류 시간은 안전구역 상태가 바뀐 시각부터 센다. 같은 구역 안이나 밖의 이동으로는 새로 세지 않는다(LLD-0191).
     * - 안전구역 이탈, 복귀 알림은 상태 행의 30분 묶음으로 정하고, 알림 Outbox는 같은 트랜잭션에 들어간다.
     * - 안전구역 안에서 밖으로 찍히면 바로 옮기지 않고 {@link #exitConfirmSec} 동안 계속 밖일 때 이탈로 확정한다. 그 전에
     *   다시 안으로 찍히면 아무 알림 없이 확정 대기만 지운다(LLD-0192).
     *
     * <p>같은 회원의 처리는 JVM 순서 잠금이 한 번에 하나씩 보내고, DB 행 잠금은 상태를 바꾸는 순간의 마지막 방어선이다.
     */
    private StayInfo decideStay(Double newLat, Double newLng, Member member) {
        Long memberId = member.getId();
        SeniorStayState current = stayStateService.find(memberId).orElse(null);
        if (isSettledSameStay(current, newLat, newLng)) {
            log.debug("같은 위치 유지 - memberId: {}", memberId);
            return StayInfo.from(current);
        }

        SeniorStayState locked = stayStateService.lockForChange(memberId).orElse(null);
        if (isSettledSameStay(locked, newLat, newLng)) {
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
            locked = stayStateService.create(
                    SeniorStayState.start(memberId, newLat, newLng, now, locationType, locationName));
        } else {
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

    /** 같은 자리이고 이탈 확정을 기다리지 않으면 판정 없이 끝낸다. 확정 대기 중에는 같은 자리여도 확정 검사를 해야 한다. */
    private static boolean isSettledSameStay(SeniorStayState state, Double newLat, Double newLng) {
        return isSameStay(state, newLat, newLng) && state.getPendingExitSince() == null;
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

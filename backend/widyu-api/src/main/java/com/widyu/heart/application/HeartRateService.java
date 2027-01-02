package com.widyu.heart.application;

import com.widyu.fcm.application.degraded.DegradedEmergencyAlertService;
import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.global.properties.SensorProperties;
import com.widyu.heart.application.HeartRateAnomalyDetector.DetectionResult;
import com.widyu.heart.HeartRateEmergency;
import com.widyu.heart.HeartRateEvent;
import com.widyu.heart.HeartRateFreshness;
import com.widyu.heart.HeartRateResult;
import com.widyu.heart.dto.request.HeartRateSingleRequest;
import com.widyu.heart.dto.response.EmergencyEventResponse;
import com.widyu.heart.dto.response.EmergencyHistoryResponse;
import com.widyu.heart.dto.response.HeartGraphCurrentResponse;
import com.widyu.heart.dto.response.HeartGraphPageResponse;
import com.widyu.heart.dto.response.HeartGraphResponse;
import com.widyu.heart.dto.response.HeartRateEventResponse;
import com.widyu.heart.dto.response.HeartRateStatusResponse;
import com.widyu.heart.dto.response.RecentEmergencyResponse;
import com.widyu.heart.repository.HeartRateEmergencyRepository;
import com.widyu.heart.repository.HeartRateEventRepository;
import com.widyu.heart.repository.HeartRateResultRepository;
import com.widyu.member.MemberType;
import com.widyu.member.repository.MemberRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
public class HeartRateService {

    /** 사이클 시작 이전으로 더 보여줄 구간. 이상해지기 직전의 정상 심박을 함께 보여주기 위한 여유다. */
    private static final Duration GRAPH_LEAD_IN = Duration.ofMinutes(5);

    /**
     * 위급상황 사이클 유지 시간. 위험이 감지되면 그 시점부터 이 시간만큼 위험 상태를 유지하고,
     * 그 안에 다시 감지되면 마지막 감지 시각 기준으로 연장된다. 그래프 조회 범위를 정하는 데 쓴다.
     * "마지막 감지 + 5분"과 "최근 5분 내 감지 존재"는 동치이므로 사이클 상태를 따로 저장하지 않는다.
     */
    private static final Duration EMERGENCY_CYCLE_WINDOW = Duration.ofMinutes(5);

    /** 위급상황 감지 여부 조회 범위. 사이클과 무관하게 이 구간에 기록이 있으면 감지된 것으로 본다. */
    private static final Duration RECENT_EMERGENCY_WINDOW = Duration.ofMinutes(15);

    private final HeartRateAnomalyDetector heartRateAnomalyDetector;
    private final HeartRatePersistenceService heartRatePersistenceService;
    private final HeartRateResultRepository heartRateResultRepository;
    private final HeartRateEventRepository heartRateEventRepository;
    private final HeartRateEmergencyRepository heartRateEmergencyRepository;
    private final MemberRepository memberRepository;
    private final DegradedEmergencyAlertService degradedEmergencyAlertService;
    private final SensorProperties sensorProperties;

    /** 「지금」을 정하는 시계. 테스트가 시각을 고정할 수 있게 필드로 둔다. */
    private Clock clock = Clock.systemDefaultZone();

    /** 실시간 재생 조회가 지금에서 이만큼 앞선 샘플을 고른다. 워치 묶음이 서버에 저장되기까지의 지연을 덮는다(LLD-0198). */
    @Value("${heart.status.live-delay}")
    private Duration liveDelay;

    /**
     * 측정값 1건을 수신 즉시 판정·저장한다(LLD-0023). DB 접근이 실패하면 AI 판정만으로 응답하고 위급이면
     * DB 없이 보호자에게 알린다(LLD-0086 5.2). 이 메서드에 @Transactional을 붙이지 않는다. 붙이면 catch 지점이
     * 롤백 전용 트랜잭션 안이 되어 응답 뒤 커밋에서 다시 실패하고, 최신값 쓰기도 커밋 앞으로 돌아간다(LLD-0102).
     *
     * <p>단건에는 착용 정보가 없다. 착용 게이트가 켜져 있으면 착용이 확실하지 않은 것으로 보고 판정하지 않으며,
     * DB 장애 때도 AI 판정만으로 응답하지 않는다(LLD-0126 5.3).
     */
    public HeartRateStatusResponse processHeartRate(Long memberId, HeartRateSingleRequest request) {
        try {
            validateMemberExists(memberId);
            if (heartRateEventRepository.existsByMemberIdAndMeasuredAt(memberId, request.measuredAt())) {
                return findLatestStatus(memberId);
            }
        } catch (DataAccessException | TransactionException exception) {
            return respondWithoutDatabase(memberId, request, null, exception);
        }

        DetectionResult detection = detect(memberId, request);

        HeartRateResult result;
        try {
            result = heartRatePersistenceService.saveMeasurement(
                    memberId,
                    request,
                    detection.status(),
                    detection.emergency()
            );
        } catch (DataIntegrityViolationException exception) {
            // 같은 measured_at 동시 재전송의 UK 충돌은 DB 장애가 아니라 저하 경로로 보내지 않는다(LLD-0087 5.3).
            // 그 UK 충돌이고 먼저 저장한 행이 있으면 순차 재전송과 같은 현재 상태를 준다. 다른 제약 위반은 그대로 던진다(LLD-0089).
            if (HeartEventConflict.storedByConcurrentRequest(
                    exception, heartRateEventRepository, memberId, request.measuredAt())) {
                return findLatestStatus(memberId);
            }
            throw exception;
        } catch (DataAccessException | TransactionException exception) {
            return respondWithoutDatabase(memberId, request, detection, exception);
        }

        // 위급 사건은 저장 트랜잭션이 커넥션을 돌려준 뒤 연다. 요청 하나가 커넥션 두 개를 쥐지 않는다(LLD-0160).
        if (detection.emergency()) {
            heartRatePersistenceService.notifyEmergency(memberId, null, request.measuredAt());
        }
        // 저장 트랜잭션이 커밋된 뒤라 Redis가 실패해도 심박·위급 알림은 남고, 이 호출은 예외를 내지 않는다(LLD-0102).
        heartRatePersistenceService.updateLatestResult(
                memberId, result.getStatus(), result.getHeartRate(), result.getMeasuredAt());
        if (detection.emergency()) {
            // 앱이 주소를 보냈으면 그대로 두고, 비었으면 최신 위치로 채운다. 카카오를 기다려도 최신값은 이미 반영됐다.
            heartRatePersistenceService.fillEmergencyAddress(memberId, request.measuredAt());
        }
        return HeartRateStatusResponse.from(result);
    }

    private DetectionResult detect(Long memberId, HeartRateSingleRequest request) {
        if (wearGateEnabled()) {
            return DetectionResult.notAssessed();
        }
        return heartRateAnomalyDetector.detect(memberId, request.toMeasurement(), request.normalizedContext());
    }

    private boolean wearGateEnabled() {
        return sensorProperties.heartAi() != null && sensorProperties.heartAi().wearGateEnabled();
    }

    /** 측정값은 저장하지 못한 채로 둔다. 로그에는 bpm·AI 응답을 넣지 않는다(#639). */
    private HeartRateStatusResponse respondWithoutDatabase(
            Long memberId, HeartRateSingleRequest request, DetectionResult detection, RuntimeException cause) {
        // 착용 게이트가 켜져 있으면 판정할 수 없으므로 저하 알림 비활성 때처럼 원래 예외를 낸다.
        if (!degradedEmergencyAlertService.enabled() || wearGateEnabled()) {
            throw cause;
        }
        DetectionResult judged = detection;
        if (judged == null) {
            // DB가 이미 실패했으므로 본인 기준 조회와 저장(LLD-0208)을 건너뛰어 위급 알림을 늦추지 않는다.
            judged = heartRateAnomalyDetector.detect(
                    memberId, request.toMeasurement(), request.normalizedContext(), false);
        }
        if (judged.emergency()) {
            degradedEmergencyAlertService.alertWithoutDatabase(memberId, request.measuredAt());
        }
        log.warn("심박 DB 접근 실패, AI 판정만으로 응답: memberId={}, type={}, emergency={}",
                memberId, cause.getClass().getSimpleName(), judged.emergency());
        return HeartRateStatusResponse.of(memberId, judged.status(), request.heartRate(), request.measuredAt());
    }

    /**
     * 최근 30초 안에 잰 값이 없으면 미착용으로 보고 UNKNOWN을 준다. 홈 카드와 같은 기준이다(#1023). 심박은 비우고
     * 측정 시각은 마지막 측정 시각으로 둬 앱이 끊긴 시각을 띄운다. 측정 기록이 없으면 시각도 null이다(#1285).
     */
    public HeartRateStatusResponse getHeartRateStatus(Long memberId) {
        HeartRateStatusResponse latest = findLatestStatus(memberId);
        if (!HeartRateFreshness.isFresh(latest.measuredAt(), LocalDateTime.now(clock))) {
            return HeartRateStatusResponse.unknownSince(memberId, latest.measuredAt());
        }
        return latest;
    }

    /**
     * 보호자가 보면 지연 재생 값을, 그 밖(어르신 본인 등)은 최신값을 준다. 어르신 앱은 이 응답의 판정을 워치 화면에
     * 띄우므로 늦추지 않는다(LLD-0198).
     */
    public HeartRateStatusResponse getHeartRateStatusForViewer(Long viewerId, Long memberId) {
        boolean guardianViewer = memberRepository.findById(viewerId)
                .filter(viewer -> viewer.getType() == MemberType.GUARDIAN)
                .isPresent();
        if (guardianViewer) {
            return getLiveHeartRateStatus(memberId);
        }
        return getHeartRateStatus(memberId);
    }

    /**
     * 워치는 약 5초 묶음으로 보내므로 최신값은 5초마다 한 번 바뀐다. 지금에서 {@link #liveDelay}만큼 앞선 시각 이전에 잰
     * 가장 늦은 샘플을 주면 1초마다 조회할 때 측정 시각이 1초씩 나아간다. 그런 샘플이 없거나 30초보다 오래됐으면
     * (측정을 막 시작했거나 끊겼다 다시 시작함) 최신값과 같은 값을 준다(LLD-0198).
     */
    private HeartRateStatusResponse getLiveHeartRateStatus(Long memberId) {
        LocalDateTime cutoff = LocalDateTime.now(clock).minus(liveDelay);
        // 신선도는 조회가 끝난 뒤 시각으로 본다. 조회가 늦어져 30초를 넘긴 샘플은 최신값 조회로 넘긴다.
        return heartRateEventRepository
                .findFirstByMemberIdAndMeasuredAtLessThanEqualOrderByMeasuredAtDesc(memberId, cutoff)
                .filter(event -> HeartRateFreshness.isFresh(event.getMeasuredAt(), LocalDateTime.now(clock)))
                .map(event -> HeartRateStatusResponse.from(memberId, event))
                .orElseGet(() -> getHeartRateStatus(memberId));
    }

    /** 단건 재전송 응답은 신선도와 무관하게 저장된 최신값을 준다(LLD-0089). */
    private HeartRateStatusResponse findLatestStatus(Long memberId) {
        return heartRateResultRepository.findByMemberId(memberId)
                .map(HeartRateStatusResponse::from)
                .or(() -> heartRateEventRepository.findFirstByMemberIdOrderByMeasuredAtDesc(memberId)
                        .map(event -> HeartRateStatusResponse.from(memberId, event)))
                .orElse(HeartRateStatusResponse.unknown(memberId));
    }

    @Transactional(readOnly = true)
    public RecentEmergencyResponse getRecentEmergency(Long memberId) {
        LocalDateTime since = LocalDateTime.now().minus(RECENT_EMERGENCY_WINDOW);
        boolean detected = heartRateEmergencyRepository.existsByMemberIdAndMeasuredAtAfter(memberId, since);
        return RecentEmergencyResponse.of(detected);
    }

    @Transactional(readOnly = true)
    public HeartGraphPageResponse getHeartGraph(Long memberId) {
        List<EmergencyCycle> cycles = toCycles(heartRateEmergencyRepository.findByMemberIdOrderByMeasuredAtDesc(memberId));
        EmergencyCycle cycle = findActiveCycle(cycles);

        if (cycle == null) {
            return emptyGraph(memberId, HeartGraphResponse::forInitialEmpty, cycles);
        }

        LocalDateTime windowStart = cycle.graphWindowStart();

        List<HeartRateEventResponse> events = heartRateEventRepository
                .findByMemberIdAndMeasuredAtAfterOrderByMeasuredAtAsc(memberId, windowStart)
                .stream()
                .map(HeartRateEventResponse::from)
                .toList();

        HeartRateEventResponse firstEmergency = heartRateEmergencyRepository
                .findFirstByMemberIdAndMeasuredAtAfterOrderByMeasuredAtAsc(memberId, windowStart)
                .map(HeartRateEventResponse::from)
                .orElse(null);

        HeartGraphResponse heartGraph = HeartGraphResponse.forInitial(
                buildCurrent(memberId, windowStart), firstEmergency, events);

        return HeartGraphPageResponse.of(heartGraph, buildEmergencyHistory(cycles));
    }

    @Transactional(readOnly = true)
    public HeartGraphPageResponse getHeartGraphRefresh(Long memberId, LocalDateTime since) {
        List<EmergencyCycle> cycles = toCycles(heartRateEmergencyRepository.findByMemberIdOrderByMeasuredAtDesc(memberId));
        EmergencyCycle cycle = findActiveCycle(cycles);

        if (cycle == null) {
            return emptyGraph(memberId, HeartGraphResponse::forRefreshEmpty, cycles);
        }

        LocalDateTime windowStart = cycle.graphWindowStart();

        List<HeartRateEventResponse> events = findRefreshEvents(memberId, since, windowStart)
                .stream()
                .map(HeartRateEventResponse::from)
                .toList();

        HeartGraphResponse heartGraph = HeartGraphResponse.forRefresh(buildCurrent(memberId, windowStart), events);

        return HeartGraphPageResponse.of(heartGraph, buildEmergencyHistory(cycles));
    }

    /**
     * 최신 기록부터 과거로 훑으며 앞 감지와 {@link #EMERGENCY_CYCLE_WINDOW}보다 멀리 떨어지면 새 위급상황으로 나눈다.
     * 워치는 5초마다 판정하므로 위급 한 번이 기록 여러 줄이 된다(#1286). 최신 위급상황이 먼저 온다.
     */
    private List<EmergencyCycle> toCycles(List<HeartRateEmergency> emergenciesDesc) {
        List<EmergencyCycle> cycles = new ArrayList<>();
        HeartRateEmergency first = null;
        LocalDateTime lastDetectedAt = null;

        for (HeartRateEmergency emergency : emergenciesDesc) {
            if (first != null && first.getMeasuredAt().minus(EMERGENCY_CYCLE_WINDOW).isAfter(emergency.getMeasuredAt())) {
                cycles.add(new EmergencyCycle(first, lastDetectedAt));
                lastDetectedAt = null;
            }
            if (lastDetectedAt == null) {
                lastDetectedAt = emergency.getMeasuredAt();
            }
            first = emergency;
        }

        if (first != null) {
            cycles.add(new EmergencyCycle(first, lastDetectedAt));
        }
        return cycles;
    }

    /** 가장 최근 위급상황의 마지막 감지가 {@link #EMERGENCY_CYCLE_WINDOW} 안이면 진행 중이다. */
    private EmergencyCycle findActiveCycle(List<EmergencyCycle> cyclesDesc) {
        if (cyclesDesc.isEmpty()) {
            return null;
        }
        EmergencyCycle latest = cyclesDesc.getFirst();
        if (!latest.lastDetectedAt().isAfter(LocalDateTime.now().minus(EMERGENCY_CYCLE_WINDOW))) {
            return null;
        }
        return latest;
    }

    /**
     * 위급상황 한 번. 그래프는 진행 중인 위급상황을 보여주는 화면이므로,
     * 시작에서 {@link #GRAPH_LEAD_IN}만큼 앞선 지점부터 조회한다.
     * 이상해지기 직전의 정상 구간을 함께 보여주기 위해서다.
     */
    private record EmergencyCycle(HeartRateEmergency first, LocalDateTime lastDetectedAt) {

        private LocalDateTime graphWindowStart() {
            return first.getMeasuredAt().minus(GRAPH_LEAD_IN);
        }

        /** 첫 감지부터 마지막 감지까지 위험이 이어진 시간. 단발 감지이면 0이다. */
        private Duration duration() {
            return Duration.between(first.getMeasuredAt(), lastDetectedAt);
        }
    }

    private HeartGraphPageResponse emptyGraph(
            Long memberId,
            Function<HeartGraphCurrentResponse, HeartGraphResponse> graphFactory,
            List<EmergencyCycle> cycles
    ) {
        HeartGraphResponse heartGraph = graphFactory.apply(buildCurrentWithoutRange(memberId));
        return HeartGraphPageResponse.of(heartGraph, buildEmergencyHistory(cycles));
    }

    /**
     * since 미지정(기존 클라이언트)은 최근 5개, 지정 시 그 이후 신규 이벤트만 반환한다.
     * since가 그래프 조회 범위보다 과거면 범위 시작점으로 잘라낸다.
     */
    private List<HeartRateEvent> findRefreshEvents(Long memberId, LocalDateTime since, LocalDateTime windowStart) {
        if (since == null) {
            return heartRateEventRepository.findTop5ByMemberIdOrderByMeasuredAtDesc(memberId)
                    .stream()
                    .sorted(Comparator.comparing(HeartRateEvent::getMeasuredAt))
                    .toList();
        }
        if (since.isBefore(windowStart)) {
            return heartRateEventRepository.findByMemberIdAndMeasuredAtAfterOrderByMeasuredAtAsc(memberId, windowStart);
        }
        return heartRateEventRepository.findByMemberIdAndMeasuredAtAfterOrderByMeasuredAtAsc(memberId, since);
    }

    private HeartGraphCurrentResponse buildCurrent(Long memberId, LocalDateTime windowStart) {
        Integer maxHeartRate = heartRateEventRepository.findMaxHeartRateByMemberIdSince(memberId, windowStart).orElse(null);
        Integer minHeartRate = heartRateEventRepository.findMinHeartRateByMemberIdSince(memberId, windowStart).orElse(null);
        return buildCurrent(memberId, maxHeartRate, minHeartRate);
    }

    private HeartGraphCurrentResponse buildCurrentWithoutRange(Long memberId) {
        return buildCurrent(memberId, null, null);
    }

    /** 위급 이력·이벤트와 달리 current는 지금의 값이라 30초보다 오래된 측정은 UNKNOWN으로 준다(#1023). */
    private HeartGraphCurrentResponse buildCurrent(Long memberId, Integer maxHeartRate, Integer minHeartRate) {
        HeartGraphCurrentResponse latest = findLatestCurrent(memberId, maxHeartRate, minHeartRate);
        if (!HeartRateFreshness.isFresh(latest.measuredAt(), LocalDateTime.now())) {
            return HeartGraphCurrentResponse.unknown(maxHeartRate, minHeartRate);
        }
        return latest;
    }

    private HeartGraphCurrentResponse findLatestCurrent(Long memberId, Integer maxHeartRate, Integer minHeartRate) {
        HeartRateResult latest = heartRateResultRepository.findByMemberId(memberId).orElse(null);
        if (latest != null) {
            return HeartGraphCurrentResponse.of(
                    latest.getHeartRate(), latest.getMeasuredAt(), maxHeartRate, minHeartRate, latest.getStatus());
        }

        HeartRateEvent latestEvent = heartRateEventRepository
                .findFirstByMemberIdOrderByMeasuredAtDesc(memberId)
                .orElse(null);
        if (latestEvent == null) {
            return HeartGraphCurrentResponse.unknown(maxHeartRate, minHeartRate);
        }
        return HeartGraphCurrentResponse.of(
                latestEvent.getHeartRate(),
                latestEvent.getMeasuredAt(),
                maxHeartRate,
                minHeartRate,
                latestEvent.getStatus()
        );
    }

    private void validateMemberExists(Long memberId) {
        memberRepository.findById(memberId)
                .orElseThrow(() -> new BusinessException(ErrorCode.MEMBER_NOT_FOUND));
    }

    /**
     * 한 줄이 위급상황 한 번이고 그 첫 감지의 심박, 시각, 위치를 싣는다. totalDuration은 위급상황마다 이어진 시간을
     * 더해 분 단위로 올림한다(55초도 1분). 기간 제한 없이 위급 보관 기간(180일) 전체다.
     *
     * <p>ponytail: 위급 기록 행을 전부 읽어 묶는다. 한 회원의 180일 행이 수만 건이 되면 조회 기간을 두거나 묶음을 저장한다.
     */
    private EmergencyHistoryResponse buildEmergencyHistory(List<EmergencyCycle> cyclesDesc) {
        List<EmergencyEventResponse> emergencyEvents = cyclesDesc.stream()
                .map(cycle -> EmergencyEventResponse.from(cycle.first()))
                .toList();
        Duration total = cyclesDesc.stream().map(EmergencyCycle::duration).reduce(Duration.ZERO, Duration::plus);
        return EmergencyHistoryResponse.of(cyclesDesc.size(), ceilMinutes(total), emergencyEvents);
    }

    /** 초 미만(측정 시각은 밀리초, 마이크로초까지 저장된다)도 버리지 않고 분 단위로 올림한다. */
    private static int ceilMinutes(Duration duration) {
        long minutes = duration.toMinutes();
        if (duration.compareTo(Duration.ofMinutes(minutes)) > 0) {
            minutes++;
        }
        return (int) minutes;
    }
}

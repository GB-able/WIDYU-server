package com.widyu.heart.application;

import com.widyu.fcm.event.heart.dto.HeartRateEmergencyEvent;
import com.widyu.global.error.BusinessException;
import com.widyu.heart.repository.HeartRateEmergencyRepository;
import com.widyu.heart.repository.HeartRateEmergencyRepository.PendingIncident;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 저장은 됐는데 사건을 열지 못한 심박 위급을 다시 연다(LLD-0242 5.2).
 *
 * <p>위급 기록의 처리 시각이 사건 열기 대기 표식이다. 정상 경로가 끝낼 시간(grace)이 지나도 비어 있으면 사건 열기가
 * 실패했거나 그 사이 서버가 멈춘 것으로 본다. 정상 경로와 겹쳐도 사건 트랜잭션의 조건부 UPDATE가 한쪽만 통과시킨다.
 * 대상 조회와 건별 트랜잭션을 나누는 것은 {@code IncidentTimeoutScheduler}와 같다.
 */
@Slf4j
@Component
public class HeartEmergencyRecoveryScheduler {

    private static final int POLL_LIMIT = 100;
    private static final int MAX_PAGES = 10;
    /** 측정 시각은 기기의 한국 시각이다({@code HeartRatePersistenceService}와 같은 기준). */
    private static final ZoneId HEART_RATE_ZONE = ZoneId.of("Asia/Seoul");

    private final HeartRateEmergencyRepository heartRateEmergencyRepository;
    private final HeartRateEmergencyNotificationService emergencyNotificationService;
    private final MeterRegistry meterRegistry;
    private final long graceSec;
    private final long maxAgeMin;
    /** 가장 오래된 사건 열기 대기 위급이 저장된 뒤 지난 초. 대기가 없으면 0이다. */
    private final AtomicLong pendingAgeSec;
    /** 한 주기가 쪽 한도에서 끊기면 다음 주기는 여기부터 읽는다. 스케줄러는 한 스레드에서만 돈다. */
    private long resumeAfterId = 0L;

    public HeartEmergencyRecoveryScheduler(
            HeartRateEmergencyRepository heartRateEmergencyRepository,
            HeartRateEmergencyNotificationService emergencyNotificationService,
            MeterRegistry meterRegistry,
            @Value("${sensor.incident.heart-recovery-grace-sec:30}") long graceSec,
            @Value("${sensor.incident.heart-recovery-max-age-min:30}") long maxAgeMin) {
        this.heartRateEmergencyRepository = heartRateEmergencyRepository;
        this.emergencyNotificationService = emergencyNotificationService;
        this.meterRegistry = meterRegistry;
        this.graceSec = graceSec;
        this.maxAgeMin = maxAgeMin;
        this.pendingAgeSec = new AtomicLong();
        Gauge.builder("heart.emergency.incident.pending.age.seconds", pendingAgeSec, AtomicLong::get)
                .strongReference(true)
                .register(meterRegistry);
    }

    @Scheduled(fixedDelayString = "${sensor.incident.heart-recovery-poll-ms:30000}")
    public void recoverPendingIncidents() {
        // 저장 시각(created_at)은 서버 시각이다. 측정 시각 기준의 만료는 건마다 처리 직전에 판단한다.
        LocalDateTime createdBefore = LocalDateTime.now().minusSeconds(graceSec);
        long afterId = resumeAfterId;
        resumeAfterId = 0L;
        for (int page = 0; page < MAX_PAGES; page++) {
            List<PendingIncident> pending = heartRateEmergencyRepository.findPendingIncidents(
                    createdBefore, afterId, PageRequest.of(0, POLL_LIMIT));
            for (PendingIncident emergency : pending) {
                recover(emergency);
            }
            if (pending.size() < POLL_LIMIT) {
                recordPendingAge();
                return;
            }
            afterId = pending.getLast().getId();
        }
        // 쪽 한도에 걸렸다. 다음 주기는 여기서 이어 읽어, 계속 실패하는 앞쪽 위급이 뒤쪽 복구를 막지 않게 한다.
        resumeAfterId = afterId;
        recordPendingAge();
    }

    /** 복구가 계속 실패하거나 멈춰도 대기 시간이 늘어 보이게, 성공 건이 아니라 남은 대기 중 가장 오래된 것으로 잰다. */
    private void recordPendingAge() {
        LocalDateTime oldestCreatedAt = heartRateEmergencyRepository.findOldestPendingCreatedAt();
        if (oldestCreatedAt == null) {
            pendingAgeSec.set(0L);
            return;
        }
        pendingAgeSec.set(Math.max(0L, Duration.between(oldestCreatedAt, LocalDateTime.now()).toSeconds()));
    }

    /** 건별 실패는 여기서 끝낸다. 한 건의 DB 오류가 같은 주기의 다른 위급 복구를 막지 않는다. */
    private void recover(PendingIncident emergency) {
        try {
            recoverOne(emergency);
        } catch (RuntimeException e) {
            meterRegistry.counter("heart.emergency.incident.recovery.failed").increment();
            log.warn("심박 위급 사건 복구 실패, 다음 주기에 다시 시도: emergencyId={}, memberId={}, errorType={}",
                    emergency.getId(), emergency.getMemberId(), e.getClass().getSimpleName());
        }
    }

    private void recoverOne(PendingIncident emergency) {
        // 앞선 건의 잠금 대기로 주기가 길어져도 30분 한도를 넘긴 위급을 알리지 않게, 처리 직전 시각으로 본다.
        // 측정 시각은 기기의 한국 시각이다.
        LocalDateTime oldestMeasuredAt = LocalDateTime.now(HEART_RATE_ZONE).minusMinutes(maxAgeMin);
        if (emergency.getMeasuredAt().isBefore(oldestMeasuredAt)) {
            expire(emergency, "too_old");
            return;
        }
        try {
            // 판정 식별자는 넘기지 않는다. 사건은 단건 위급처럼 회원과 종류로 붙거나 열린다(LLD-0242 5.2).
            boolean opened = emergencyNotificationService.handleHeartRateEmergency(
                    new HeartRateEmergencyEvent(emergency.getMemberId(), null, emergency.getMeasuredAt()));
            if (!opened) {
                // 조회와 처리 사이에 정상 경로가 먼저 처리했다.
                return;
            }
            meterRegistry.counter("heart.emergency.incident.recovered").increment();
            log.warn("심박 위급 사건 복구: emergencyId={}, memberId={}", emergency.getId(), emergency.getMemberId());
        } catch (BusinessException e) {
            // 회원이 없는 등 다시 해도 열 수 없는 위급은 만료로 남겨 매 주기 같은 실패를 반복하지 않는다.
            expire(emergency, e.getErrorCode().name());
        }
    }

    private void expire(PendingIncident emergency, String reason) {
        if (heartRateEmergencyRepository.markIncidentExpired(emergency.getId(), LocalDateTime.now()) == 0) {
            return;
        }
        meterRegistry.counter("heart.emergency.incident.expired").increment();
        // 측정 시각은 로그에 남기지 않는다(#639).
        log.warn("심박 위급 사건 열기 만료, 알리지 않음: emergencyId={}, memberId={}, reason={}",
                emergency.getId(), emergency.getMemberId(), reason);
    }
}

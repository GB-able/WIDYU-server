package com.widyu.heart.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;

import com.widyu.fcm.event.heart.dto.HeartRateEmergencyEvent;
import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.heart.repository.HeartRateEmergencyRepository;
import com.widyu.heart.repository.HeartRateEmergencyRepository.PendingIncident;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.stream.LongStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class HeartEmergencyRecoverySchedulerTest {

    private static final LocalDateTime RECENT = LocalDateTime.now(ZoneId.of("Asia/Seoul")).minusMinutes(1);

    @Mock private HeartRateEmergencyRepository emergencies;
    @Mock private HeartRateEmergencyNotificationService emergencyNotifications;

    @Test
    @DisplayName("다시 해도 열 수 없는 위급이면 만료로 표시해 같은 실패를 반복하지 않는다")
    void 다시_해도_열_수_없는_위급이면_만료로_표시해_같은_실패를_반복하지_않는다() {
        // given
        MeterRegistry meterRegistry = new SimpleMeterRegistry();
        given(emergencies.findPendingIncidents(any(), eq(0L), any())).willReturn(List.of(pending(7L, 1L)));
        willThrow(new BusinessException(ErrorCode.MEMBER_NOT_FOUND))
                .given(emergencyNotifications).handleHeartRateEmergency(any(HeartRateEmergencyEvent.class));
        given(emergencies.markIncidentExpired(eq(7L), any())).willReturn(1);

        // when
        scheduler(meterRegistry).recoverPendingIncidents();

        // then
        then(emergencies).should().markIncidentExpired(eq(7L), any());
        assertThat(meterRegistry.counter("heart.emergency.incident.expired").count()).isEqualTo(1.0);
        assertThat(meterRegistry.counter("heart.emergency.incident.recovered").count()).isZero();
    }

    @Test
    @DisplayName("일시적인 오류로 사건 열기가 실패하면 만료하지 않고 다음 위급을 계속 처리한다")
    void 일시적인_오류로_사건_열기가_실패하면_만료하지_않고_다음_위급을_계속_처리한다() {
        // given
        MeterRegistry meterRegistry = new SimpleMeterRegistry();
        given(emergencies.findPendingIncidents(any(), eq(0L), any()))
                .willReturn(List.of(pending(7L, 1L), pending(8L, 2L)));
        willThrow(new IllegalStateException("db busy"))
                .given(emergencyNotifications).handleHeartRateEmergency(new HeartRateEmergencyEvent(1L, null, RECENT));
        given(emergencyNotifications.handleHeartRateEmergency(new HeartRateEmergencyEvent(2L, null, RECENT)))
                .willReturn(true);

        // when
        scheduler(meterRegistry).recoverPendingIncidents();

        // then
        // 처리 시각이 비어 있으므로 다음 주기에 다시 시도한다.
        then(emergencies).should(never()).markIncidentExpired(anyLong(), any());
        then(emergencyNotifications).should().handleHeartRateEmergency(new HeartRateEmergencyEvent(2L, null, RECENT));
        assertThat(meterRegistry.counter("heart.emergency.incident.recovered").count()).isEqualTo(1.0);
        assertThat(meterRegistry.counter("heart.emergency.incident.recovery.failed").count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("사건 열기 대기 위급이 남아 있으면 가장 오래된 것의 대기 시간을 지표로 낸다")
    void 사건_열기_대기_위급이_남아_있으면_가장_오래된_것의_대기_시간을_지표로_낸다() {
        // given
        MeterRegistry meterRegistry = new SimpleMeterRegistry();
        given(emergencies.findPendingIncidents(any(), eq(0L), any())).willReturn(List.of());
        given(emergencies.findOldestPendingCreatedAt()).willReturn(LocalDateTime.now().minusMinutes(5));

        // when
        scheduler(meterRegistry).recoverPendingIncidents();

        // then
        assertThat(meterRegistry.get("heart.emergency.incident.pending.age.seconds").gauge().value())
                .isBetween(299.0, 310.0);
    }

    @Test
    @DisplayName("사건 열기 대기 위급이 없으면 대기 시간 지표를 0으로 되돌린다")
    void 사건_열기_대기_위급이_없으면_대기_시간_지표를_0으로_되돌린다() {
        // given
        MeterRegistry meterRegistry = new SimpleMeterRegistry();
        HeartEmergencyRecoveryScheduler scheduler = scheduler(meterRegistry);
        given(emergencies.findPendingIncidents(any(), eq(0L), any())).willReturn(List.of());
        given(emergencies.findOldestPendingCreatedAt()).willReturn(LocalDateTime.now().minusMinutes(5), (LocalDateTime) null);
        scheduler.recoverPendingIncidents();

        // when
        scheduler.recoverPendingIncidents();

        // then
        assertThat(meterRegistry.get("heart.emergency.incident.pending.age.seconds").gauge().value()).isZero();
    }

    @Test
    @DisplayName("한 주기가 쪽 한도에서 끊기면 다음 주기는 처음이 아니라 끊긴 곳부터 읽는다")
    void 한_주기가_쪽_한도에서_끊기면_다음_주기는_처음이_아니라_끊긴_곳부터_읽는다() {
        // given
        // 한 쪽 100건, 한 주기 10쪽. 앞쪽 1,000건이 모두 일시 오류로 남는 상황이다.
        MeterRegistry meterRegistry = new SimpleMeterRegistry();
        for (long page = 0; page < 10; page++) {
            given(emergencies.findPendingIncidents(any(), eq(page * 100), any())).willReturn(fullPage(page * 100 + 1));
        }
        willThrow(new IllegalStateException("db busy"))
                .given(emergencyNotifications).handleHeartRateEmergency(any(HeartRateEmergencyEvent.class));
        given(emergencies.findPendingIncidents(any(), eq(1_000L), any())).willReturn(List.of(pending(1_001L, 99_999L)));
        HeartEmergencyRecoveryScheduler scheduler = scheduler(meterRegistry);
        scheduler.recoverPendingIncidents();

        // when
        scheduler.recoverPendingIncidents();

        // then
        then(emergencies).should().findPendingIncidents(any(), eq(1_000L), any());
        then(emergencyNotifications).should().handleHeartRateEmergency(new HeartRateEmergencyEvent(99_999L, null, RECENT));
    }

    @Test
    @DisplayName("조회 뒤 정상 경로가 먼저 처리한 위급이면 복구 지표를 올리지 않는다")
    void 조회_뒤_정상_경로가_먼저_처리한_위급이면_복구_지표를_올리지_않는다() {
        // given
        MeterRegistry meterRegistry = new SimpleMeterRegistry();
        given(emergencies.findPendingIncidents(any(), eq(0L), any())).willReturn(List.of(pending(7L, 1L)));
        given(emergencyNotifications.handleHeartRateEmergency(new HeartRateEmergencyEvent(1L, null, RECENT)))
                .willReturn(false);

        // when
        scheduler(meterRegistry).recoverPendingIncidents();

        // then
        assertThat(meterRegistry.counter("heart.emergency.incident.recovered").count()).isZero();
        then(emergencies).should(never()).markIncidentExpired(anyLong(), any());
    }

    @Test
    @DisplayName("한 위급의 만료 처리가 DB 오류로 실패해도 같은 주기의 다음 위급을 계속 복구한다")
    void 한_위급의_만료_처리가_DB_오류로_실패해도_같은_주기의_다음_위급을_계속_복구한다() {
        // given
        MeterRegistry meterRegistry = new SimpleMeterRegistry();
        PendingIncident old = pendingMeasuredAt(7L, 1L, RECENT.minusMinutes(40));
        given(emergencies.findPendingIncidents(any(), eq(0L), any())).willReturn(List.of(old, pending(8L, 2L)));
        willThrow(new IllegalStateException("db busy")).given(emergencies).markIncidentExpired(eq(7L), any());
        given(emergencyNotifications.handleHeartRateEmergency(new HeartRateEmergencyEvent(2L, null, RECENT)))
                .willReturn(true);

        // when
        scheduler(meterRegistry).recoverPendingIncidents();

        // then
        assertThat(meterRegistry.counter("heart.emergency.incident.recovered").count()).isEqualTo(1.0);
    }

    private HeartEmergencyRecoveryScheduler scheduler(MeterRegistry meterRegistry) {
        return new HeartEmergencyRecoveryScheduler(emergencies, emergencyNotifications, meterRegistry, 30, 30);
    }

    private static List<PendingIncident> fullPage(long firstId) {
        return LongStream.range(firstId, firstId + 100).mapToObj(id -> pending(id, id)).toList();
    }

    private static PendingIncident pending(Long id, Long memberId) {
        return pendingMeasuredAt(id, memberId, RECENT);
    }

    private static PendingIncident pendingMeasuredAt(Long id, Long memberId, LocalDateTime measuredAt) {
        return new PendingIncident() {
            @Override
            public Long getId() {
                return id;
            }

            @Override
            public Long getMemberId() {
                return memberId;
            }

            @Override
            public LocalDateTime getMeasuredAt() {
                return measuredAt;
            }
        };
    }
}

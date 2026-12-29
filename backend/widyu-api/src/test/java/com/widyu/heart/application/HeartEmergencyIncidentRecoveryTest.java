package com.widyu.heart.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;

import com.widyu.fcm.application.FcmOutboxService;
import com.widyu.fcm.application.FcmService;
import com.widyu.fcm.event.heart.dto.HeartRateEmergencyEvent;
import com.widyu.followup.application.FollowupCardService;
import com.widyu.global.config.JpaAuditingConfig;
import com.widyu.global.properties.SensorProperties;
import com.widyu.heart.HeartRateEmergency;
import com.widyu.heart.repository.HeartRateEmergencyRepository;
import com.widyu.incident.application.IncidentEscalation;
import com.widyu.incident.application.IncidentRejectedAttemptRecorder;
import com.widyu.incident.application.IncidentRespondTransaction;
import com.widyu.incident.application.IncidentService;
import com.widyu.incident.repository.IncidentRepository;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.member.application.FamilyAccessService;
import com.widyu.member.repository.MemberRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 심박 위급 저장 뒤 사건을 열지 못했을 때 복구 스케줄러가 다시 여는지 본다(#1382, LLD-0242).
 *
 * <p>상황 창을 0분으로 둬서, 같은 위급을 다시 처리하면 처리 표시가 없을 때 사건이 새로 열리게 한다.
 * 그래서 사건 수로 처리 표시가 중복을 막는지 확인할 수 있다.
 */
@DataJpaTest
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({JpaAuditingConfig.class, HeartRateEmergencyNotificationService.class, IncidentService.class,
        IncidentRespondTransaction.class})
class HeartEmergencyIncidentRecoveryTest {

    private static final ZoneId HEART_RATE_ZONE = ZoneId.of("Asia/Seoul");

    @Autowired private HeartRateEmergencyNotificationService emergencyNotifications;
    @Autowired private HeartRateEmergencyRepository emergencies;
    @Autowired private MemberRepository members;
    @Autowired private IncidentRepository incidents;
    @Autowired private PlatformTransactionManager transactionManager;
    @MockBean private FcmService fcmService;
    @MockBean private IncidentEscalation incidentEscalation;
    @MockBean private FcmOutboxService outboxService;
    @MockBean private FollowupCardService followupCardService;
    @MockBean private IncidentRejectedAttemptRecorder rejectedAttemptRecorder;
    @MockBean private FamilyAccessService familyAccessService;
    @MockBean private SensorProperties sensorProperties;

    /** 이 테스트가 만든 시니어. 커밋된 행이 다음 테스트의 복구 대상이 되지 않게 끝나면 지운다. */
    private final List<Long> createdSeniorIds = new ArrayList<>();

    @AfterEach
    void deleteCreatedRows() {
        for (Long seniorId : createdSeniorIds) {
            incidents.deleteAll(incidents.findAll().stream().filter(row -> row.getMemberId().equals(seniorId)).toList());
            emergencies.deleteAll(emergencies.findByMemberIdOrderByMeasuredAtDesc(seniorId));
            members.deleteById(seniorId);
        }
    }

    @Test
    @DisplayName("저장 뒤 사건을 열지 못한 위급을 복구 스케줄러가 처리하면 사건을 열고 처리 시각을 채운다")
    void 저장_뒤_사건을_열지_못한_위급을_복구_스케줄러가_처리하면_사건을_열고_처리_시각을_채운다() {
        // given
        given(sensorProperties.incident()).willReturn(new SensorProperties.Incident(60, 5000, true, 0, 90));
        LocalDateTime measuredAt = LocalDateTime.now(HEART_RATE_ZONE).minusMinutes(1).withNano(0);
        Long seniorId = saveSeniorWithEmergency("01000001382", measuredAt);
        MeterRegistry meterRegistry = new SimpleMeterRegistry();

        // when
        // 저장 직후 서버가 멈춰 사건 열기가 불리지 않은 상태에서 스케줄러가 돈다.
        scheduler(meterRegistry, -1).recoverPendingIncidents();

        // then
        assertThat(incidentCount(seniorId)).isEqualTo(1);
        assertThat(processedAt(seniorId, measuredAt)).isNotNull();
        assertThat(meterRegistry.counter("heart.emergency.incident.recovered").count()).isEqualTo(1.0);
        then(fcmService).should(times(1)).sendMessageToUser(any(), any());
    }

    @Test
    @DisplayName("사건 열기가 예외로 실패하면 처리 시각이 비고 다음 복구에서 사건을 연다")
    void 사건_열기가_예외로_실패하면_처리_시각이_비고_다음_복구에서_사건을_연다() {
        // given
        given(sensorProperties.incident()).willReturn(new SensorProperties.Incident(60, 5000, true, 0, 90));
        LocalDateTime measuredAt = LocalDateTime.now(HEART_RATE_ZONE).minusMinutes(1).withNano(0);
        Long seniorId = saveSeniorWithEmergency("01000001383", measuredAt);
        willThrow(new IllegalStateException("fcm down")).given(fcmService).sendMessageToUser(anyLong(), any());
        HeartRateEmergencyEvent event = new HeartRateEmergencyEvent(seniorId, null, measuredAt);
        assertThatThrownBy(() -> emergencyNotifications.handleHeartRateEmergency(event))
                .isInstanceOf(IllegalStateException.class);
        // 처리 시각은 사건과 함께 롤백된다.
        assertThat(incidentCount(seniorId)).isZero();
        assertThat(processedAt(seniorId, measuredAt)).isNull();
        // FCM이 회복된 뒤 다음 주기가 돈다.
        reset(fcmService);

        // when
        scheduler(new SimpleMeterRegistry(), -1).recoverPendingIncidents();

        // then
        assertThat(incidentCount(seniorId)).isEqualTo(1);
        assertThat(processedAt(seniorId, measuredAt)).isNotNull();
    }

    @Test
    @DisplayName("정상 경로가 처리한 위급을 다시 처리하면 사건을 새로 열지 않는다")
    void 정상_경로가_처리한_위급을_다시_처리하면_사건을_새로_열지_않는다() {
        // given
        given(sensorProperties.incident()).willReturn(new SensorProperties.Incident(60, 5000, true, 0, 90));
        LocalDateTime measuredAt = LocalDateTime.now(HEART_RATE_ZONE).minusMinutes(1).withNano(0);
        Long seniorId = saveSeniorWithEmergency("01000001384", measuredAt);
        emergencyNotifications.handleHeartRateEmergency(new HeartRateEmergencyEvent(seniorId, null, measuredAt));

        // when
        // 상황 창이 0분이라 처리 표시가 없으면 두 번 모두 새 사건을 연다.
        emergencyNotifications.handleHeartRateEmergency(new HeartRateEmergencyEvent(seniorId, null, measuredAt));
        scheduler(new SimpleMeterRegistry(), -1).recoverPendingIncidents();

        // then
        assertThat(incidentCount(seniorId)).isEqualTo(1);
        then(fcmService).should(times(1)).sendMessageToUser(any(), any());
    }

    @Test
    @DisplayName("저장 뒤 grace가 지나지 않은 위급은 복구 스케줄러가 사건을 열지 않는다")
    void 저장_뒤_grace가_지나지_않은_위급은_복구_스케줄러가_사건을_열지_않는다() {
        // given
        given(sensorProperties.incident()).willReturn(new SensorProperties.Incident(60, 5000, true, 0, 90));
        LocalDateTime measuredAt = LocalDateTime.now(HEART_RATE_ZONE).minusMinutes(1).withNano(0);
        Long seniorId = saveSeniorWithEmergency("01000001385", measuredAt);

        // when
        // 정상 경로가 아직 처리 중일 수 있는 위급이다.
        scheduler(new SimpleMeterRegistry(), 3600).recoverPendingIncidents();

        // then
        assertThat(incidentCount(seniorId)).isZero();
        assertThat(processedAt(seniorId, measuredAt)).isNull();
    }

    @Test
    @DisplayName("측정 뒤 30분이 지난 미처리 위급은 사건을 열지 않고 만료로 표시한다")
    void 측정_뒤_30분이_지난_미처리_위급은_사건을_열지_않고_만료로_표시한다() {
        // given
        given(sensorProperties.incident()).willReturn(new SensorProperties.Incident(60, 5000, true, 0, 90));
        LocalDateTime measuredAt = LocalDateTime.now(HEART_RATE_ZONE).minusMinutes(31).withNano(0);
        Long seniorId = saveSeniorWithEmergency("01000001386", measuredAt);
        MeterRegistry meterRegistry = new SimpleMeterRegistry();

        // when
        scheduler(meterRegistry, -1).recoverPendingIncidents();

        // then
        assertThat(incidentCount(seniorId)).isZero();
        assertThat(processedAt(seniorId, measuredAt)).isNotNull();
        assertThat(meterRegistry.counter("heart.emergency.incident.expired").count()).isEqualTo(1.0);
        then(fcmService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("복구가 처리 시각을 채운 뒤 주소를 채워도 처리 시각이 비지 않는다")
    void 복구가_처리_시각을_채운_뒤_주소를_채워도_처리_시각이_비지_않는다() {
        // given
        given(sensorProperties.incident()).willReturn(new SensorProperties.Incident(60, 5000, true, 0, 90));
        LocalDateTime measuredAt = LocalDateTime.now(HEART_RATE_ZONE).minusMinutes(1).withNano(0);
        Long seniorId = saveSeniorWithEmergency("01000001387", measuredAt);
        // 주소 채우기는 트랜잭션 없이 위급 기록을 읽고 카카오를 기다린다. 그 사이 복구가 처리 시각을 채운다.
        HeartRateEmergency readBeforeRecovery = emergencies.findByMemberIdAndMeasuredAt(seniorId, measuredAt).orElseThrow();
        scheduler(new SimpleMeterRegistry(), -1).recoverPendingIncidents();

        // when
        emergencies.assignLocationIfEmpty(readBeforeRecovery.getId(), "서울 강남구 테헤란로 1");

        // then
        HeartRateEmergency stored = emergencies.findByMemberIdAndMeasuredAt(seniorId, measuredAt).orElseThrow();
        assertThat(stored.getLocation()).isEqualTo("서울 강남구 테헤란로 1");
        assertThat(stored.getIncidentProcessedAt()).isNotNull();
    }

    /** grace를 음수로 두면 방금 저장한 위급도 대상이 된다. 테스트가 시간을 기다리지 않게 한다. */
    private HeartEmergencyRecoveryScheduler scheduler(MeterRegistry meterRegistry, long graceSec) {
        return new HeartEmergencyRecoveryScheduler(emergencies, emergencyNotifications, meterRegistry, graceSec, 30);
    }

    private Long saveSeniorWithEmergency(String phone, LocalDateTime measuredAt) {
        Long seniorId = new TransactionTemplate(transactionManager).execute(status -> {
            Member senior = members.save(Member.createMember(MemberType.SENIOR, "시니어", phone));
            emergencies.save(HeartRateEmergency.of(senior, 185, measuredAt, null));
            return senior.getId();
        });
        createdSeniorIds.add(seniorId);
        return seniorId;
    }

    private long incidentCount(Long seniorId) {
        return incidents.findAll().stream().filter(row -> row.getMemberId().equals(seniorId)).count();
    }

    private LocalDateTime processedAt(Long seniorId, LocalDateTime measuredAt) {
        return emergencies.findByMemberIdAndMeasuredAt(seniorId, measuredAt).orElseThrow().getIncidentProcessedAt();
    }
}

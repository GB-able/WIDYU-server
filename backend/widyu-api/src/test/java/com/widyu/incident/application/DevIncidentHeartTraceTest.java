package com.widyu.incident.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.Mockito.never;

import com.widyu.fcm.application.degraded.DegradedEmergencyAlertService;
import com.widyu.global.config.JpaAuditingConfig;
import com.widyu.global.properties.SensorProperties;
import com.widyu.heart.HeartRateEvent;
import com.widyu.heart.HeartRateResult;
import com.widyu.heart.HeartRateStatus;
import com.widyu.heart.application.HeartRateAnomalyDetector;
import com.widyu.heart.application.HeartRatePersistenceService;
import com.widyu.heart.application.HeartRateService;
import com.widyu.heart.dto.response.HeartGraphPageResponse;
import com.widyu.heart.dto.response.HeartRateEventResponse;
import com.widyu.heart.dto.response.HeartRateStatusResponse;
import com.widyu.heart.repository.HeartRateEmergencyRepository;
import com.widyu.heart.repository.HeartRateEventRepository;
import com.widyu.heart.repository.HeartRateResultRepository;
import com.widyu.incident.Incident;
import com.widyu.incident.IncidentKind;
import com.widyu.incident.repository.IncidentRepository;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.member.application.FamilyAccessService;
import com.widyu.member.repository.MemberRepository;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;

/** 개발용 위급 API가 남긴 심박 기록을 보호자 조회 API가 실제 위급처럼 읽는지 H2로 확인한다(LLD-0199). */
@DataJpaTest
@ActiveProfiles("test")
@Import({JpaAuditingConfig.class, HeartRateService.class})
@DisplayName("개발용 심박 위급 기록 통합 테스트")
class DevIncidentHeartTraceTest {

    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private MemberRepository memberRepository;
    @Autowired private IncidentRepository incidentRepository;
    @Autowired private HeartRateEventRepository heartRateEventRepository;
    @Autowired private HeartRateEmergencyRepository heartRateEmergencyRepository;
    @Autowired private HeartRateService heartRateService;
    @MockBean private IncidentService incidentService;
    @MockBean private FamilyAccessService familyAccessService;
    @MockBean private HeartRatePersistenceService heartRatePersistenceService;
    @MockBean private HeartRateAnomalyDetector heartRateAnomalyDetector;
    @MockBean private HeartRateResultRepository heartRateResultRepository;
    @MockBean private DegradedEmergencyAlertService degradedEmergencyAlertService;
    @MockBean private SensorProperties sensorProperties;

    @Test
    @DisplayName("개발용 위급을 만들면 최근 위급 조회가 위급 있음을, 그래프가 위급 사이클과 샘플을 반환한다")
    void 개발용_위급을_만들면_최근_위급과_그래프가_위급을_보인다() {
        // given
        Member senior = memberRepository.save(Member.createMember(MemberType.SENIOR, "시니어", "01000001196"));
        given(incidentService.openForAlert(senior.getId(), IncidentKind.HR_ANOMALY)).willReturn(incident(senior));

        // when
        devIncidentService().triggerHeartEmergency(senior.getId(), null);

        // then
        assertThat(heartRateService.getRecentEmergency(senior.getId()).detected()).isTrue();
        HeartGraphPageResponse graph = heartRateService.getHeartGraph(senior.getId());
        assertThat(graph.heartGraph().firstEmergency().heartRate()).isEqualTo(140);
        assertThat(graph.heartGraph().events()).hasSize(3)
                .extracting(HeartRateEventResponse::heartRate).containsOnly(140);
        assertThat(graph.emergencyHistory().emergencyCount()).isEqualTo(1);
        // 최신값은 실제 단건 경로처럼 쓰고, 보호자 위급 푸시를 내는 알림 단계는 부르지 않는다.
        then(heartRatePersistenceService).should()
                .updateLatestResult(eq(senior.getId()), eq(HeartRateStatus.EMERGENCY), eq(140), any());
        then(heartRatePersistenceService).should(never()).notifyEmergency(anyLong(), any(), any());
    }

    @Test
    @DisplayName("같은 초에 실제 샘플이 있어도 실제 샘플을 두고 시험 샘플은 실제 샘플이 쓸 시각을 차지하지 않는다")
    void 같은_초에_실제_샘플이_있어도_실제_샘플을_두고_시험_샘플은_실제_샘플이_쓸_시각을_차지하지_않는다() {
        // given
        Member senior = memberRepository.save(Member.createMember(MemberType.SENIOR, "시니어", "01000011196"));
        LocalDateTime base = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        for (int offset = -5; offset <= 5; offset++) {
            heartRateEventRepository.save(HeartRateEvent.of(
                    senior, 72, base.plusSeconds(offset), HeartRateStatus.NORMAL, null, null));
        }
        given(incidentService.openForAlert(senior.getId(), IncidentKind.HR_ANOMALY)).willReturn(incident(senior));

        // when
        devIncidentService().triggerHeartEmergency(senior.getId(), null);

        // then
        List<HeartRateEvent> events = heartRateEventRepository
                .findByMemberIdAndMeasuredAtAfterOrderByMeasuredAtAsc(senior.getId(), base.minusMinutes(1));
        assertThat(events).filteredOn(event -> event.getStatus() == HeartRateStatus.NORMAL).hasSize(11);
        List<HeartRateEvent> testSamples = events.stream()
                .filter(event -> event.getStatus() == HeartRateStatus.EMERGENCY).toList();
        assertThat(testSamples).hasSize(3);
        // 배치 샘플 시각은 밀리초 정밀도다. 시험 샘플은 밀리초 경계에서 1마이크로초 떨어져 있어 실제 샘플 시각과 같아질 수 없다.
        assertThat(testSamples).allMatch(sample -> sample.getMeasuredAt().getNano() % 1_000_000 == 1_000);
        assertThat(heartRateService.getRecentEmergency(senior.getId()).detected()).isTrue();
    }

    @Test
    @DisplayName("최신 심박은 호출 시각의 밀리초로 써서 같은 초의 앞선 실제 측정보다 늦다")
    void 최신_심박은_호출_시각의_밀리초로_써서_같은_초의_앞선_실제_측정보다_늦다() {
        // given
        Member senior = memberRepository.save(Member.createMember(MemberType.SENIOR, "시니어", "01000021196"));
        given(incidentService.openForAlert(senior.getId(), IncidentKind.HR_ANOMALY)).willReturn(incident(senior));
        LocalDateTime calledAt = LocalDateTime.now().truncatedTo(ChronoUnit.MILLIS);

        // when
        devIncidentService().triggerHeartEmergency(senior.getId(), null);

        // then
        ArgumentCaptor<LocalDateTime> latestAt = ArgumentCaptor.forClass(LocalDateTime.class);
        then(heartRatePersistenceService).should()
                .updateLatestResult(eq(senior.getId()), eq(HeartRateStatus.EMERGENCY), eq(140), latestAt.capture());
        // 초로 자르면 같은 초 앞부분의 실제 측정과 비교 시각(밀리초)이 같아져 최신값이 바뀌지 않는다.
        assertThat(latestAt.getValue()).isAfter(calledAt);
        assertThat(heartRateEmergencyRepository.findByMemberIdOrderByMeasuredAtDesc(senior.getId()))
                .extracting(emergency -> emergency.getMeasuredAt()).containsExactly(latestAt.getValue());
    }

    @Test
    @DisplayName("같은 밀리초의 실제 측정이 최신값에 있으면 시험 시각을 그 뒤로 미뤄 상태 조회가 위급을 반환한다")
    void 같은_밀리초의_실제_측정이_최신값에_있으면_시험_시각을_그_뒤로_미뤄_상태_조회가_위급을_반환한다() {
        // given
        Member senior = memberRepository.save(Member.createMember(MemberType.SENIOR, "시니어", "01000031196"));
        given(incidentService.openForAlert(senior.getId(), IncidentKind.HR_ANOMALY)).willReturn(incident(senior));
        // 기기 시계가 조금 앞서 호출 시각과 같거나 늦은 밀리초로 저장된 실제 정상 측정
        LocalDateTime realAt = LocalDateTime.now().truncatedTo(ChronoUnit.MILLIS).plusNanos(100_000_000L);
        AtomicReference<HeartRateResult> latest = new AtomicReference<>(
                HeartRateResult.of(senior.getId(), HeartRateStatus.NORMAL, 72, realAt));
        given(heartRateResultRepository.findByMemberId(senior.getId()))
                .willAnswer(invocation -> Optional.ofNullable(latest.get()));
        // 최신값 쓰기 규칙(LLD-0090): 저장된 값보다 밀리초가 늦을 때만 덮는다.
        willAnswer(invocation -> {
            LocalDateTime newAt = invocation.getArgument(3);
            LocalDateTime storedAt = latest.get().getMeasuredAt();
            if (newAt.truncatedTo(ChronoUnit.MILLIS).isAfter(storedAt.truncatedTo(ChronoUnit.MILLIS))) {
                latest.set(HeartRateResult.of(invocation.getArgument(0), invocation.getArgument(1),
                        invocation.getArgument(2), newAt));
            }
            return null;
        }).given(heartRatePersistenceService).updateLatestResult(anyLong(), any(), any(), any());

        // when
        devIncidentService().triggerHeartEmergency(senior.getId(), null);

        // then
        LocalDateTime testAt = latest.get().getMeasuredAt();
        assertThat(testAt).isEqualTo(realAt.plusNanos(1_001_000L));
        while (!LocalDateTime.now().isAfter(testAt)) {
            Thread.onSpinWait();
        }
        HeartRateStatusResponse status = heartRateService.getHeartRateStatus(senior.getId());
        assertThat(status.heartRateStatus()).isEqualTo(HeartRateStatus.EMERGENCY);
        assertThat(status.heartRate()).isEqualTo(140);
        assertThat(heartRateEmergencyRepository.findByMemberIdOrderByMeasuredAtDesc(senior.getId()))
                .extracting(emergency -> emergency.getMeasuredAt()).containsExactly(testAt);
    }

    private DevIncidentService devIncidentService() {
        return new DevIncidentService(incidentService, incidentRepository, memberRepository, familyAccessService,
                transactionManager, heartRateEventRepository, heartRateEmergencyRepository,
                heartRatePersistenceService, heartRateResultRepository);
    }

    private Incident incident(Member senior) {
        long openedAtMs = System.currentTimeMillis();
        return Incident.builder().incidentRef("inc-dev-1196").memberId(senior.getId()).kind(IncidentKind.HR_ANOMALY)
                .openedAtMs(openedAtMs).respondByMs(openedAtMs + 90_000L).build();
    }
}

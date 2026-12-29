package com.widyu.heart.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.widyu.decision.DecisionRecord;
import com.widyu.decision.application.DecisionRecordPersistenceService;
import com.widyu.global.properties.SensorProperties;
import com.widyu.heart.HeartRateStatus;
import com.widyu.heart.application.HeartRateAnomalyDetector.DetectionResult;
import com.widyu.heart.repository.HeartRateEventRepository;
import com.widyu.incident.IncidentKind;
import com.widyu.incident.application.IncidentService;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.sensor.application.ActivityStateService;
import com.widyu.sensor.dto.request.HeartRateBatchRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClientException;

@ExtendWith(MockitoExtension.class)
@DisplayName("HeartRateBatchService 단위 테스트")
class HeartRateBatchServiceTest {

    private static final Long MEMBER_ID = 1023L;
    private static final String BATCH_ID = "01j8zk3v9x2q4m7n8p1r5s6t7v";
    private static final String RUN_ID = "run-6b1f0c2d";
    // 2025-10-09T17:53:20.123 Asia/Seoul
    private static final long FIRST_TS_MS = 1_760_000_000_123L;
    private static final String REASON = "연속 3회 임계 초과";

    @Mock private HeartRateAnomalyDetector heartRateAnomalyDetector;
    @Mock private HeartRatePersistenceService heartRatePersistenceService;
    @Mock private HeartRateEventRepository heartRateEventRepository;
    @Mock private DecisionRecordPersistenceService decisionRecordPersistenceService;
    @Mock private ActivityStateService activityStateService;

    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

    @Test
    @DisplayName("정상 배치를 저장하면 샘플마다 정확도와 배치 ID가 함께 남는다")
    void 정상_배치를_저장하면_샘플마다_정확도와_배치_ID가_함께_남는다() {
        // given
        Member member = member();
        givenNoExistingSamples();
        given(heartRateAnomalyDetector.detect(eq(MEMBER_ID), any(), eq("UNKNOWN")))
                .willReturn(new DetectionResult(HeartRateStatus.NORMAL, false, "NORMAL", REASON));

        // when
        HeartRateBatchService.BatchOutcome outcome = service().storeAndAssess(
                member, BATCH_ID, RUN_ID, true, null, List.of(
                        sample(71, FIRST_TS_MS, "HIGH"),
                        sample(72, FIRST_TS_MS + 997, "HIGH"),
                        sample(73, FIRST_TS_MS + 1995, "MEDIUM")),
                System.currentTimeMillis());

        // then
        assertThat(outcome.stored()).isEqualTo(3);
        assertThat(outcome.skipped()).isZero();
        assertThat(outcome.aiSkipped()).isZero();

        ArgumentCaptor<String> accuracy = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Integer> heartRate = ArgumentCaptor.forClass(Integer.class);
        then(heartRatePersistenceService).should(times(3)).saveBatchSample(
                eq(member), heartRate.capture(), any(), eq(HeartRateStatus.NORMAL), eq(false),
                accuracy.capture(), eq(BATCH_ID), isNull());
        assertThat(heartRate.getAllValues()).containsExactly(71, 72, 73);
        assertThat(accuracy.getAllValues()).containsExactly("HIGH", "HIGH", "MEDIUM");
    }

    @Test
    @DisplayName("정상 판정은 판정 행을 만들지 않고 건수만 센다")
    void 정상_판정은_판정_행을_만들지_않고_건수만_센다() {
        // given
        Member member = member();
        givenNoExistingSamples();
        given(heartRateAnomalyDetector.detect(eq(MEMBER_ID), any(), anyString()))
                .willReturn(new DetectionResult(HeartRateStatus.NORMAL, false, "NORMAL", REASON));

        // when
        service().storeAndAssess(
                member, BATCH_ID, RUN_ID, true, null, List.of(
                        sample(71, FIRST_TS_MS, "HIGH"),
                        sample(72, FIRST_TS_MS + 997, "HIGH")),
                System.currentTimeMillis());

        // then
        // 하루 8만 행을 만들 이유가 없다. 정상 판정은 heart_rate_event.status에 이미 있다(ADR-0035 결정 1).
        assertThat(meterRegistry.get("heart.decision").tag("output", "NO_ALERT").counter().count())
                .isEqualTo(2.0);
        then(decisionRecordPersistenceService).should(never()).save(any());
    }

    @Test
    @DisplayName("AI가 실패하면 UNKNOWN으로 저장하고 남은 샘플은 AI를 부르지 않는다")
    void AI가_실패하면_UNKNOWN으로_저장하고_남은_샘플은_AI를_부르지_않는다() {
        // given
        Member member = member();
        givenNoExistingSamples();
        willThrow(new RestClientException("AI 연결 실패"))
                .given(heartRateAnomalyDetector).detect(eq(MEMBER_ID), any(), anyString());

        // when
        HeartRateBatchService.BatchOutcome outcome = service().storeAndAssess(
                member, BATCH_ID, RUN_ID, true, null, List.of(
                        sample(71, FIRST_TS_MS, "HIGH"),
                        sample(72, FIRST_TS_MS + 997, "HIGH"),
                        sample(73, FIRST_TS_MS + 1995, "HIGH")),
                System.currentTimeMillis());

        // then
        // 판정 누락이 아니라 판정 불가의 기록이다. 세 샘플 모두 저장된다.
        assertThat(outcome.stored()).isEqualTo(3);
        assertThat(outcome.aiSkipped()).isEqualTo(3);
        then(heartRateAnomalyDetector).should(times(1)).detect(eq(MEMBER_ID), any(), anyString());
        then(heartRatePersistenceService).should(times(3)).saveBatchSample(
                eq(member), anyInt(), any(), eq(HeartRateStatus.UNKNOWN), eq(false),
                anyString(), eq(BATCH_ID), isNull());
        // 입력 부족과 판정기 장애를 구별한다. 호출이 실패한 배치는 판정 행을 남기지 않는다(ADR-0033 결정 2).
        then(decisionRecordPersistenceService).should(never()).save(any());
    }

    @Test
    @DisplayName("신뢰할 수 없는 샘플만 있으면 AI를 부르지 않고 판정 보류 한 줄을 남긴다")
    void 신뢰할_수_없는_샘플만_있으면_판정_보류_한_줄을_남긴다() {
        // given
        Member member = member();
        givenNoExistingSamples();
        givenDecisionSaved();

        // when
        HeartRateBatchService.BatchOutcome outcome = service().storeAndAssess(
                member, BATCH_ID, RUN_ID, true, null, List.of(
                        sample(0, FIRST_TS_MS, "UNRELIABLE"),
                        sample(0, FIRST_TS_MS + 997, "UNRELIABLE")),
                System.currentTimeMillis());

        // then
        assertThat(outcome.stored()).isEqualTo(2);
        assertThat(outcome.aiSkipped()).isEqualTo(2);
        then(heartRateAnomalyDetector).should(never()).detect(anyLong(), any(), anyString());

        DecisionRecord saved = savedDecision();
        assertThat(saved.getDecisionOutput()).isEqualTo("ABSTAIN_INSUFFICIENT_INPUT");
        assertThat(saved.getDeciderId()).isEqualTo("widyu-server");
        assertThat(saved.getDeciderVersion()).isEqualTo("abstain-v1");
        assertThat(saved.getWindowStartMs()).isEqualTo(FIRST_TS_MS);
        assertThat(saved.getWindowEndMs()).isEqualTo(FIRST_TS_MS + 997);
        assertThat(saved.getFeatureSupportEndMs()).isEqualTo(FIRST_TS_MS + 997);
        assertThat(saved.getHrBpm()).isNull();
        assertThat(saved.getReason()).isNull();
        assertThat(saved.getSeverity()).isNull();
    }

    @Test
    @DisplayName("회차가 없는 배치는 입력 부족이어도 연구 판정 보류를 남기지 않는다")
    void 회차가_없는_배치는_입력_부족이어도_연구_판정_보류를_남기지_않는다() {
        // given
        Member member = member();
        givenNoExistingSamples();

        // when
        service().storeAndAssess(
                member, BATCH_ID, null, true, null, List.of(sample(0, FIRST_TS_MS, "UNRELIABLE")),
                System.currentTimeMillis());

        // then
        then(decisionRecordPersistenceService).should(never()).save(any());
        then(heartRatePersistenceService).should().saveBatchSample(
                eq(member), eq(0), any(), eq(HeartRateStatus.UNKNOWN), eq(false),
                eq("UNRELIABLE"), eq(BATCH_ID), isNull());
    }

    @Test
    @DisplayName("위급으로 판정하면 판정 행 하나에 필수 필드와 심박 근거가 남는다")
    void 위급으로_판정하면_판정_행_하나에_필수_필드와_심박_근거가_남는다() {
        // given
        Member member = member();
        givenNoExistingSamples();
        given(heartRateAnomalyDetector.detect(eq(MEMBER_ID), any(), anyString()))
                .willReturn(new DetectionResult(HeartRateStatus.EMERGENCY, true, "EMERGENCY", REASON));
        long serverReceivedAtMs = FIRST_TS_MS + 400L;

        // when
        service().storeAndAssess(
                member, BATCH_ID, RUN_ID, true, null, List.of(sample(185, FIRST_TS_MS, "HIGH")), serverReceivedAtMs);

        // then
        DecisionRecord saved = decisionPassedToSave();
        assertThat(saved.getDecisionId()).startsWith("dec-");
        assertThat(saved.getMemberId()).isEqualTo(MEMBER_ID);
        assertThat(saved.getRunId()).isEqualTo(RUN_ID);
        assertThat(saved.getStreamIdsUsed()).isEqualTo("[\"%s\"]".formatted(BATCH_ID));
        assertThat(saved.getDecisionOutput()).isEqualTo("ALERT");
        assertThat(saved.getDeciderId()).isEqualTo("widyu-ai-hr");
        assertThat(saved.getDeciderVersion()).isEqualTo("ver7");
        assertThat(saved.getInputCutoffMs()).isEqualTo(serverReceivedAtMs);
        assertThat(saved.getModelAvailableAtServerMaxMs()).isEqualTo(serverReceivedAtMs);
        assertThat(saved.getFeatureSupportEndMs()).isEqualTo(FIRST_TS_MS);
        assertThat(saved.getWindowStartMs()).isEqualTo(FIRST_TS_MS);
        assertThat(saved.getWindowEndMs()).isEqualTo(FIRST_TS_MS);
        assertThat(saved.getDecisionAtMs()).isNotNull();
        assertThat(saved.getSeverity()).isEqualTo("EMERGENCY");
        assertThat(saved.getTriggerPath()).isNull();
        assertThat(saved.getAlertDelivered()).isFalse();
        assertThat(saved.getHrBpm()).isEqualTo(185);
        assertThat(saved.getHrMeasuredAtMs()).isEqualTo(FIRST_TS_MS);
        assertThat(saved.getHrAccuracy()).isEqualTo("HIGH");
        assertThat(saved.getReason()).isEqualTo(REASON);
    }

    @Test
    @DisplayName("회차가 없는 배치는 위급이어도 연구 판정 행을 남기지 않는다")
    void 회차가_없는_배치는_위급이어도_연구_판정_행을_남기지_않는다() {
        // given
        Member member = member();
        givenNoExistingSamples();
        given(heartRateAnomalyDetector.detect(eq(MEMBER_ID), any(), anyString()))
                .willReturn(new DetectionResult(HeartRateStatus.EMERGENCY, true, "EMERGENCY", REASON));

        // when
        service().storeAndAssess(
                member, BATCH_ID, null, true, null, List.of(sample(185, FIRST_TS_MS, "HIGH")),
                System.currentTimeMillis());

        // then
        then(decisionRecordPersistenceService).should(never()).save(any());
        then(heartRatePersistenceService).should().saveBatchSample(
                eq(member), eq(185), any(), eq(HeartRateStatus.EMERGENCY), eq(true),
                eq("HIGH"), eq(BATCH_ID), isNull());
    }

    @Test
    @DisplayName("위급으로 판정하면 판정 행을 심박 저장과 같은 트랜잭션에 넘기고 커밋 뒤 사건을 연다")
    void 위급으로_판정하면_판정_행을_심박_저장과_같은_트랜잭션에_넘긴다() {
        // given
        Member member = member();
        givenNoExistingSamples();
        given(heartRateAnomalyDetector.detect(eq(MEMBER_ID), any(), anyString()))
                .willReturn(new DetectionResult(HeartRateStatus.EMERGENCY, true, "EMERGENCY", REASON));

        // when
        service().storeAndAssess(
                member, BATCH_ID, RUN_ID, true, null, List.of(sample(185, FIRST_TS_MS, "HIGH")),
                System.currentTimeMillis());

        // then
        // 판정 행을 먼저 따로 커밋하면 심박 저장이 실패했을 때 알림 없이 판정만 남는다(LLD-0053 5.1).
        then(decisionRecordPersistenceService).should(never()).save(any());
        DecisionRecord passed = decisionPassedToSave();
        assertThat(passed.getDecisionOutput()).isEqualTo("ALERT");
        // 위급 사건은 그 저장이 커밋된 뒤 판정을 실어 연다(LLD-0160).
        InOrder inOrder = inOrder(heartRatePersistenceService);
        inOrder.verify(heartRatePersistenceService).saveBatchSample(
                eq(member), eq(185), any(), eq(HeartRateStatus.EMERGENCY), eq(true),
                eq("HIGH"), eq(BATCH_ID), eq(passed));
        inOrder.verify(heartRatePersistenceService).notifyEmergency(eq(MEMBER_ID), eq(passed), any());
        // 주소 채우기는 카카오를 기다리므로 최신값 갱신 뒤에 한다(#1287).
        inOrder.verify(heartRatePersistenceService).updateLatestResult(eq(MEMBER_ID), any(), any(), any());
        inOrder.verify(heartRatePersistenceService).fillEmergencyAddress(eq(MEMBER_ID), any());
    }

    @Test
    @DisplayName("판정 행 조립이 실패해도 심박은 판정 없이 그대로 저장한다")
    void 판정_행_조립이_실패해도_심박은_판정_없이_그대로_저장한다() {
        // given
        Member member = member();
        givenNoExistingSamples();
        given(heartRateAnomalyDetector.detect(eq(MEMBER_ID), any(), anyString()))
                .willReturn(new DetectionResult(HeartRateStatus.EMERGENCY, true, "EMERGENCY", REASON));
        // sensor.heart-ai 설정이 빠진 환경이다. 판정기 이름을 읽다 터진다.
        SensorProperties withoutHeartAi = new SensorProperties(
                32_768, null, null,
                new SensorProperties.FallAi(false, "", "/api/fall", 300, 15, 60, 300, "widyu-server", "abstain-v1"),
                null,
                new SensorProperties.Incident(60, 5000L, false, 5, 90),
                new SensorProperties.Followup(false, false, false),
                null);

        // when
        HeartRateBatchService.BatchOutcome outcome = service(withoutHeartAi).storeAndAssess(
                member, BATCH_ID, RUN_ID, true, null, List.of(sample(185, FIRST_TS_MS, "HIGH")),
                System.currentTimeMillis());

        // then
        assertThat(outcome.stored()).isEqualTo(1);
        then(heartRatePersistenceService).should().saveBatchSample(
                eq(member), eq(185), any(), eq(HeartRateStatus.EMERGENCY), eq(true),
                eq("HIGH"), eq(BATCH_ID), isNull());
    }

    @Test
    @DisplayName("위급을 기록해도 심박 값과 판정 사유는 어떤 로그에도 남지 않는다")
    void 위급을_기록해도_심박_값과_판정_사유는_어떤_로그에도_남지_않는다() {
        // given
        Member member = member();
        givenNoExistingSamples();
        given(heartRateAnomalyDetector.detect(eq(MEMBER_ID), any(), anyString()))
                .willReturn(new DetectionResult(HeartRateStatus.EMERGENCY, true, "EMERGENCY", REASON));
        Logger logger = (Logger) LoggerFactory.getLogger(HeartRateBatchService.class);
        Level oldLevel = logger.getLevel();
        logger.setLevel(Level.TRACE);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        try {
            // when
            service().storeAndAssess(
                    member, BATCH_ID, RUN_ID, true, null, List.of(sample(185, FIRST_TS_MS, "HIGH")),
                    System.currentTimeMillis());

            // then
            // 사유와 심박 값이 사는 곳은 판정 기록 행뿐이다(정책 1.5.5·1.5.11).
            // 판정 식별자는 무작위 hex라 우연히 "185"를 품을 수 있다. 검사가 흔들리지 않게 그 부분만 가린다.
            String decisionId = decisionPassedToSave().getDecisionId();
            assertThat(appender.list).isNotEmpty();
            for (ILoggingEvent event : appender.list) {
                assertThat(event.getFormattedMessage().replace(decisionId, "<decision-id>"))
                        .doesNotContain(REASON)
                        .doesNotContain("185")
                        .doesNotContain("EMERGENCY");
            }
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(oldLevel);
            appender.stop();
        }
    }

    @Test
    @DisplayName("이미 저장된 측정 시각의 샘플은 건너뛴다")
    void 이미_저장된_측정_시각의_샘플은_건너뛴다() {
        // given
        Member member = member();
        given(heartRateEventRepository.existsByMemberIdAndMeasuredAt(eq(MEMBER_ID), any()))
                .willReturn(true, false);
        given(heartRateAnomalyDetector.detect(eq(MEMBER_ID), any(), anyString()))
                .willReturn(new DetectionResult(HeartRateStatus.NORMAL, false, "NORMAL", REASON));

        // when
        HeartRateBatchService.BatchOutcome outcome = service().storeAndAssess(
                member, BATCH_ID, RUN_ID, true, null, List.of(
                        sample(71, FIRST_TS_MS, "HIGH"),
                        sample(72, FIRST_TS_MS + 997, "HIGH")),
                System.currentTimeMillis());

        // then
        // 재전송이나 단건 경로로 이미 들어온 시각이다. UK (member_id, measured_at)와 같은 판정이다.
        assertThat(outcome.stored()).isEqualTo(1);
        assertThat(outcome.skipped()).isEqualTo(1);
        then(heartRatePersistenceService).should(times(1)).saveBatchSample(
                any(), anyInt(), any(), any(), anyBoolean(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("마지막으로 저장한 샘플로 최신값을 갱신한다")
    void 마지막으로_저장한_샘플로_최신값을_갱신한다() {
        // given
        Member member = member();
        givenNoExistingSamples();
        given(heartRateAnomalyDetector.detect(eq(MEMBER_ID), any(), anyString()))
                .willReturn(new DetectionResult(HeartRateStatus.NORMAL, false, "NORMAL", REASON));

        // when
        // 순서가 뒤섞여 들어와도 잰 시각 순으로 처리한다.
        service().storeAndAssess(
                member, BATCH_ID, RUN_ID, true, null, List.of(
                        sample(72, FIRST_TS_MS + 997, "HIGH"),
                        sample(71, FIRST_TS_MS, "HIGH")),
                System.currentTimeMillis());

        // then
        ArgumentCaptor<LocalDateTime> measuredAt = ArgumentCaptor.forClass(LocalDateTime.class);
        then(heartRatePersistenceService).should().updateLatestResult(
                eq(MEMBER_ID), eq(HeartRateStatus.NORMAL), eq(72), measuredAt.capture());
        assertThat(measuredAt.getValue())
                .isEqualTo(LocalDateTime.of(2025, 10, 9, 17, 53, 21, 120_000_000));
    }

    @Test
    @DisplayName("저장한 샘플이 없으면 최신값을 갱신하지 않는다")
    void 저장한_샘플이_없으면_최신값을_갱신하지_않는다() {
        // given
        Member member = member();
        given(heartRateEventRepository.existsByMemberIdAndMeasuredAt(eq(MEMBER_ID), any()))
                .willReturn(true);

        // when
        HeartRateBatchService.BatchOutcome outcome = service().storeAndAssess(
                member, BATCH_ID, RUN_ID, true, null, List.of(sample(71, FIRST_TS_MS, "HIGH")),
                System.currentTimeMillis());

        // then
        assertThat(outcome.stored()).isZero();
        then(heartRatePersistenceService).should(never())
                .updateLatestResult(anyLong(), any(), anyInt(), any());
    }

    @Test
    @DisplayName("피부에 닿지 않은 표본은 심박 행과 AI 판정과 최신값에 넣지 않는다")
    void 피부에_닿지_않은_표본은_심박_행과_판정과_최신값에_넣지_않는다() {
        // given
        Member member = member();
        givenNoExistingSamples();
        given(heartRateAnomalyDetector.detect(eq(MEMBER_ID), any(), anyString()))
                .willReturn(new DetectionResult(HeartRateStatus.NORMAL, false, "NORMAL", REASON));

        // when
        HeartRateBatchService.BatchOutcome outcome = service().storeAndAssess(
                member, BATCH_ID, RUN_ID, true, null, List.of(
                        sample(71, FIRST_TS_MS, "HIGH"),
                        sample(0, FIRST_TS_MS + 997, "NO_CONTACT"),
                        sample(55, FIRST_TS_MS + 1995, "NO_CONTACT")),
                System.currentTimeMillis());

        // then
        assertThat(outcome.stored()).isEqualTo(1);
        assertThat(outcome.aiSkipped()).isEqualTo(2);
        then(heartRateAnomalyDetector).should(times(1)).detect(anyLong(), any(), anyString());
        then(heartRatePersistenceService).should(times(1)).saveBatchSample(
                eq(member), eq(71), any(), eq(HeartRateStatus.NORMAL), eq(false),
                eq("HIGH"), eq(BATCH_ID), isNull());
        then(heartRatePersistenceService).should().updateLatestResult(
                eq(MEMBER_ID), eq(HeartRateStatus.NORMAL), eq(71), any());
    }

    @Test
    @DisplayName("표본이 모두 피부에 닿지 않았으면 심박 행과 최신값과 판정 보류를 남기지 않는다")
    void 표본이_모두_피부에_닿지_않았으면_아무_판정_자료도_남기지_않는다() {
        // given
        Member member = member();

        // when
        HeartRateBatchService.BatchOutcome outcome = service().storeAndAssess(
                member, BATCH_ID, RUN_ID, true, null, List.of(
                        sample(0, FIRST_TS_MS, "NO_CONTACT"),
                        sample(0, FIRST_TS_MS + 997, "NO_CONTACT")),
                System.currentTimeMillis());

        // then
        assertThat(outcome.stored()).isZero();
        assertThat(outcome.aiSkipped()).isEqualTo(2);
        then(heartRateAnomalyDetector).should(never()).detect(anyLong(), any(), anyString());
        then(heartRatePersistenceService).should(never()).saveBatchSample(
                any(), any(), any(), any(), anyBoolean(), any(), any(), any());
        then(heartRatePersistenceService).should(never())
                .updateLatestResult(anyLong(), any(), anyInt(), any());
        then(decisionRecordPersistenceService).should(never()).save(any());
    }

    @Test
    @DisplayName("전부 중복인 재전송 배치는 판정 행을 남기지 않는다")
    void 전부_중복인_재전송_배치는_판정_행을_남기지_않는다() {
        // given
        Member member = member();
        given(heartRateEventRepository.existsByMemberIdAndMeasuredAt(eq(MEMBER_ID), any()))
                .willReturn(true);

        // when
        HeartRateBatchService.BatchOutcome outcome = service().storeAndAssess(
                member, BATCH_ID, RUN_ID, true, null, List.of(
                        sample(71, FIRST_TS_MS, "HIGH"),
                        sample(72, FIRST_TS_MS + 997, "UNRELIABLE")),
                System.currentTimeMillis());

        // then
        // 이미 판정한 시각이 다시 온 것이라 입력 부족이 아니다. 재전송 횟수만큼 없던 「판정 불가」가 쌓이면 안 된다.
        assertThat(outcome.skipped()).isEqualTo(2);
        then(decisionRecordPersistenceService).should(never()).save(any());
        then(heartRateAnomalyDetector).should(never()).detect(anyLong(), any(), anyString());
    }

    @Test
    @DisplayName("동시 재전송이 같은 시각을 먼저 저장해 UK 충돌하면 그 샘플을 건너뛰고 나머지를 저장한다")
    void 동시_재전송이_먼저_저장한_샘플은_건너뛰고_나머지를_저장한다() {
        // given
        Member member = member();
        // 첫 샘플: 조회 없음 → 저장 충돌 → 재확인 있음. 둘째 샘플: 조회 없음.
        given(heartRateEventRepository.existsByMemberIdAndMeasuredAt(eq(MEMBER_ID), any()))
                .willReturn(false, true, false);
        given(heartRateAnomalyDetector.detect(eq(MEMBER_ID), any(), anyString()))
                .willReturn(new DetectionResult(HeartRateStatus.NORMAL, false, "NORMAL", REASON));
        willThrow(IntegrityViolationFixture.violating(IntegrityViolationFixture.HEART_EVENT_UK))
                .willDoNothing()
                .given(heartRatePersistenceService).saveBatchSample(
                        any(), anyInt(), any(), any(), anyBoolean(), anyString(), anyString(), any());

        // when
        HeartRateBatchService.BatchOutcome outcome = service().storeAndAssess(
                member, BATCH_ID, RUN_ID, true, null, List.of(
                        sample(71, FIRST_TS_MS, "HIGH"),
                        sample(72, FIRST_TS_MS + 997, "HIGH")),
                System.currentTimeMillis());

        // then
        // 늦은 요청은 실패가 아니다. 배치 행 UK 처리로 DUPLICATE가 된다(LLD-0089).
        assertThat(outcome.stored()).isEqualTo(1);
        assertThat(outcome.skipped()).isEqualTo(1);
        then(heartRatePersistenceService).should().updateLatestResult(
                eq(MEMBER_ID), eq(HeartRateStatus.NORMAL), eq(72), any());
    }

    @Test
    @DisplayName("동시 재전송이 먼저 저장한 샘플은 정상 판정 건수에 넣지 않는다")
    void 동시_재전송이_먼저_저장한_샘플은_정상_판정_건수에_넣지_않는다() {
        // given
        Member member = member();
        given(heartRateEventRepository.existsByMemberIdAndMeasuredAt(eq(MEMBER_ID), any()))
                .willReturn(false, true, false);
        given(heartRateAnomalyDetector.detect(eq(MEMBER_ID), any(), anyString()))
                .willReturn(new DetectionResult(HeartRateStatus.NORMAL, false, "NORMAL", REASON));
        willThrow(IntegrityViolationFixture.violating(IntegrityViolationFixture.HEART_EVENT_UK))
                .willDoNothing()
                .given(heartRatePersistenceService).saveBatchSample(
                        any(), anyInt(), any(), any(), anyBoolean(), anyString(), anyString(), any());

        // when
        service().storeAndAssess(
                member, BATCH_ID, RUN_ID, true, null, List.of(
                        sample(71, FIRST_TS_MS, "HIGH"),
                        sample(72, FIRST_TS_MS + 997, "HIGH")),
                System.currentTimeMillis());

        // then
        // AI는 두 번 판정했지만 저장된 것은 하나다. 먼저 저장한 요청이 이미 그 판정을 셌다.
        assertThat(meterRegistry.get("heart.decision").tag("output", "NO_ALERT").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("심박 UK 충돌 뒤 재확인에서 행이 없으면 원래 예외를 던진다")
    void 심박_UK_충돌_뒤_행이_없으면_원래_예외를_던진다() {
        // given
        Member member = member();
        givenNoExistingSamples();
        DataIntegrityViolationException integrityError = IntegrityViolationFixture.violating(IntegrityViolationFixture.HEART_EVENT_UK);
        willThrow(integrityError).given(heartRatePersistenceService).saveBatchSample(
                any(), anyInt(), any(), any(), anyBoolean(), anyString(), anyString(), any());

        // when & then
        // 이름이 UK여도 행이 없으면 건너뛸 근거가 없다(LLD-0089 AC6).
        assertThatThrownBy(() -> service().storeAndAssess(
                member, BATCH_ID, null, true, null, List.of(sample(0, FIRST_TS_MS, "UNRELIABLE")),
                System.currentTimeMillis()))
                .isSameAs(integrityError);
    }

    @Test
    @DisplayName("같은 트랜잭션의 다른 제약에 걸리면 그 사이 같은 시각 행이 생겼어도 원래 예외를 던진다")
    void 다른_제약에_걸리면_같은_시각_행이_있어도_원래_예외를_던진다() {
        // given
        Member member = member();
        // 첫 조회는 비어 있고, 이후에는 동시 요청이 저장한 행이 보이는 상황이다.
        given(heartRateEventRepository.existsByMemberIdAndMeasuredAt(eq(MEMBER_ID), any()))
                .willReturn(false, true);
        DataIntegrityViolationException integrityError =
                IntegrityViolationFixture.violating(IntegrityViolationFixture.HEART_EMERGENCY_UK);
        willThrow(integrityError).given(heartRatePersistenceService).saveBatchSample(
                any(), anyInt(), any(), any(), anyBoolean(), anyString(), anyString(), any());

        // when & then
        // 위급·판정 행의 실패를 중복으로 삼키면 알림이 빠진 채 DUPLICATE가 나간다(#789).
        assertThatThrownBy(() -> service().storeAndAssess(
                member, BATCH_ID, null, true, null, List.of(sample(0, FIRST_TS_MS, "UNRELIABLE")),
                System.currentTimeMillis()))
                .isSameAs(integrityError);
    }

    @Test
    @DisplayName("무결성 오류 뒤 재확인 조회가 실패하면 원래 예외에 재확인 실패를 덧붙여 던진다")
    void 무결성_오류_뒤_재확인이_실패하면_원래_예외를_던진다() {
        // given
        Member member = member();
        DataIntegrityViolationException integrityError = IntegrityViolationFixture.violating(IntegrityViolationFixture.HEART_EVENT_UK);
        DataAccessResourceFailureException recheckFailure = new DataAccessResourceFailureException("연결 끊김");
        given(heartRateEventRepository.existsByMemberIdAndMeasuredAt(eq(MEMBER_ID), any()))
                .willReturn(false)
                .willThrow(recheckFailure);
        willThrow(integrityError).given(heartRatePersistenceService).saveBatchSample(
                any(), anyInt(), any(), any(), anyBoolean(), anyString(), anyString(), any());

        // when & then
        assertThatThrownBy(() -> service().storeAndAssess(
                member, BATCH_ID, null, true, null, List.of(sample(0, FIRST_TS_MS, "UNRELIABLE")),
                System.currentTimeMillis()))
                .isSameAs(integrityError)
                .hasSuppressedException(recheckFailure);
    }

    // ── 착용 게이트(LLD-0126) ─────────────────────────────────────────────

    @Test
    @DisplayName("착용 게이트를 켜고 미착용 배치를 받으면 AI 없이 저장하고 착용 불확실 판정 보류 한 줄을 남긴다")
    void 착용_게이트를_켜고_미착용_배치를_받으면_AI_없이_저장하고_착용_불확실_판정_보류를_남긴다() {
        // given
        Member member = member();
        givenNoExistingSamples();
        givenDecisionSaved();

        // when
        HeartRateBatchService.BatchOutcome outcome = service(propertiesWithWearGate()).storeAndAssess(
                member, BATCH_ID, RUN_ID, false, null, List.of(
                        sample(25, FIRST_TS_MS, "HIGH"),
                        sample(26, FIRST_TS_MS + 997, "HIGH")),
                System.currentTimeMillis());

        // then
        assertThat(outcome.stored()).isEqualTo(2);
        assertThat(outcome.aiSkipped()).isEqualTo(2);
        then(heartRateAnomalyDetector).should(never()).detect(anyLong(), any(), anyString());
        then(heartRatePersistenceService).should(times(2)).saveBatchSample(
                eq(member), anyInt(), any(), eq(HeartRateStatus.UNKNOWN), eq(false),
                eq("HIGH"), eq(BATCH_ID), isNull());

        DecisionRecord saved = savedDecision();
        assertThat(saved.getDecisionId()).isEqualTo("dec-ab-" + BATCH_ID);
        assertThat(saved.getDecisionOutput()).isEqualTo("ABSTAIN_INSUFFICIENT_INPUT");
        assertThat(saved.getReason()).isEqualTo("WEAR_UNCERTAIN");
        assertThat(saved.getHrBpm()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNKNOWN", "WORN_INVALID", "PLANNED_NOT_WORN", "ACTUAL_NOT_WORN"})
    @DisplayName("착용 게이트를 켜면 착용 중이어도 착용 상태가 불확실한 배치는 판정하지 않는다")
    void 착용_게이트를_켜면_착용_중이어도_착용_상태가_불확실한_배치는_판정하지_않는다(String wearState) {
        // given
        Member member = member();
        givenNoExistingSamples();
        givenDecisionSaved();

        // when
        service(propertiesWithWearGate()).storeAndAssess(
                member, BATCH_ID, RUN_ID, true, wearState, List.of(sample(25, FIRST_TS_MS, "HIGH")),
                System.currentTimeMillis());

        // then
        then(heartRateAnomalyDetector).should(never()).detect(anyLong(), any(), anyString());
        assertThat(savedDecision().getReason()).isEqualTo("WEAR_UNCERTAIN");
    }

    @Test
    @DisplayName("착용 게이트를 켜도 착용 상태 없이 착용 중이면 지금처럼 AI로 판정한다")
    void 착용_게이트를_켜도_착용_상태_없이_착용_중이면_AI로_판정한다() {
        // given
        Member member = member();
        givenNoExistingSamples();
        given(heartRateAnomalyDetector.detect(eq(MEMBER_ID), any(), eq("UNKNOWN")))
                .willReturn(new DetectionResult(HeartRateStatus.NORMAL, false, "NORMAL", REASON));

        // when
        service(propertiesWithWearGate()).storeAndAssess(
                member, BATCH_ID, RUN_ID, true, null, List.of(sample(71, FIRST_TS_MS, "HIGH")),
                System.currentTimeMillis());

        // then
        then(heartRateAnomalyDetector).should().detect(eq(MEMBER_ID), any(), eq("UNKNOWN"));
        then(decisionRecordPersistenceService).should(never()).save(any());
    }

    @Test
    @DisplayName("착용 게이트를 끄면 미착용 배치도 지금처럼 AI로 판정한다")
    void 착용_게이트를_끄면_미착용_배치도_AI로_판정한다() {
        // given
        Member member = member();
        givenNoExistingSamples();
        given(heartRateAnomalyDetector.detect(eq(MEMBER_ID), any(), eq("UNKNOWN")))
                .willReturn(new DetectionResult(HeartRateStatus.NORMAL, false, "NORMAL", REASON));

        // when
        service().storeAndAssess(
                member, BATCH_ID, RUN_ID, false, "ACTUAL_NOT_WORN", List.of(sample(71, FIRST_TS_MS, "HIGH")),
                System.currentTimeMillis());

        // then
        then(heartRateAnomalyDetector).should().detect(eq(MEMBER_ID), any(), eq("UNKNOWN"));
        then(decisionRecordPersistenceService).should(never()).save(any());
    }

    @Test
    @DisplayName("회차가 없는 착용 불확실 배치는 판정 행 없이 착용 불확실 카운터만 올린다")
    void 회차가_없는_착용_불확실_배치는_판정_행_없이_카운터만_올린다() {
        // given
        Member member = member();
        givenNoExistingSamples();

        // when
        service(propertiesWithWearGate()).storeAndAssess(
                member, BATCH_ID, null, false, null, List.of(sample(25, FIRST_TS_MS, "HIGH")),
                System.currentTimeMillis());

        // then
        then(decisionRecordPersistenceService).should(never()).save(any());
        assertThat(wearUncertainCount()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("착용 불확실 배치의 샘플이 전부 중복이면 판정 행도 카운터도 남기지 않는다")
    void 착용_불확실_배치의_샘플이_전부_중복이면_판정_행도_카운터도_남기지_않는다() {
        // given
        Member member = member();
        given(heartRateEventRepository.existsByMemberIdAndMeasuredAt(eq(MEMBER_ID), any())).willReturn(true);

        // when
        service(propertiesWithWearGate()).storeAndAssess(
                member, BATCH_ID, RUN_ID, false, null, List.of(sample(25, FIRST_TS_MS, "HIGH")),
                System.currentTimeMillis());

        // then
        then(decisionRecordPersistenceService).should(never()).save(any());
        assertThat(wearUncertainCount()).isZero();
    }

    @Test
    @DisplayName("같은 배치의 판정 보류가 이미 있으면 실패 로그 없이 중복으로 넘기고 심박 저장은 그대로다")
    void 같은_배치의_판정_보류가_이미_있으면_실패_로그_없이_중복으로_넘긴다() {
        // given
        Member member = member();
        givenNoExistingSamples();
        willThrow(IntegrityViolationFixture.violating("decision_record.uk_decision_record_decision_id"))
                .given(decisionRecordPersistenceService).save(any());
        ListAppender<ILoggingEvent> appender = attachAppender();

        try {
            // when
            HeartRateBatchService.BatchOutcome outcome = service(propertiesWithWearGate()).storeAndAssess(
                    member, BATCH_ID, RUN_ID, false, null, List.of(sample(25, FIRST_TS_MS, "HIGH")),
                    System.currentTimeMillis());

            // then
            assertThat(outcome.stored()).isEqualTo(1);
            assertThat(appender.list).noneMatch(event -> event.getLevel() == Level.WARN);
            assertThat(appender.list).anyMatch(event -> event.getFormattedMessage().contains("판정 기록 중복"));
        } finally {
            detachAppender(appender);
        }
    }

    @Test
    @DisplayName("판정 보류 저장이 다른 제약 때문에 실패하면 실패 로그를 남기고 심박 저장은 그대로다")
    void 판정_보류_저장이_다른_제약_때문에_실패하면_실패_로그를_남긴다() {
        // given
        Member member = member();
        givenNoExistingSamples();
        willThrow(IntegrityViolationFixture.violating("decision_record.fk_decision_record_member"))
                .given(decisionRecordPersistenceService).save(any());
        ListAppender<ILoggingEvent> appender = attachAppender();

        try {
            // when
            HeartRateBatchService.BatchOutcome outcome = service(propertiesWithWearGate()).storeAndAssess(
                    member, BATCH_ID, RUN_ID, false, null, List.of(sample(25, FIRST_TS_MS, "HIGH")),
                    System.currentTimeMillis());

            // then
            assertThat(outcome.stored()).isEqualTo(1);
            assertThat(appender.list).anyMatch(event -> event.getLevel() == Level.WARN
                    && event.getFormattedMessage().contains("판정 기록 실패"));
        } finally {
            detachAppender(appender);
        }
    }

    private double wearUncertainCount() {
        io.micrometer.core.instrument.Counter counter = meterRegistry.find("heart.wear_uncertain").counter();
        if (counter == null) {
            return 0;
        }
        return counter.count();
    }

    /** 중복 기록은 INFO라 로거 수준을 INFO로 맞추고, 떼어낼 때 원래대로(상속) 돌린다. */
    private ListAppender<ILoggingEvent> attachAppender() {
        Logger logger = (Logger) LoggerFactory.getLogger(HeartRateBatchService.class);
        logger.setLevel(Level.INFO);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }

    private void detachAppender(ListAppender<ILoggingEvent> appender) {
        Logger logger = (Logger) LoggerFactory.getLogger(HeartRateBatchService.class);
        logger.detachAppender(appender);
        logger.setLevel(null);
    }

    // 활동 상태 전송 스위치 (LLD-0138)

    @Test
    @DisplayName("활동 상태 스위치가 꺼져 있으면 구간을 조회하지 않고 AI에 UNKNOWN을 보낸다")
    void 활동_상태_스위치가_꺼져_있으면_구간을_조회하지_않고_UNKNOWN을_보낸다() {
        // given
        Member member = member();
        givenNoExistingSamples();
        given(heartRateAnomalyDetector.detect(eq(MEMBER_ID), any(), anyString()))
                .willReturn(new DetectionResult(HeartRateStatus.NORMAL, false, "NORMAL", null));

        // when
        service().storeAndAssess(member, BATCH_ID, RUN_ID, true, null, List.of(
                sample(71, FIRST_TS_MS, "HIGH"),
                sample(72, FIRST_TS_MS + 1000, "HIGH")), System.currentTimeMillis());

        // then
        ArgumentCaptor<String> context = ArgumentCaptor.forClass(String.class);
        then(heartRateAnomalyDetector).should(times(2)).detect(eq(MEMBER_ID), any(), context.capture());
        assertThat(context.getAllValues()).containsOnly("UNKNOWN");
        then(activityStateService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("활동 상태 스위치를 켜면 샘플 측정 시각마다 그 시각의 활동 상태를 AI에 보낸다")
    void 활동_상태_스위치를_켜면_샘플_측정_시각의_활동_상태를_AI에_보낸다() {
        // given
        Member member = member();
        givenNoExistingSamples();
        given(activityStateService.contexts(MEMBER_ID, FIRST_TS_MS, FIRST_TS_MS + 1000))
                .willReturn(tsMs -> {
                    if (tsMs == FIRST_TS_MS) {
                        return "REST";
                    }
                    return "RECOVERY";
                });
        given(heartRateAnomalyDetector.detect(eq(MEMBER_ID), any(), anyString()))
                .willReturn(new DetectionResult(HeartRateStatus.NORMAL, false, "NORMAL", null));

        // when: 역순으로 와도 측정 시각 순으로 판정한다
        service(propertiesWithActivityContext()).storeAndAssess(member, BATCH_ID, RUN_ID, true, null, List.of(
                sample(72, FIRST_TS_MS + 1000, "HIGH"),
                sample(71, FIRST_TS_MS, "HIGH")), System.currentTimeMillis());

        // then
        ArgumentCaptor<String> context = ArgumentCaptor.forClass(String.class);
        then(heartRateAnomalyDetector).should(times(2)).detect(eq(MEMBER_ID), any(), context.capture());
        assertThat(context.getAllValues()).containsExactly("REST", "RECOVERY");
    }

    @Test
    @DisplayName("활동 상태 조회가 실패하면 UNKNOWN으로 판정하고 심박은 그대로 저장한다")
    void 활동_상태_조회가_실패하면_UNKNOWN으로_판정하고_심박은_저장한다() {
        // given
        Member member = member();
        givenNoExistingSamples();
        willThrow(new DataAccessResourceFailureException("DB 연결 실패"))
                .given(activityStateService).contexts(anyLong(), anyLong(), anyLong());
        given(heartRateAnomalyDetector.detect(eq(MEMBER_ID), any(), anyString()))
                .willReturn(new DetectionResult(HeartRateStatus.NORMAL, false, "NORMAL", null));

        // when
        HeartRateBatchService.BatchOutcome outcome = service(propertiesWithActivityContext()).storeAndAssess(
                member, BATCH_ID, RUN_ID, true, null, List.of(sample(71, FIRST_TS_MS, "HIGH")),
                System.currentTimeMillis());

        // then
        assertThat(outcome.stored()).isEqualTo(1);
        then(heartRateAnomalyDetector).should().detect(eq(MEMBER_ID), any(), eq("UNKNOWN"));
    }

    @Test
    @DisplayName("AI가 flatline_arrest 사유로 위급을 내면 사유는 판정 기록에만 남고 심박 저장값에는 상태만 간다")
    void AI가_flatline_arrest_사유로_위급을_내면_사유는_판정_기록에만_남는다() {
        // given
        Member member = member();
        givenNoExistingSamples();
        given(heartRateAnomalyDetector.detect(eq(MEMBER_ID), any(), anyString()))
                .willReturn(new DetectionResult(HeartRateStatus.EMERGENCY, true, "EMERGENCY", "flatline_arrest"));

        // when
        service().storeAndAssess(member, BATCH_ID, RUN_ID, true, null, List.of(sample(22, FIRST_TS_MS, "HIGH")),
                System.currentTimeMillis());

        // then
        // 보호자 조회·방송·푸시는 심박 행과 최신값(상태·bpm·시각)에서 만든다. 사유가 실릴 자리가 없다(ADR-0042 결정 5).
        assertThat(decisionPassedToSave().getReason()).isEqualTo("flatline_arrest");
        then(heartRatePersistenceService).should()
                .updateLatestResult(eq(MEMBER_ID), eq(HeartRateStatus.EMERGENCY), eq(22), any());
    }

    private SensorProperties propertiesWithActivityContext() {
        return new SensorProperties(
                32_768, null, null,
                new SensorProperties.FallAi(false, "", "/api/fall", 300, 15, 60, 300, "widyu-server", "abstain-v1"),
                new SensorProperties.HeartAi("widyu-ai-hr", "ver7", false, true),
                new SensorProperties.Incident(60, 5000L, false, 5, 90),
                new SensorProperties.Followup(false, false, false),
                null);
    }

    private SensorProperties propertiesWithWearGate() {
        return new SensorProperties(
                32_768, null, null,
                new SensorProperties.FallAi(false, "", "/api/fall", 300, 15, 60, 300, "widyu-server", "abstain-v1"),
                new SensorProperties.HeartAi("widyu-ai-hr", "ver7", true, false),
                new SensorProperties.Incident(60, 5000L, false, 5, 90),
                new SensorProperties.Followup(false, false, false),
                null);
    }

    private HeartRateBatchService service() {
        return service(properties());
    }

    private HeartRateBatchService service(SensorProperties sensorProperties) {
        return new HeartRateBatchService(
                heartRateAnomalyDetector, heartRatePersistenceService, heartRateEventRepository,
                decisionRecordPersistenceService, sensorProperties, meterRegistry, activityStateService);
    }

    /** 판정 행은 심박 저장과 한 트랜잭션에 묶이므로 saveBatchSample 인자로 건너간다. */
    private DecisionRecord decisionPassedToSave() {
        ArgumentCaptor<DecisionRecord> captor = ArgumentCaptor.forClass(DecisionRecord.class);
        then(heartRatePersistenceService).should().saveBatchSample(
                any(), anyInt(), any(), any(), anyBoolean(), anyString(), anyString(), captor.capture());
        return captor.getValue();
    }

    private SensorProperties properties() {
        return new SensorProperties(
                32_768, null, null,
                new SensorProperties.FallAi(false, "", "/api/fall", 300, 15, 60, 300, "widyu-server", "abstain-v1"),
                new SensorProperties.HeartAi("widyu-ai-hr", "ver7", false, false),
                new SensorProperties.Incident(60, 5000L, false, 5, 90),
                new SensorProperties.Followup(false, false, false),
                null);
    }

    /** 저장 서비스는 받은 행을 그대로 돌려준다. 식별자는 서비스가 붙이므로 그대로 흘려보낸다. */
    private void givenDecisionSaved() {
        willAnswer(invocation -> invocation.getArgument(0))
                .given(decisionRecordPersistenceService).save(any());
    }

    private DecisionRecord savedDecision() {
        ArgumentCaptor<DecisionRecord> captor = ArgumentCaptor.forClass(DecisionRecord.class);
        then(decisionRecordPersistenceService).should().save(captor.capture());
        return captor.getValue();
    }

    private void givenNoExistingSamples() {
        given(heartRateEventRepository.existsByMemberIdAndMeasuredAt(eq(MEMBER_ID), any()))
                .willReturn(false);
    }

    private Member member() {
        Member member = Member.createMember(MemberType.SENIOR, "시니어", "01012345678");
        ReflectionTestUtils.setField(member, "id", MEMBER_ID);
        return member;
    }

    private HeartRateBatchRequest.Sample sample(int bpm, long tsMs, String accuracy) {
        return HeartRateBatchRequest.Sample.of(bpm, tsMs, accuracy);
    }
}

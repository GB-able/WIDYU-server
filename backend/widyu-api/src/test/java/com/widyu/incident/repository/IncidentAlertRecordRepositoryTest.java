package com.widyu.incident.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.widyu.decision.DecisionRecord;
import com.widyu.global.config.JpaAuditingConfig;
import com.widyu.incident.GuardianResponseType;
import com.widyu.incident.Incident;
import com.widyu.incident.IncidentGuardianResponse;
import com.widyu.incident.IncidentKind;
import com.widyu.incident.IncidentResponseValue;
import com.widyu.incident.ResponseVia;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.sensor.SensorBatch;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;

@DataJpaTest
@ActiveProfiles("test")
@Import(JpaAuditingConfig.class)
@DisplayName("IncidentAlertRecordRepository 알림 기록 조회 테스트")
class IncidentAlertRecordRepositoryTest {

    private static final long FROM_MS = 1_762_000_000_000L;
    private static final long TO_MS = FROM_MS + 86_400_000L;
    private static final String BATCH_ID = "01j8zhr0000000000000000001";
    private static final List<IncidentKind> ALERT_KINDS =
            List.of(IncidentKind.HR_ANOMALY, IncidentKind.FALL_SUSPECTED);

    @Autowired private IncidentAlertRecordRepository incidentAlertRecordRepository;
    @Autowired private TestEntityManager entityManager;

    @Test
    @DisplayName("회차 있는 알림을 조회하면 판정 기록의 근거와 판정 묶음의 착용 값이 한 줄에 붙는다")
    void 회차_있는_알림을_조회하면_판정_근거와_착용_값이_한_줄에_붙는다() {
        // given
        Member senior = persistSenior();
        entityManager.persist(hrBatch(senior));
        DecisionRecord decision = decision(senior.getId());
        decision.markDelivered("fcm-7", FROM_MS + 2_000L);
        ReflectionTestUtils.setField(decision, "alertDeviceReceivedAtMs", FROM_MS + 2_500L);
        entityManager.persist(decision);
        Incident incident = incident("inc-run", senior.getId(), "run-01", "dec-1", IncidentKind.HR_ANOMALY,
                FROM_MS + 1_000L);
        ReflectionTestUtils.setField(incident, "promptDisplayedAtMs", FROM_MS + 6_000L);
        ReflectionTestUtils.setField(incident, "response", IncidentResponseValue.OK);
        ReflectionTestUtils.setField(incident, "respondedAtMs", FROM_MS + 30_000L);
        entityManager.persistAndFlush(incident);

        // when
        List<IncidentAlertRow> rows = incidentAlertRecordRepository.findAlertRecords(FROM_MS, TO_MS, ALERT_KINDS);

        // then
        assertThat(rows).hasSize(1);
        IncidentAlertRow row = rows.get(0);
        assertThat(row.incidentRef()).isEqualTo("inc-run");
        assertThat(row.hrBpm()).isEqualTo(185);
        assertThat(row.hrAccuracy()).isEqualTo("HIGH");
        assertThat(row.reason()).isEqualTo("서맥");
        assertThat(row.onBody()).isTrue();
        assertThat(row.wearState()).isEqualTo("WORN_VALID");
        assertThat(row.alertDelivered()).isTrue();
        assertThat(row.alertAtMs()).isEqualTo(FROM_MS + 2_000L);
        assertThat(row.response()).isEqualTo(IncidentResponseValue.OK);
        assertThat(row.respondedAtMs()).isEqualTo(FROM_MS + 30_000L);
        assertThat(row.promptDisplayedAtMs()).isEqualTo(FROM_MS + 6_000L);
        assertThat(row.decisionAtMs()).isEqualTo(FROM_MS + 500L);
        assertThat(row.alertDeviceReceivedAtMs()).isEqualTo(FROM_MS + 2_500L);
    }

    @Test
    @DisplayName("회차로 조회하면 그 회차의 알림만 시각 순으로 돌려주고 도움 요청과 다른 회차는 뺀다")
    void 회차로_조회하면_그_회차의_알림만_돌려준다() {
        // given
        Member senior = persistSenior();
        entityManager.persist(incident("inc-late", senior.getId(), "run-01", null, IncidentKind.FALL_SUSPECTED,
                FROM_MS + 5_000L));
        entityManager.persist(incident("inc-early", senior.getId(), "run-01", null, IncidentKind.HR_ANOMALY,
                FROM_MS));
        entityManager.persist(incident("inc-help", senior.getId(), "run-01", null, IncidentKind.SELF_HELP_REQUEST,
                FROM_MS + 2_000L));
        entityManager.persistAndFlush(incident("inc-other", senior.getId(), "run-02", null,
                IncidentKind.HR_ANOMALY, FROM_MS + 1_000L));

        // when
        List<IncidentAlertRow> rows = incidentAlertRecordRepository.findRunAlertRecords("run-01", ALERT_KINDS);

        // then
        assertThat(rows).extracting(IncidentAlertRow::incidentRef).containsExactly("inc-early", "inc-late");
        assertThat(rows).extracting(IncidentAlertRow::promptDisplayedAtMs).containsOnlyNulls();
    }

    @Test
    @DisplayName("회차 없는 알림을 조회하면 사건 값만 있고 판정 근거는 비어 있다")
    void 회차_없는_알림을_조회하면_판정_근거는_비어_있다() {
        // given
        Member senior = persistSenior();
        Incident incident = incident("inc-product", senior.getId(), null, null, IncidentKind.HR_ANOMALY,
                FROM_MS + 1_000L);
        incident.markInitialAlertSent(FROM_MS + 1_000L);
        entityManager.persistAndFlush(incident);

        // when
        List<IncidentAlertRow> rows = incidentAlertRecordRepository.findAlertRecords(FROM_MS, TO_MS, ALERT_KINDS);

        // then
        assertThat(rows).hasSize(1);
        IncidentAlertRow row = rows.get(0);
        assertThat(row.initialAlertSentAtMs()).isEqualTo(FROM_MS + 1_000L);
        assertThat(row.detectionCount()).isEqualTo(1);
        assertThat(row.hrBpm()).isNull();
        assertThat(row.onBody()).isNull();
        assertThat(row.alertDelivered()).isNull();
    }

    @Test
    @DisplayName("기간 밖 알림과 어르신이 직접 누른 도움 요청은 조회하지 않고 알림 시각 순으로 돌려준다")
    void 기간_밖_알림과_도움_요청은_빼고_알림_시각_순으로_돌려준다() {
        // given
        Member senior = persistSenior();
        entityManager.persist(incident("inc-late", senior.getId(), null, null, IncidentKind.FALL_SUSPECTED,
                FROM_MS + 5_000L));
        entityManager.persist(incident("inc-early", senior.getId(), null, null, IncidentKind.HR_ANOMALY,
                FROM_MS));
        entityManager.persist(incident("inc-help", senior.getId(), null, null, IncidentKind.SELF_HELP_REQUEST,
                FROM_MS + 2_000L));
        entityManager.persist(incident("inc-before", senior.getId(), null, null, IncidentKind.HR_ANOMALY,
                FROM_MS - 1L));
        entityManager.persistAndFlush(incident("inc-at-end", senior.getId(), null, null, IncidentKind.HR_ANOMALY,
                TO_MS));

        // when
        List<IncidentAlertRow> rows = incidentAlertRecordRepository.findAlertRecords(FROM_MS, TO_MS, ALERT_KINDS);

        // then
        assertThat(rows).extracting(IncidentAlertRow::incidentRef).containsExactly("inc-early", "inc-late");
    }

    @Test
    @DisplayName("알림을 조회하면 기기 응답 시각, 화면 기기, 사후 판정, 119, 2차 알림 칸을 사건 값 그대로 돌려준다")
    void 알림을_조회하면_새_사건_칸을_사건_값_그대로_돌려준다() {
        // given
        Member senior = persistSenior();
        Incident incident = incident("inc-full", senior.getId(), null, null, IncidentKind.HR_ANOMALY,
                FROM_MS + 1_000L);
        ReflectionTestUtils.setField(incident, "deviceRespondedAtMs", FROM_MS + 20_000L);
        ReflectionTestUtils.setField(incident, "promptDisplayedVia", ResponseVia.WATCH);
        ReflectionTestUtils.setField(incident, "resolvedBy", 501L);
        ReflectionTestUtils.setField(incident, "resolvedAtMs", FROM_MS + 600_000L);
        ReflectionTestUtils.setField(incident, "emergencyCalledAtMs", FROM_MS + 120_000L);
        ReflectionTestUtils.setField(incident, "secondAlertDueAtMs", FROM_MS + 181_000L);
        ReflectionTestUtils.setField(incident, "secondAlertSentAtMs", FROM_MS + 181_500L);
        ReflectionTestUtils.setField(incident, "secondAlertCancelledAtMs", FROM_MS + 60_000L);
        entityManager.persist(incident);
        entityManager.persistAndFlush(incident("inc-empty", senior.getId(), null, null, IncidentKind.HR_ANOMALY,
                FROM_MS + 2_000L));

        // when
        List<IncidentAlertRow> rows = incidentAlertRecordRepository.findAlertRecords(FROM_MS, TO_MS, ALERT_KINDS);

        // then
        assertThat(rows).hasSize(2);
        IncidentAlertRow full = rows.get(0);
        assertThat(full.deviceRespondedAtMs()).isEqualTo(FROM_MS + 20_000L);
        assertThat(full.promptDisplayedVia()).isEqualTo(ResponseVia.WATCH);
        assertThat(full.resolvedBy()).isEqualTo(501L);
        assertThat(full.resolvedAtMs()).isEqualTo(FROM_MS + 600_000L);
        assertThat(full.emergencyCalledAtMs()).isEqualTo(FROM_MS + 120_000L);
        assertThat(full.secondAlertDueAtMs()).isEqualTo(FROM_MS + 181_000L);
        assertThat(full.secondAlertSentAtMs()).isEqualTo(FROM_MS + 181_500L);
        assertThat(full.secondAlertCancelledAtMs()).isEqualTo(FROM_MS + 60_000L);
        IncidentAlertRow empty = rows.get(1);
        assertThat(empty.deviceRespondedAtMs()).isNull();
        assertThat(empty.promptDisplayedVia()).isNull();
        assertThat(empty.resolvedBy()).isNull();
        assertThat(empty.secondAlertCancelledAtMs()).isNull();
    }

    @Test
    @DisplayName("보호자 여럿이 대응한 알림을 조회하면 알림 줄은 하나이고 대응은 모두 응답 시각과 id 순으로 나온다")
    void 보호자_여럿이_대응해도_알림은_한_줄이고_대응은_모두_나온다() {
        // given
        Member senior = persistSenior();
        Incident answered = incident("inc-answered", senior.getId(), "run-01", null, IncidentKind.HR_ANOMALY,
                FROM_MS + 1_000L);
        entityManager.persist(answered);
        Incident silent = incident("inc-silent", senior.getId(), "run-01", null, IncidentKind.FALL_SUSPECTED,
                FROM_MS + 2_000L);
        entityManager.persistAndFlush(silent);
        // 같은 밀리초의 두 대응은 먼저 저장된(id가 작은) 행이 앞이다.
        entityManager.persist(IncidentGuardianResponse.of(answered.getId(), 78L,
                GuardianResponseType.ACKNOWLEDGED, FROM_MS + 40_000L));
        entityManager.persist(IncidentGuardianResponse.of(answered.getId(), 77L,
                GuardianResponseType.CALL_INITIATED, FROM_MS + 40_000L));
        entityManager.persistAndFlush(IncidentGuardianResponse.of(answered.getId(), 77L,
                GuardianResponseType.ACKNOWLEDGED, FROM_MS + 30_000L));

        // when
        List<IncidentAlertRow> alerts = incidentAlertRecordRepository.findAlertRecords(FROM_MS, TO_MS, ALERT_KINDS);
        List<IncidentGuardianResponseRow> responses =
                incidentAlertRecordRepository.findGuardianResponses(FROM_MS, TO_MS, ALERT_KINDS);
        List<IncidentGuardianResponseRow> runResponses =
                incidentAlertRecordRepository.findRunGuardianResponses("run-01", ALERT_KINDS);

        // then
        assertThat(alerts).extracting(IncidentAlertRow::incidentRef).containsExactly("inc-answered", "inc-silent");
        assertThat(responses).extracting(IncidentGuardianResponseRow::guardianMemberId,
                        IncidentGuardianResponseRow::responseType)
                .containsExactly(
                        tuple(77L, GuardianResponseType.ACKNOWLEDGED),
                        tuple(78L, GuardianResponseType.ACKNOWLEDGED),
                        tuple(77L, GuardianResponseType.CALL_INITIATED));
        assertThat(responses).extracting(IncidentGuardianResponseRow::incidentRef).containsOnly("inc-answered");
        assertThat(responses.get(0).memberId()).isEqualTo(senior.getId());
        assertThat(runResponses).isEqualTo(responses);
    }

    @Test
    @DisplayName("보호자 대응을 기간으로 조회하면 알림 시각으로 고르고 도움 요청과 기간 밖 알림의 대응은 뺀다")
    void 보호자_대응은_알림_시각으로_고르고_도움_요청과_기간_밖은_뺀다() {
        // given
        Member senior = persistSenior();
        Incident inRange = incident("inc-in", senior.getId(), null, null, IncidentKind.HR_ANOMALY, TO_MS - 1L);
        Incident help = incident("inc-help", senior.getId(), null, null, IncidentKind.SELF_HELP_REQUEST,
                FROM_MS + 1_000L);
        Incident before = incident("inc-before", senior.getId(), null, null, IncidentKind.HR_ANOMALY, FROM_MS - 1L);
        entityManager.persist(inRange);
        entityManager.persist(help);
        entityManager.persistAndFlush(before);
        // 알림 시각이 기간 안이면 대응이 기간 뒤여도 싣는다.
        entityManager.persist(IncidentGuardianResponse.of(inRange.getId(), 77L,
                GuardianResponseType.ACKNOWLEDGED, TO_MS + 30_000L));
        entityManager.persist(IncidentGuardianResponse.of(help.getId(), 77L,
                GuardianResponseType.ACKNOWLEDGED, FROM_MS + 2_000L));
        entityManager.persistAndFlush(IncidentGuardianResponse.of(before.getId(), 77L,
                GuardianResponseType.ACKNOWLEDGED, FROM_MS + 2_000L));

        // when
        List<IncidentGuardianResponseRow> responses =
                incidentAlertRecordRepository.findGuardianResponses(FROM_MS, TO_MS, ALERT_KINDS);

        // then
        assertThat(responses).extracting(IncidentGuardianResponseRow::incidentRef).containsExactly("inc-in");
        assertThat(responses.get(0).respondedAtMs()).isEqualTo(TO_MS + 30_000L);
    }

    private Member persistSenior() {
        Member member = Member.createMember(MemberType.SENIOR, "시니어", "01012345678");
        entityManager.persistAndFlush(member);
        return member;
    }

    private Incident incident(String ref, Long memberId, String runId, String decisionId, IncidentKind kind,
                              long openedAtMs) {
        return Incident.builder().incidentRef(ref).memberId(memberId).runId(runId).decisionId(decisionId)
                .kind(kind).level("EMERGENCY").openedAtMs(openedAtMs).respondByMs(openedAtMs + 90_000L).build();
    }

    private DecisionRecord decision(Long memberId) {
        return DecisionRecord.builder()
                .decisionId("dec-1")
                .memberId(memberId)
                .runId("run-01")
                .streamIdsUsed("[\"" + BATCH_ID + "\"]")
                .decisionAtMs(FROM_MS + 500L)
                .decisionOutput("ALERT")
                .deciderId("widyu-ai-hr")
                .deciderVersion("ver7")
                .inputCutoffMs(FROM_MS + 400L)
                .featureSupportEndMs(FROM_MS + 300L)
                .modelAvailableAtServerMaxMs(FROM_MS + 400L)
                .windowStartMs(FROM_MS + 300L)
                .windowEndMs(FROM_MS + 300L)
                .severity("EMERGENCY")
                .triggerBatchId(BATCH_ID)
                .hrBpm(185)
                .hrMeasuredAtMs(FROM_MS + 300L)
                .hrAccuracy("HIGH")
                .reason("서맥")
                .build();
    }

    private SensorBatch hrBatch(Member member) {
        return SensorBatch.builder()
                .batchId(BATCH_ID)
                .member(member)
                .stream("hr")
                .source("watch")
                .deviceId("watch-1")
                .sessionId("s-1")
                .seq(1L)
                .runId("run-01")
                .bootId("b1")
                .clockMappingId("cm-1")
                .anchorElapsedNs(1L)
                .anchorEpochMs(FROM_MS)
                .uncertaintyMs(2.0)
                .sampleCount(3)
                .measuredAtStartMs(FROM_MS)
                .measuredAtEndMs(FROM_MS + 300L)
                .serverReceivedAtMs(FROM_MS + 400L)
                .acceptedAtMs(FROM_MS + 400L)
                .persistedAtMs(FROM_MS + 400L)
                .modelAvailableAtServerMs(FROM_MS + 400L)
                .onBody(true)
                .wearState("WORN_VALID")
                .qualityStatus("OK")
                .gyroBackfill(false)
                .isResend(false)
                .configMismatch(false)
                .s3Key("sensor/hr/1.json")
                .byteSize(256)
                .payloadSha256("b".repeat(64))
                .build();
    }
}

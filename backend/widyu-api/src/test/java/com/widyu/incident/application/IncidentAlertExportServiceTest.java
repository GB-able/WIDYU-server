package com.widyu.incident.application;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;

import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.incident.GuardianResponseType;
import com.widyu.incident.IncidentKind;
import com.widyu.incident.IncidentOutcome;
import com.widyu.incident.IncidentResponseValue;
import com.widyu.incident.IncidentState;
import com.widyu.incident.ResponseVia;
import com.widyu.incident.repository.IncidentAlertRecordRepository;
import com.widyu.incident.repository.IncidentAlertRow;
import com.widyu.incident.repository.IncidentGuardianResponseRow;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("IncidentAlertExportService 알림 기록 CSV 테스트")
class IncidentAlertExportServiceTest {

    // 2026-11-01T00:00:00+09:00
    private static final long FROM_MS = 1_793_458_800_000L;
    private static final long OPENED_AT_MS = FROM_MS + 1_000L;
    private static final long RESPOND_BY_MS = OPENED_AT_MS + 90_000L;
    private static final LocalDateTime FROM = LocalDateTime.of(2026, 11, 1, 0, 0);
    /** 2026-11-23까지 있던 31칸. 열 위치로 읽는 스크립트가 있어 문자열 그대로 고정한다(LLD-0131 3.4.1). */
    private static final String HEADER_31 = "alert_at_kst,alert_at_ms,incident_id,member_id,kind,run_id,"
            + "detection_count,decision_id,severity,hr_bpm,hr_measured_at_ms,hr_accuracy,ai_reason,on_body,wear_state,"
            + "baseline_bpm,held_seconds,activity_state,respond_by_ms,senior_response,response,responded_at_ms,"
            + "response_via,state,guardian_alert_queued_at_ms,guardian_push_delivered,guardian_push_delivered_at_ms,"
            + "outcome,prompt_displayed_at_ms,decision_at_ms,guardian_device_received_at_ms";
    private static final String HEADER_ADDED = "device_responded_at_ms,prompt_displayed_via,resolved_by,"
            + "resolved_at_ms,emergency_called_at_ms,second_alert_due_at_ms,second_alert_sent_at_ms,"
            + "second_alert_cancelled_at_ms,first_guardian_response_type,first_guardian_response_at_ms,"
            + "first_guardian_response_by";

    @Mock private IncidentAlertRecordRepository incidentAlertRecordRepository;
    @InjectMocks private IncidentAlertExportService incidentAlertExportService;

    @Test
    @DisplayName("기간을 주면 한국 시간을 epoch ms로 바꿔 조회하고 알림마다 한 줄씩 내보낸다")
    void 기간을_주면_알림마다_한_줄씩_내보낸다() {
        // given
        IncidentAlertRow withEvidence = row(IncidentResponseValue.OK, OPENED_AT_MS + 30_000L, 185, "서맥", true, 1_500L);
        IncidentAlertRow product = row(null, null, null, null, null, null);
        given(incidentAlertRecordRepository.findAlertRecords(eq(FROM_MS), eq(FROM_MS + 86_400_000L), anyList()))
                .willReturn(List.of(withEvidence, product));
        given(incidentAlertRecordRepository.findGuardianResponses(eq(FROM_MS), eq(FROM_MS + 86_400_000L), anyList()))
                .willReturn(List.of());

        // when
        String csv = new String(incidentAlertExportService.export(FROM, FROM.plusDays(1)), UTF_8);

        // then
        String[] lines = csv.split("\n");
        assertThat(lines).hasSize(3);
        assertThat(lines[0]).isEqualTo(IncidentAlertExportService.HEADER.strip());
        assertThat(lines[1]).isEqualTo("2026-11-01 00:00:01.000," + OPENED_AT_MS + ",inc-1,28,HR_ANOMALY,run-01,1,dec-1,"
                + "EMERGENCY,185," + OPENED_AT_MS + ",HIGH,서맥,true,WORN_VALID,,,," + RESPOND_BY_MS + ",OK,OK,"
                + (OPENED_AT_MS + 30_000L) + ",WATCH,OK_CLOSED," + OPENED_AT_MS + ",true," + (OPENED_AT_MS + 1_500L)
                + ",FALSE_ALARM," + (OPENED_AT_MS + 5_000L) + "," + (OPENED_AT_MS - 200L) + ","
                + (OPENED_AT_MS + 2_000L) + "," + (OPENED_AT_MS + 29_000L) + ",PHONE,501," + (OPENED_AT_MS + 600_000L)
                + "," + (OPENED_AT_MS + 120_000L) + "," + (OPENED_AT_MS + 180_000L) + ",,"
                + (OPENED_AT_MS + 60_000L) + ",,,");
        assertThat(lines[2]).isEqualTo("2026-11-01 00:00:01.000," + OPENED_AT_MS + ",inc-1,28,HR_ANOMALY,run-01,1,dec-1,"
                + "EMERGENCY,,,,,,,,,," + RESPOND_BY_MS + ",NO_RESPONSE,,,WATCH,OK_CLOSED," + OPENED_AT_MS + ",,,"
                + "FALSE_ALARM,,,,,,,,,,,,,,");
    }

    @Test
    @DisplayName("알림 기록 머리글을 만들면 기존 31칸이 이름과 순서 그대로 앞에 있고 새 11칸이 끝에 붙는다")
    void 알림_기록_머리글은_기존_31칸_뒤에_새_11칸이_붙는다() {
        // given
        String expected = HEADER_31 + "," + HEADER_ADDED + "\n";

        // when
        String header = IncidentAlertExportService.HEADER;

        // then
        assertThat(header).isEqualTo(expected);
        assertThat(header.strip().split(",")).hasSize(42);
    }

    @Test
    @DisplayName("보호자가 여럿 대응한 알림을 내보내면 처음 온 대응을 첫 대응 칸에 싣고 대응이 없는 알림은 빈칸으로 한 줄이다")
    void 보호자_첫_대응은_처음_온_대응이고_대응이_없는_알림은_빈칸이다() {
        // given
        IncidentAlertRow answered = rowFor("inc-1");
        IncidentAlertRow silent = rowFor("inc-2");
        given(incidentAlertRecordRepository.findAlertRecords(eq(FROM_MS), eq(FROM_MS + 86_400_000L), anyList()))
                .willReturn(List.of(answered, silent));
        given(incidentAlertRecordRepository.findGuardianResponses(eq(FROM_MS), eq(FROM_MS + 86_400_000L), anyList()))
                .willReturn(List.of(
                        response("inc-1", 77L, GuardianResponseType.CALL_INITIATED, OPENED_AT_MS + 40_000L),
                        response("inc-1", 78L, GuardianResponseType.ACKNOWLEDGED, OPENED_AT_MS + 41_000L),
                        response("inc-1", 77L, GuardianResponseType.MESSAGE_SENT, OPENED_AT_MS + 50_000L)));

        // when
        String[] lines = new String(incidentAlertExportService.export(FROM, FROM.plusDays(1)), UTF_8).split("\n");

        // then
        assertThat(lines).hasSize(3);
        assertThat(lines[1]).startsWith("2026-11-01 00:00:01.000," + OPENED_AT_MS + ",inc-1,")
                .endsWith(",CALL_INITIATED," + (OPENED_AT_MS + 40_000L) + ",77");
        assertThat(lines[2]).startsWith("2026-11-01 00:00:01.000," + OPENED_AT_MS + ",inc-2,")
                .endsWith(",,,");
    }

    @Test
    @DisplayName("보호자 대응을 기간으로 내보내면 대응마다 한 줄씩 받은 순서대로 싣는다")
    void 보호자_대응을_기간으로_내보내면_대응마다_한_줄이다() {
        // given
        given(incidentAlertRecordRepository.findGuardianResponses(eq(FROM_MS), eq(FROM_MS + 86_400_000L), anyList()))
                .willReturn(List.of(
                        response("inc-1", 77L, GuardianResponseType.CALL_INITIATED, OPENED_AT_MS + 40_000L),
                        response("inc-1", 78L, GuardianResponseType.ACKNOWLEDGED, OPENED_AT_MS + 41_000L)));

        // when
        String csv = new String(incidentAlertExportService.exportGuardianResponses(FROM, FROM.plusDays(1)), UTF_8);

        // then
        assertThat(csv.split("\n")).containsExactly(
                "responded_at_kst,responded_at_ms,incident_id,member_id,guardian_member_id,response_type",
                "2026-11-01 00:00:41.000," + (OPENED_AT_MS + 40_000L) + ",inc-1,28,77,CALL_INITIATED",
                "2026-11-01 00:00:42.000," + (OPENED_AT_MS + 41_000L) + ",inc-1,28,78,ACKNOWLEDGED");
    }

    @Test
    @DisplayName("보호자 대응 기간이 31일을 넘으면 내보내기 시간대 예외가 발생한다")
    void 보호자_대응_기간이_31일을_넘으면_예외가_발생한다() {
        assertThatThrownBy(() -> incidentAlertExportService.exportGuardianResponses(
                FROM, FROM.plusDays(31).plusSeconds(1)))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.SENSOR_EXPORT_RANGE_INVALID);
    }

    @Test
    @DisplayName("회차 보호자 대응이 없으면 머리글만 돌려준다")
    void 회차_보호자_대응이_없으면_머리글만이다() {
        // given
        given(incidentAlertRecordRepository.findRunGuardianResponses(eq("run-empty"), anyList())).willReturn(List.of());

        // when
        String csv = incidentAlertExportService.runGuardianResponsesCsv("run-empty");

        // then
        assertThat(csv).isEqualTo(IncidentAlertExportService.GUARDIAN_RESPONSE_HEADER);
    }

    @Test
    @DisplayName("회차 알림 기록을 요청하면 그 회차의 알림을 같은 칸으로 내보내고 0건이면 머리글만 돌려준다")
    void 회차_알림_기록은_같은_칸이고_0건이면_머리글만이다() {
        // given
        given(incidentAlertRecordRepository.findRunAlertRecords(eq("run-01"), anyList()))
                .willReturn(List.of(row(null, null, 185, "서맥", true, null)));
        given(incidentAlertRecordRepository.findRunAlertRecords(eq("run-empty"), anyList())).willReturn(List.of());
        given(incidentAlertRecordRepository.findRunGuardianResponses(eq("run-01"), anyList())).willReturn(List.of(
                response("inc-1", 77L, GuardianResponseType.ACKNOWLEDGED, OPENED_AT_MS + 30_000L)));

        // when
        String csv = incidentAlertExportService.runCsv("run-01");
        String empty = incidentAlertExportService.runCsv("run-empty");

        // then
        String[] lines = csv.split("\n");
        assertThat(lines).hasSize(2);
        assertThat(lines[0]).isEqualTo(IncidentAlertExportService.HEADER.strip());
        assertThat(lines[1]).contains("," + (OPENED_AT_MS + 5_000L) + "," + (OPENED_AT_MS - 200L) + ","
                + (OPENED_AT_MS + 2_000L) + ",")
                .endsWith(",ACKNOWLEDGED," + (OPENED_AT_MS + 30_000L) + ",77");
        assertThat(empty).isEqualTo(IncidentAlertExportService.HEADER);
    }

    @Test
    @DisplayName("기간이 31일을 넘으면 내보내기 시간대 예외가 발생한다")
    void 기간이_31일을_넘으면_예외가_발생한다() {
        assertThatThrownBy(() -> incidentAlertExportService.export(FROM, FROM.plusDays(31).plusSeconds(1)))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.SENSOR_EXPORT_RANGE_INVALID);
    }

    @Test
    @DisplayName("시작이 끝과 같으면 내보내기 시간대 예외가 발생한다")
    void 시작이_끝과_같으면_예외가_발생한다() {
        assertThatThrownBy(() -> incidentAlertExportService.export(FROM, FROM))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.SENSOR_EXPORT_RANGE_INVALID);
    }

    @Test
    @DisplayName("마감 전 괜찮아요는 OK, 도움 요청은 HELP로 계산한다")
    void 마감_전_괜찮아요는_OK_도움_요청은_HELP다() {
        // given
        IncidentAlertRow ok = row(IncidentResponseValue.OK, RESPOND_BY_MS - 1L, null, null, null, null);
        IncidentAlertRow help = row(IncidentResponseValue.HELP, RESPOND_BY_MS + 5_000L, null, null, null, null);

        // when
        String okResult = IncidentAlertExportService.seniorResponse(ok, RESPOND_BY_MS + 10_000L);
        String helpResult = IncidentAlertExportService.seniorResponse(help, RESPOND_BY_MS + 10_000L);

        // then
        assertThat(okResult).isEqualTo("OK");
        assertThat(helpResult).isEqualTo("HELP");
    }

    @Test
    @DisplayName("마감과 같은 시각의 괜찮아요와 마감 뒤 응답 없음은 NO_RESPONSE로 계산한다")
    void 마감과_같은_괜찮아요와_마감_뒤_응답_없음은_NO_RESPONSE다() {
        // given
        IncidentAlertRow lateOk = row(IncidentResponseValue.OK, RESPOND_BY_MS, null, null, null, null);
        IncidentAlertRow silent = row(null, null, null, null, null, null);

        // when
        String lateOkResult = IncidentAlertExportService.seniorResponse(lateOk, RESPOND_BY_MS + 10_000L);
        String silentResult = IncidentAlertExportService.seniorResponse(silent, RESPOND_BY_MS);

        // then
        assertThat(lateOkResult).isEqualTo("NO_RESPONSE");
        assertThat(silentResult).isEqualTo("NO_RESPONSE");
    }

    @Test
    @DisplayName("마감 전이고 응답이 없으면 PENDING으로 계산한다")
    void 마감_전이고_응답이_없으면_PENDING이다() {
        // given
        IncidentAlertRow waiting = row(null, null, null, null, null, null);

        // when
        String result = IncidentAlertExportService.seniorResponse(waiting, RESPOND_BY_MS - 1L);

        // then
        assertThat(result).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("수식처럼 시작하거나 쉼표가 든 사유를 내보내면 작은따옴표를 붙이고 따옴표로 감싼다")
    void 수식처럼_시작하거나_쉼표가_든_사유는_감싼다() {
        // given
        IncidentAlertRow formula = row(null, null, 185, "=HYPERLINK(\"x\"),1", null, null);

        // when
        String line = IncidentAlertExportService.row(formula, null, RESPOND_BY_MS);

        // then
        assertThat(line).contains(",\"'=HYPERLINK(\"\"x\"\"),1\",");
    }

    private IncidentAlertRow row(IncidentResponseValue response, Long respondedAtMs, Integer hrBpm, String reason,
                                 Boolean onBody, Long deliveredOffsetMs) {
        boolean hasDecision = hrBpm != null;
        Boolean delivered = null;
        Long deliveredAtMs = null;
        if (deliveredOffsetMs != null) {
            delivered = true;
            deliveredAtMs = OPENED_AT_MS + deliveredOffsetMs;
        }
        Long measuredAtMs = null;
        String accuracy = null;
        String wearState = null;
        Long promptDisplayedAtMs = null;
        Long decisionAtMs = null;
        Long deviceReceivedAtMs = null;
        Long deviceRespondedAtMs = null;
        ResponseVia promptVia = null;
        Long resolvedBy = null;
        Long resolvedAtMs = null;
        Long emergencyCalledAtMs = null;
        Long secondDueAtMs = null;
        Long secondCancelledAtMs = null;
        if (hasDecision) {
            measuredAtMs = OPENED_AT_MS;
            accuracy = "HIGH";
            promptDisplayedAtMs = OPENED_AT_MS + 5_000L;
            decisionAtMs = OPENED_AT_MS - 200L;
            deviceReceivedAtMs = OPENED_AT_MS + 2_000L;
            deviceRespondedAtMs = OPENED_AT_MS + 29_000L;
            promptVia = ResponseVia.PHONE;
            resolvedBy = 501L;
            resolvedAtMs = OPENED_AT_MS + 600_000L;
            emergencyCalledAtMs = OPENED_AT_MS + 120_000L;
            secondDueAtMs = OPENED_AT_MS + 180_000L;
            secondCancelledAtMs = OPENED_AT_MS + 60_000L;
        }
        if (onBody != null) {
            wearState = "WORN_VALID";
        }
        ResponseVia via = ResponseVia.WATCH;
        return new IncidentAlertRow(OPENED_AT_MS, "inc-1", 28L, IncidentKind.HR_ANOMALY, "run-01", 1, "dec-1",
                "EMERGENCY", hrBpm, measuredAtMs, accuracy, reason, onBody, wearState, RESPOND_BY_MS, response,
                respondedAtMs, via, IncidentState.OK_CLOSED, OPENED_AT_MS, delivered, deliveredAtMs,
                IncidentOutcome.FALSE_ALARM, promptDisplayedAtMs, decisionAtMs, deviceReceivedAtMs,
                deviceRespondedAtMs, promptVia, resolvedBy, resolvedAtMs, emergencyCalledAtMs, secondDueAtMs, null,
                secondCancelledAtMs);
    }

    private IncidentAlertRow rowFor(String incidentRef) {
        return new IncidentAlertRow(OPENED_AT_MS, incidentRef, 28L, IncidentKind.HR_ANOMALY, null, 1, null,
                "EMERGENCY", null, null, null, null, null, null, RESPOND_BY_MS, null, null, null,
                IncidentState.ESCALATED, OPENED_AT_MS, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null);
    }

    private IncidentGuardianResponseRow response(String incidentRef, Long guardianId, GuardianResponseType type,
                                                 long respondedAtMs) {
        return new IncidentGuardianResponseRow(incidentRef, 28L, guardianId, type, respondedAtMs);
    }
}

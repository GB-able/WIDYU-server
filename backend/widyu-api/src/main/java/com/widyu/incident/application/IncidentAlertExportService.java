package com.widyu.incident.application;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.incident.GuardianResponseType;
import com.widyu.incident.IncidentKind;
import com.widyu.incident.IncidentResponseValue;
import com.widyu.incident.repository.IncidentAlertRecordRepository;
import com.widyu.incident.repository.IncidentAlertRow;
import com.widyu.incident.repository.IncidentGuardianResponseRow;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 알림(사건) 한 건마다 판정 근거와 어르신 응답을 한 줄로 모은 CSV를 만든다(LLD-0131).
 *
 * <p>심박 값·판정 사유가 들어가므로 로그에는 행 수만 남긴다(#639). 이름·전화번호는 싣지 않고 회원 ID만 싣는다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class IncidentAlertExportService {

    static final ZoneId KST = ZoneId.of("Asia/Seoul");
    /** 앞 31칸은 열 위치로 읽는 스크립트가 있어 순서와 이름을 바꾸지 않는다. 새 칸은 끝에 붙인다(LLD-0131 3.4.1). */
    public static final String HEADER = line("alert_at_kst", "alert_at_ms", "incident_id", "member_id", "kind",
            "run_id", "detection_count", "decision_id", "severity", "hr_bpm", "hr_measured_at_ms", "hr_accuracy",
            "ai_reason", "on_body", "wear_state", "baseline_bpm", "held_seconds", "activity_state", "respond_by_ms",
            "senior_response", "response", "responded_at_ms", "response_via", "state", "guardian_alert_queued_at_ms",
            "guardian_push_delivered", "guardian_push_delivered_at_ms", "outcome",
            "prompt_displayed_at_ms", "decision_at_ms", "guardian_device_received_at_ms",
            "device_responded_at_ms", "prompt_displayed_via", "resolved_by", "resolved_at_ms",
            "emergency_called_at_ms", "second_alert_due_at_ms", "second_alert_sent_at_ms",
            "second_alert_cancelled_at_ms", "first_guardian_response_type", "first_guardian_response_at_ms",
            "first_guardian_response_by");
    /** 보호자 대응 한 행에 한 줄(LLD-0131 3.4.4). 회차 zip {@code diagnostics/guardian_responses.csv}도 같다. */
    public static final String GUARDIAN_RESPONSE_HEADER = line("responded_at_kst", "responded_at_ms", "incident_id",
            "member_id", "guardian_member_id", "response_type");

    private static final long MAX_RANGE_MS = Duration.ofDays(31).toMillis();
    /** 서버 판정이 울린 알림만. 어르신이 직접 누른 도움 요청과 옛 안심구역 값은 뺀다(LLD-0131 3.1). */
    private static final List<IncidentKind> ALERT_KINDS = List.of(IncidentKind.HR_ANOMALY, IncidentKind.FALL_SUSPECTED);
    private static final List<IncidentKind> ALL_KINDS = List.of(IncidentKind.values());
    private static final DateTimeFormatter KST_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(KST);
    /** ADR-0042 이후에 채울 본인 기준값·이어진 시간·활동 상태. 칸 순서를 지키려고 비워 둔다(LLD-0131 5.3). */
    private static final String NOT_RECORDED_YET = null;

    private final IncidentAlertRecordRepository incidentAlertRecordRepository;

    /**
     * 알림 조회와 보호자 대응 조회가 같은 스냅샷을 읽어야 한다(LLD-0131 5.5). 두 조회 사이에 첫 대응과 2차 알림 취소가
     * 함께 커밋되면 따로 읽은 줄은 첫 대응만 채워지고 취소 시각은 빈다. MySQL 기본값이지만 이 메서드가 기대는
     * 격리 수준이라 적어 둔다. 회차 경로는 {@code RunExportAssembler.build}의 읽기 트랜잭션 하나가 묶는다.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public byte[] export(LocalDateTime from, LocalDateTime to) {
        long fromMs = epochMs(from);
        long toMs = epochMs(to);
        validateRange(fromMs, toMs);
        List<IncidentAlertRow> rows = incidentAlertRecordRepository.findAlertRecords(fromMs, toMs, ALERT_KINDS);
        List<IncidentGuardianResponseRow> responses =
                incidentAlertRecordRepository.findGuardianResponses(fromMs, toMs, ALERT_KINDS);
        log.info("알림 기록 내보내기: rows={}, guardianResponses={}", rows.size(), responses.size());
        return csv(rows, firstByIncident(responses)).getBytes(UTF_8);
    }

    /** 기간 안에 열린 알림의 보호자 대응 전부(LLD-0131 3.4.4). 대상 알림은 {@link #export}와 같다. */
    public byte[] exportGuardianResponses(LocalDateTime from, LocalDateTime to) {
        long fromMs = epochMs(from);
        long toMs = epochMs(to);
        validateRange(fromMs, toMs);
        List<IncidentGuardianResponseRow> responses =
                incidentAlertRecordRepository.findGuardianResponses(fromMs, toMs, ALERT_KINDS);
        log.info("보호자 대응 내보내기: rows={}", responses.size());
        return guardianResponseCsv(responses).getBytes(UTF_8);
    }

    /** 회차 하나의 알림 기록. 회차 내보내기 {@code diagnostics/alert_records.csv}에 쓴다(LLD-0188). 0건이면 머리글만이다. */
    public String runCsv(String runId) {
        return csv(incidentAlertRecordRepository.findRunAlertRecords(runId, ALERT_KINDS),
                firstByIncident(incidentAlertRecordRepository.findRunGuardianResponses(runId, ALERT_KINDS)));
    }

    /** 회차 하나의 보호자 대응. 회차 내보내기 {@code diagnostics/guardian_responses.csv}에 쓴다(LLD-0188 3.3). */
    public String runGuardianResponsesCsv(String runId) {
        return guardianResponseCsv(incidentAlertRecordRepository.findRunGuardianResponses(runId, ALERT_KINDS));
    }

    /**
     * 회차 사건별 보호자 첫 대응. {@code incidents.jsonl}은 회차의 모든 사건을 싣으므로 종류를 가리지 않는다(LLD-0188 5.1).
     *
     * @return {@code incidentRef} → 첫 대응. 대응이 없는 사건은 키가 없다.
     */
    public Map<String, IncidentGuardianResponseRow> runFirstGuardianResponses(String runId) {
        return firstByIncident(incidentAlertRecordRepository.findRunGuardianResponses(runId, ALL_KINDS));
    }

    /**
     * 첫 대응은 응답 시각이 가장 이른 행, 같으면 {@code id}가 작은 행이다(LLD-0131 3.4.4). 조회가 알림 순, 그 안에서
     * 응답 시각과 {@code id} 순으로 주므로 알림마다 처음 나온 행을 고른다. 첫 대응 규칙은 이 한 곳이다.
     */
    static Map<String, IncidentGuardianResponseRow> firstByIncident(List<IncidentGuardianResponseRow> responses) {
        Map<String, IncidentGuardianResponseRow> first = new LinkedHashMap<>();
        for (IncidentGuardianResponseRow response : responses) {
            first.putIfAbsent(response.incidentRef(), response);
        }
        return first;
    }

    private static long epochMs(LocalDateTime kst) {
        return kst.atZone(KST).toInstant().toEpochMilli();
    }

    private static void validateRange(long fromMs, long toMs) {
        if (fromMs >= toMs || toMs - fromMs > MAX_RANGE_MS) {
            throw new BusinessException(ErrorCode.SENSOR_EXPORT_RANGE_INVALID);
        }
    }

    private static String csv(List<IncidentAlertRow> rows, Map<String, IncidentGuardianResponseRow> firstResponses) {
        long nowMs = System.currentTimeMillis();
        StringBuilder csv = new StringBuilder(HEADER);
        for (IncidentAlertRow row : rows) {
            csv.append(row(row, firstResponses.get(row.incidentRef()), nowMs));
        }
        return csv.toString();
    }

    private static String guardianResponseCsv(List<IncidentGuardianResponseRow> responses) {
        StringBuilder csv = new StringBuilder(GUARDIAN_RESPONSE_HEADER);
        for (IncidentGuardianResponseRow response : responses) {
            csv.append(line(KST_FORMAT.format(Instant.ofEpochMilli(response.respondedAtMs())),
                    response.respondedAtMs(), response.incidentRef(), response.memberId(),
                    response.guardianMemberId(), response.responseType()));
        }
        return csv.toString();
    }

    static String row(IncidentAlertRow row, IncidentGuardianResponseRow firstResponse, long nowMs) {
        GuardianResponseType firstType = null;
        Long firstAtMs = null;
        Long firstBy = null;
        if (firstResponse != null) {
            firstType = firstResponse.responseType();
            firstAtMs = firstResponse.respondedAtMs();
            firstBy = firstResponse.guardianMemberId();
        }
        return line(KST_FORMAT.format(Instant.ofEpochMilli(row.openedAtMs())), row.openedAtMs(), row.incidentRef(),
                row.memberId(), row.kind(), row.runId(), row.detectionCount(), row.decisionId(), row.level(),
                row.hrBpm(), row.hrMeasuredAtMs(), row.hrAccuracy(), row.reason(), row.onBody(), row.wearState(),
                NOT_RECORDED_YET, NOT_RECORDED_YET, NOT_RECORDED_YET, row.respondByMs(), seniorResponse(row, nowMs),
                row.response(), row.respondedAtMs(), row.responseVia(), row.state(), row.initialAlertSentAtMs(),
                row.alertDelivered(), row.alertAtMs(), row.outcome(),
                row.promptDisplayedAtMs(), row.decisionAtMs(), row.alertDeviceReceivedAtMs(),
                row.deviceRespondedAtMs(), row.promptDisplayedVia(), row.resolvedBy(), row.resolvedAtMs(),
                row.emergencyCalledAtMs(), row.secondAlertDueAtMs(), row.secondAlertSentAtMs(),
                row.secondAlertCancelledAtMs(), firstType, firstAtMs, firstBy);
    }

    /**
     * 서버가 상태를 정하는 기준(LLD-0070 5.2)과 같다. 마감과 같거나 늦은 OK는 서버가 이미 무응답으로 보고 보호자
     * 단계로 올린 알림이라 {@code NO_RESPONSE}다. 실제 보낸 값은 {@code response} 칸에 남는다.
     */
    static String seniorResponse(IncidentAlertRow row, long nowMs) {
        if (row.response() == IncidentResponseValue.HELP) {
            return "HELP";
        }
        if (row.response() == IncidentResponseValue.OK && row.respondedAtMs() < row.respondByMs()) {
            return "OK";
        }
        if (row.response() == null && nowMs < row.respondByMs()) {
            return "PENDING";
        }
        return "NO_RESPONSE";
    }

    static String line(Object... values) {
        StringBuilder line = new StringBuilder();
        for (int index = 0; index < values.length; index++) {
            if (index > 0) {
                line.append(',');
            }
            line.append(escape(values[index]));
        }
        return line.append('\n').toString();
    }

    // ponytail: SensorWindowCsv.escape와 같은 규칙의 사본. 그 파일은 열린 PR #988·#992가 고치는 중이라 손대지 않았다.
    // 두 PR이 합쳐지면 공용 CSV 유틸 하나로 모은다.
    /** 스프레드시트가 수식으로 읽는 문자로 시작하는 문자열은 앞에 작은따옴표를 붙인다. AI 사유 원문이 들어가기 때문이다. */
    private static String escape(Object value) {
        if (value == null) {
            return "";
        }
        String text = value.toString();
        if (value instanceof CharSequence && startsLikeFormula(text)) {
            text = "'" + text;
        }
        if (text.indexOf(',') < 0 && text.indexOf('"') < 0 && text.indexOf('\n') < 0 && text.indexOf('\r') < 0) {
            return text;
        }
        return '"' + text.replace("\"", "\"\"") + '"';
    }

    private static boolean startsLikeFormula(String text) {
        if (text.isEmpty()) {
            return false;
        }
        char first = text.charAt(0);
        return first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r';
    }
}

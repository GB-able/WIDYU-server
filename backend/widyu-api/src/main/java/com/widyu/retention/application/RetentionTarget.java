package com.widyu.retention.application;

import com.widyu.fcm.NotificationType;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Period;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 처리방침 보관 기간을 집행할 테이블과 대상 조건(LLD-0136 4.1).
 *
 * <p>건수를 셀 때와 지울 PK를 고를 때 이 조건을 함께 쓴다. 둘이 갈라지면 운영자가
 * 확인한 건수와 실제 삭제가 달라진다. 테이블과 칸 이름은 이 상수에서만 SQL에 들어간다.
 *
 * <p>기준 시각은 서버가 행을 만든 시각이고 PK와 함께 늘어난다(ADR-0043 결정 3).
 * 정해지지 않은 항목은 세지 않는 쪽으로 둔다(LLD-0136 9절).
 */
public enum RetentionTarget {

    /**
     * 끝나지 않은 발송(PENDING, CLAIMED)은 세지 않는다. 실증 참가자 어르신의 긴급 알림(폰 도착을 재는 종류)은
     * 받는 사람이 보호자여도 남긴다(LLD-0224).
     */
    FCM_OUTBOX("fcm_outbox", "id", "created_at", Period.ofDays(30),
            "state IN ('SENT', 'CANCELLED', 'EXHAUSTED', 'EXPIRED')", Refs.PARTICIPANT_ALERT),
    /**
     * 종류별 기간은 생성 때 채운 expires_at이 정한다. 90일은 가장 짧은 기간으로 PK 범위만 좁힌다.
     * expires_at이 빈 옛 행은 세지 않는다(LLD-0136 9절 3번). 발송 대기 행이 아직 가리키는 항목은 미룬다.
     * 같은 eventId로 다시 접수하면 옛 항목에 새 발송이 붙는다. 끝난 발송 행은 앞 순서 FCM_OUTBOX가 먼저 지운다.
     */
    FCM_NOTIFICATION("fcm_notification", "id", "created_at", Period.ofDays(90),
            "expires_at < :now AND id NOT IN (SELECT notification_id FROM fcm_outbox"
                    + " WHERE notification_id IS NOT NULL)", null),
    HEART_RATE_EVENT("heart_rate_event", "heart_rate_event_id", "created_at", Period.ofDays(30),
            null, Refs.MEMBER_IS_PARTICIPANT),
    /** 아직 S3에 올리지 않은 원문은 딸린 문장으로 함께 지운다(LLD-0228 5.4). */
    SENSOR_BATCH("sensor_batch", "sensor_batch_id", "created_at", Period.ofDays(30),
            null, Refs.MEMBER_IS_PARTICIPANT,
            "DELETE FROM sensor_batch_raw WHERE sensor_batch_id IN (:ids)"),
    /**
     * 여러 묶음의 원문을 담은 S3 객체(LLD-0228 5.4). 앞 순서 SENSOR_BATCH가 묶음 행을 지운 뒤, 가리키는 행이 남지 않은
     * 객체만 지운다. NOT EXISTS로 쓰면 MySQL이 인덱스 전체를 훑는 계획을 골라 객체마다 한 번 찾는 식으로 쓴다.
     */
    SENSOR_OBJECT("sensor_object", "sensor_object_id", "created_at", Period.ofDays(30),
            "(SELECT MIN(b.sensor_batch_id) FROM sensor_batch b"
                    + " WHERE b.sensor_object_id = sensor_object.sensor_object_id) IS NULL",
            Refs.MEMBER_IS_PARTICIPANT),
    SENSOR_DROPPED_RANGE("sensor_dropped_range", "sensor_dropped_range_id", "created_at", Period.ofDays(30),
            null, Refs.MEMBER_IS_PARTICIPANT),
    /** 위급 알림에 붙은 좌표의 식별 방법이 정해질 때까지 reason='incident' 행은 세지 않는다(LLD-0136 9절 1번). */
    LOCATION_FIX("location_fix", "location_fix_id", "created_at", Period.ofDays(30),
            "reason <> 'incident'", Refs.MEMBER_IS_PARTICIPANT),
    DEVICE_HEARTBEAT("device_heartbeat", "device_heartbeat_id", "created_at", Period.ofDays(90),
            null, Refs.MEMBER_IS_PARTICIPANT),
    HEART_RATE_EMERGENCY("heart_rate_emergency", "heart_rate_emergency_id", "created_at", Period.ofDays(180),
            null, Refs.MEMBER_IS_PARTICIPANT),
    DECISION_RECORD("decision_record", "decision_record_id", "created_at", Period.ofDays(180),
            null, Refs.MEMBER_IS_PARTICIPANT),
    /** 딸린 표 6개를 가리키는 쪽부터 사건과 함께 지운다(LLD-0136 5.4). 탈퇴 삭제(LLD-0187)와 같은 순서다. */
    INCIDENT("incident", "incident_id", "created_at", Period.ofDays(180),
            null, Refs.MEMBER_IS_PARTICIPANT,
            "DELETE FROM followup_answer WHERE card_id IN (SELECT id FROM followup_card WHERE incident_ref IN "
                    + Refs.INCIDENT_REFS + ")",
            "DELETE FROM followup_card WHERE incident_ref IN " + Refs.INCIDENT_REFS,
            "DELETE FROM label_annotation WHERE label_id IN (SELECT id FROM incident_label WHERE incident_ref IN "
                    + Refs.INCIDENT_REFS + ")",
            "DELETE FROM incident_label WHERE incident_ref IN " + Refs.INCIDENT_REFS,
            "DELETE FROM incident_response_attempt WHERE incident_id IN (:ids)",
            "DELETE FROM incident_guardian_response WHERE incident_id IN (:ids)"),
    LOCATION_ACCESS_LOG("location_access_log", "location_access_log_id", "accessed_at", Period.ofYears(1),
            null, null);

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    private final String table;
    private final String pkColumn;
    private final String timeColumn;
    private final Period retention;
    private final String extraCondition;
    /** 실증 참가자의 행이면 참인 조건. NULL을 내지 않아야 한다. null이면 참가자도 대상이다(연구 자료가 아닌 표). */
    private final String participantCondition;
    /** 이 행을 가리키는 행을 지우는 문장. 지울 PK 묶음이 {@code :ids}이고 적힌 순서대로 이 행보다 먼저 돈다. */
    private final List<String> dependentDeletes;

    RetentionTarget(String table, String pkColumn, String timeColumn, Period retention,
                    String extraCondition, String participantCondition, String... dependentDeletes) {
        this.table = table;
        this.pkColumn = pkColumn;
        this.timeColumn = timeColumn;
        this.retention = retention;
        this.extraCondition = extraCondition;
        this.participantCondition = participantCondition;
        this.dependentDeletes = List.of(dependentDeletes);
    }

    /** 상수 인자에서 쓰는 하위 질의. 상수 인자는 그 뒤에 선언된 enum의 static 필드를 이름으로 읽지 못한다. */
    private static final class Refs {
        private static final String INCIDENT_REFS = "(SELECT incident_ref FROM incident WHERE incident_id IN (:ids))";
        /**
         * 연구 자료 수동 삭제를 마치지 않았고, 끝나지 않았거나 끝난 지 1년이 지나지 않은 실증 참여의 회원
         * (ADR-0043 결정 4, LLD-0226 4.3). 참여가 여럿이면 하나만 맞아도 그 회원의 자료가 남는다.
         */
        private static final String PARTICIPANTS =
                "(SELECT member_id FROM study_participation WHERE deletion_processed_at IS NULL"
                        + " AND (ended_on IS NULL OR ended_on >= :keepEndedFrom))";
        private static final String MEMBER_IS_PARTICIPANT = "member_id IN " + PARTICIPANTS;
        /**
         * 실증 참가자 어르신의 긴급 알림 발송 행(LLD-0224 4.2). 본인확인은 받는 사람이, 보호자 위급 알림은 관련 회원이
         * 어르신이다. 종류와 관련 회원 칸은 비어 있을 수 있어 IS NOT NULL로 감싼다. NULL이면 NOT이 행을 대상과 제외
         * 어느 쪽에서도 빼 버린다(4.3).
         */
        private static final String PARTICIPANT_ALERT = "notification_type IS NOT NULL AND notification_type IN "
                + deviceReceiptTypes()
                + " AND (recipient_member_id IN " + PARTICIPANTS
                + " OR (related_member_id IS NOT NULL AND related_member_id IN " + PARTICIPANTS + "))";

        /** 폰 도착을 재는 종류 이름. enum 상수라 요청 값이 SQL에 들어가지 않는다. */
        private static String deviceReceiptTypes() {
            return Arrays.stream(NotificationType.values())
                    .filter(NotificationType::tracksDeviceReceipt)
                    .map(type -> "'" + type.name() + "'")
                    .collect(Collectors.joining(", ", "(", ")"));
        }
    }

    public String table() {
        return table;
    }

    public String pkColumn() {
        return pkColumn;
    }

    public String timeColumn() {
        return timeColumn;
    }

    public LocalDateTime cutoff(LocalDateTime now) {
        return now.minus(retention);
    }

    /**
     * 이 날(한국 날짜) 이후에 끝난 참여는 아직 참가자로 본다. 종료일 + 1년이 되는 날까지 남고 그다음 날부터
     * 대상이다(LLD-0226 4.3). {@code now}는 JVM 기본 시간대 시각이라 한국 날짜로 바꾼 뒤 1년을 뺀다.
     */
    public static LocalDate keepEndedFrom(LocalDateTime now) {
        return keepEndedFrom(now, ZoneId.systemDefault());
    }

    static LocalDate keepEndedFrom(LocalDateTime now, ZoneId serverZone) {
        return now.atZone(serverZone).withZoneSameInstant(KST).toLocalDate().minusYears(1);
    }

    public boolean exemptsParticipants() {
        return participantCondition != null;
    }

    /**
     * 행이 가리키는 S3 원문 키 칸. 없으면 null. 두 표는 행이 객체의 유일한 목록이라 원문을 먼저 지우고 성공한 키의
     * 행만 지운다(LLD-0136 5.5). {@code sensor_batch}의 빈 키는 전용 객체가 없다는 뜻이다.
     */
    public String objectKeyColumn() {
        if (this == SENSOR_BATCH) {
            return "s3_key";
        }
        if (this == SENSOR_OBJECT) {
            return "object_key";
        }
        return null;
    }

    public List<String> dependentDeletes() {
        return dependentDeletes;
    }

    /** 지울 대상. 파라미터 :bound(경계 PK, 미포함), :cutoff, :now, :keepEndedFrom(참가자 표만). */
    public String targetCondition() {
        return expiredCondition() + participantFilter("NOT ");
    }

    /** 기간이 지났지만 실증 참가자라 뺀 행. exemptsParticipants()일 때만 쓴다. */
    public String exemptCondition() {
        return expiredCondition() + participantFilter("");
    }

    private String expiredCondition() {
        String condition = pkColumn + " < :bound AND " + timeColumn + " < :cutoff";
        if (extraCondition == null) {
            return condition;
        }
        return condition + " AND (" + extraCondition + ")";
    }

    private String participantFilter(String negation) {
        if (participantCondition == null) {
            return "";
        }
        return " AND " + negation + "(" + participantCondition + ")";
    }
}

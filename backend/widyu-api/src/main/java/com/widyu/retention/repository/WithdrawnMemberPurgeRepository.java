package com.widyu.retention.repository;

import com.widyu.retention.application.WithdrawnMemberPurgeStep;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** 탈퇴 30일 뒤 회원 자료 삭제(LLD-0187). 표와 조건은 {@link WithdrawnMemberPurgeStep}에서만 온다. */
@Repository
@RequiredArgsConstructor
public class WithdrawnMemberPurgeRepository {

    /** 다른 가족 앨범에 단 댓글은 답글이 매달려 있어 지우지 않고 내용만 가린다(LLD-0187 5.3). */
    public static final String MASKED_COMMENT = "탈퇴한 회원의 댓글입니다.";

    /** 12주 실증 서면 동의서 붙임1 선택 동의 5번(성함을 뗀 심박, 움직임 기록의 다른 연구기관 제공). 2026-12-13 PM이 정한 키다. */
    public static final String PSEUDONYMIZED_RESEARCH_USE = "pseudonymized_research_use";

    /** 다른 가족 앨범에 단 탈퇴자 댓글. 자기 앨범 댓글은 앨범과 함께 지운다. */
    private static final String OTHERS_ALBUM_COMMENTS = "member_id = :memberId AND content <> :masked"
            + " AND album_id NOT IN (SELECT album_id FROM album WHERE member_id = :memberId)";

    /** 이름 뒤에 붙은 「이전상태 → 새상태」. 이름 없는 지금 형식은 맞지 않는다. 이름에 공백, 줄바꿈이 있어도 끝의 두 상태만 잡는다. */
    private static final Pattern NAMED_STATUS_DETAIL = Pattern.compile(".+ (\\S+ → \\S+)", Pattern.DOTALL);

    /**
     * 정리 대상 회원(별칭 {@code m}): 탈퇴 시각이 컷오프보다 앞서고 아직 지우지 않았으며, 회차 내보내기가 대기 중이거나 만드는
     * 중이 아니고 소셜 연동 해제가 대기 중이 아니다(LLD-0187 5.1). 고를 때와 판정 서버를 부르기 직전(LLD-0225 5.1)에 같이 쓴다.
     */
    private static final String DUE_MEMBER = "m.withdrawn_at < :cutoff AND m.personal_data_purged_at IS NULL"
            + " AND NOT EXISTS (SELECT 1 FROM run_export e JOIN collection_run r ON e.run_id = r.run_id"
            + " WHERE r.member_id = m.id AND e.status IN ('QUEUED', 'RUNNING'))"
            + " AND NOT EXISTS (SELECT 1 FROM social_unlink_task t"
            + " WHERE t.member_id = m.id AND t.status = 'PENDING')";

    private final NamedParameterJdbcTemplate jdbc;

    /**
     * 탈퇴 시각이 컷오프보다 앞서고 아직 지우지 않은 회원을 {@code afterId} 다음부터 ID 순으로 고른다. 관리자 정지는 탈퇴
     * 시각이 없어 고르지 않는다. 회차 내보내기가 대기 중이거나 만드는 중인 회원과 소셜 연동 해제가 대기 중인 회원은
     * 다음 날로 미룬다(LLD-0187 5.1). 고른 뒤 시작된 내보내기는 {@link #lockRunsAndHasActiveExport}가 다시 본다.
     */
    public List<Long> findDueMemberIds(LocalDateTime cutoff, long afterId, int limit) {
        return jdbc.queryForList(
                "SELECT m.id FROM member m WHERE " + DUE_MEMBER + " AND m.id > :afterId ORDER BY m.id LIMIT :limit",
                new MapSqlParameterSource().addValue("cutoff", cutoff).addValue("afterId", afterId)
                        .addValue("limit", limit),
                Long.class);
    }

    /**
     * 고른 뒤 판정 서버를 부르기 직전에 아직 정리 대상인지 다시 본다(LLD-0225 5.1). 잠그지 않는다. 고른 뒤 관리자가 되살렸거나
     * 회차 내보내기, 소셜 연동 해제가 대기에 들어간 회원의 판정 서버 자료를 먼저 지우지 않기 위해서다.
     */
    public boolean isDue(Long memberId, LocalDateTime cutoff) {
        return !jdbc.queryForList("SELECT m.id FROM member m WHERE m.id = :memberId AND " + DUE_MEMBER,
                member(memberId).addValue("cutoff", cutoff), Long.class).isEmpty();
    }

    /**
     * 회원 행을 쓰기 잠금하고 아직 정리 대상인지 다시 본다. 고른 뒤 관리자가 되살렸거나 이미 지웠으면 false.
     * 관리자 상태 변경도 같은 행을 쓰기 잠금하므로 줄을 선다.
     */
    public boolean lockIfDue(Long memberId, LocalDateTime cutoff) {
        return !jdbc.queryForList(
                "SELECT id FROM member WHERE id = :memberId AND withdrawn_at < :cutoff"
                        + " AND personal_data_purged_at IS NULL FOR UPDATE",
                member(memberId).addValue("cutoff", cutoff), Long.class).isEmpty();
    }

    /**
     * 그 회원의 회차 행을 쓰기 잠금하고 대기 중이거나 만드는 중인 내보내기가 있는지 본다. 내보내기 요청도 같은 회차 행을
     * 쓰기 잠금한 뒤 대기 행을 저장하므로, 잠근 뒤에는 새 내보내기가 생기지 않고 정리가 커밋되면 요청은 회차를 찾지
     * 못한다. 고른 뒤 잠그기 전에 시작된 내보내기는 여기서 보고 그 회원을 미룬다.
     */
    public boolean lockRunsAndHasActiveExport(Long memberId) {
        jdbc.queryForList("SELECT id FROM collection_run WHERE member_id = :memberId FOR UPDATE",
                member(memberId), Long.class);
        Long active = jdbc.queryForObject(
                "SELECT COUNT(*) FROM run_export e JOIN collection_run r ON e.run_id = r.run_id"
                        + " WHERE r.member_id = :memberId AND e.status IN ('QUEUED', 'RUNNING')",
                member(memberId), Long.class);
        return active != null && active > 0;
    }

    /**
     * 관리자 상태 변경 감사 로그의 옛 상세(「이름 이전상태 → 새상태」)에서 이름을 걷어 상태 변화만 남긴다. 감사 로그는
     * 남기는 기록이라 대상 회원은 ID로만 남아야 한다(ADR-0043 결정 7). 지금 상세는 이름 없이 저장한다.
     */
    public long stripNameFromStatusAuditLogs(Long memberId) {
        List<Map<String, Object>> logs = jdbc.queryForList(
                "SELECT audit_log_id, detail FROM admin_audit_log WHERE action = 'MEMBER_STATUS_CHANGE'"
                        + " AND target_type = 'MEMBER' AND target_id = :memberId AND detail IS NOT NULL",
                member(memberId));
        long stripped = 0;
        for (Map<String, Object> log : logs) {
            Matcher named = NAMED_STATUS_DETAIL.matcher((String) log.get("detail"));
            if (named.matches()) {
                stripped += jdbc.update("UPDATE admin_audit_log SET detail = :detail WHERE audit_log_id = :id",
                        new MapSqlParameterSource().addValue("detail", named.group(1))
                                .addValue("id", log.get("audit_log_id")));
            }
        }
        return stripped;
    }

    /**
     * 탈퇴자의 기기 토큰을 가리키는 다른 회원의 알림센터 행은 지우지 않고 토큰만 끊는다. 같은 기기에서 다른 보호자가
     * 받은 알림이 토큰 주인이 바뀐 뒤에도 그 보호자 기록으로 남아 있어서다. 받는 사람이 없는 옛 행은 토큰 주인 것으로 보고 지운다.
     */
    public long unlinkOthersNotificationTokens(Long memberId) {
        return jdbc.update(
                "UPDATE fcm_notification SET member_fcm_token_id = NULL"
                        + " WHERE member_fcm_token_id IN (SELECT id FROM member_fcm_token WHERE member_id = :memberId)"
                        + " AND recipient_member_id <> :memberId",
                member(memberId));
    }

    /** 실행 시작 때 대상마다 0건 기록을 만든다. 회원별 트랜잭션이 지운 건수를 여기에 더한다. */
    public void startLog(String runId, List<String> targets, LocalDateTime cutoff, LocalDateTime startedAt) {
        for (String target : targets) {
            jdbc.update("INSERT INTO data_purge_log (run_id, target, dry_run, cutoff_at, target_rows, started_at,"
                            + " finished_at) VALUES (:runId, :target, FALSE, :cutoff, 0, :at, :at)",
                    new MapSqlParameterSource().addValue("runId", runId).addValue("target", target)
                            .addValue("cutoff", cutoff).addValue("at", startedAt));
        }
    }

    /** 회원 삭제와 같은 트랜잭션에서 더한다. 실행 도중 멈춰도 커밋된 회원의 건수는 남는다. */
    public void addLogRows(String runId, String target, long rows, LocalDateTime finishedAt) {
        jdbc.update("UPDATE data_purge_log SET target_rows = target_rows + :rows, finished_at = :at"
                        + " WHERE run_id = :runId AND target = :target",
                new MapSqlParameterSource().addValue("rows", rows).addValue("at", finishedAt)
                        .addValue("runId", runId).addValue("target", target));
    }

    public long delete(WithdrawnMemberPurgeStep step, Long memberId) {
        return jdbc.update("DELETE FROM " + step.table() + " WHERE " + step.condition(), member(memberId));
    }

    /**
     * 실증 회차 내보내기 zip의 S3 키. 행보다 먼저 읽는다. 워커가 올린 뒤 완료 저장에 실패하면 키 없는 FAILED 행이
     * 남으므로, 키가 없으면 워커와 같은 규칙({@code RunExportWorker.s3Key})으로 만든다. 없는 키 삭제는 해가 없다.
     */
    public List<String> runExportObjectKeys(Long memberId) {
        return jdbc.queryForList(
                "SELECT COALESCE(e.s3_key, CONCAT('exports/', e.run_id, '/', e.export_id, '/run_', e.run_id, '.zip'))"
                        + " FROM run_export e JOIN collection_run r ON e.run_id = r.run_id"
                        + " WHERE r.member_id = :memberId",
                member(memberId), String.class);
    }

    /** 탈퇴자가 올린 앨범의 사진, 영상, 썸네일 주소. 행을 지우기 전에 읽는다. */
    public List<String> albumFileUrls(Long memberId) {
        return jdbc.queryForList(
                "SELECT u.media_url FROM album_media_url u JOIN album a ON u.album_id = a.album_id"
                        + " WHERE a.member_id = :memberId AND u.media_url IS NOT NULL"
                        + " UNION ALL SELECT t.thumbnail_url FROM album_thumbnail_url t"
                        + " JOIN album a ON t.album_id = a.album_id"
                        + " WHERE a.member_id = :memberId AND t.thumbnail_url IS NOT NULL",
                member(memberId), String.class);
    }

    /** 탈퇴 때 지웠어야 할 복약 인증 사진이 남아 있으면 함께 지운다(LLD-0030). */
    public List<String> medicationProofImageUrls(Long memberId) {
        return jdbc.queryForList(
                "SELECT i.image_url FROM medication_proof_images i JOIN medication_proof p"
                        + " ON i.medication_proof_id = p.id WHERE p.member_id = :memberId AND i.image_url IS NOT NULL",
                member(memberId), String.class);
    }

    /** 센서 원문 S3 키. 묶음 전용 객체와 묶음 객체의 유일한 목록이라 행보다 먼저 읽는다(ADR-0030 결정 1). 빈 키는 뺀다. */
    public List<String> sensorObjectKeys(Long memberId) {
        return jdbc.queryForList(
                "SELECT s3_key FROM sensor_batch WHERE member_id = :memberId AND s3_key <> ''"
                        + " UNION ALL SELECT object_key FROM sensor_object WHERE member_id = :memberId",
                member(memberId), String.class);
    }

    public long maskComments(Long memberId) {
        return jdbc.update(
                "UPDATE album_comment SET content = :masked WHERE " + OTHERS_ALBUM_COMMENTS,
                member(memberId).addValue("masked", MASKED_COMMENT));
    }

    /**
     * 판정 서버 삭제 때 가명 사본을 남길지(LLD-0225 4절). 서면 동의서 선택 동의 5번 {@link #PSEUDONYMIZED_RESEARCH_USE}에
     * 동의한(값 true) 참여 기록이 하나라도 있고, 그 회원의 어떤 참여 기록도 이 항목을 철회하지 않았을 때만 true다. 전체 철회,
     * 이 항목을 담은 일부 철회는 철회로 본다. 철회 범위가 비어 있는 철회 행도 철회로 본다. 참여 기록이 없으면 false.
     * 참여 기록은 이 작업이 지우므로 지우기 전에 읽는다.
     *
     * <p>동의 키는 자바에서 글자 그대로 견준다. MySQL 정렬 규칙({@code utf8mb4_unicode_ci})은 대소문자와 악센트를 구분하지
     * 않아 {@code pseudonymizéd_research_use} 같은 다른 키를 같은 키로 읽는다. 철회 쪽은 SQL 비교를 그대로 둔다. 거기서는
     * 비슷한 키를 철회로 읽는 쪽이 「남기지 않음」이라 안전하다.
     */
    public boolean keepsPseudonymized(Long memberId) {
        MapSqlParameterSource params = member(memberId).addValue("key", PSEUDONYMIZED_RESEARCH_USE);
        List<String> grantedKeys = jdbc.queryForList(
                "SELECT c.consent_key FROM study_participation p JOIN study_participation_consent c"
                        + " ON c.study_participation_id = p.study_participation_id"
                        + " WHERE p.member_id = :memberId AND c.granted = TRUE",
                params, String.class);
        if (!grantedKeys.contains(PSEUDONYMIZED_RESEARCH_USE)) {
            return false;
        }
        Long withdrawn = jdbc.queryForObject(
                "SELECT COUNT(*) FROM study_participation p WHERE p.member_id = :memberId AND p.status = 'WITHDRAWN'"
                        + " AND (p.withdrawal_scope IS NULL OR p.withdrawal_scope <> 'SELECTED_CONSENTS'"
                        + " OR EXISTS (SELECT 1 FROM study_participation_withdrawal_item w"
                        + " WHERE w.study_participation_id = p.study_participation_id AND w.consent_key = :key))",
                params, Long.class);
        return withdrawn != null && withdrawn == 0;
    }

    public void markPurged(Long memberId, LocalDateTime now) {
        jdbc.update("UPDATE member SET personal_data_purged_at = :now WHERE id = :memberId",
                member(memberId).addValue("now", now));
    }

    private static MapSqlParameterSource member(Long memberId) {
        return new MapSqlParameterSource(Map.of("memberId", memberId));
    }
}

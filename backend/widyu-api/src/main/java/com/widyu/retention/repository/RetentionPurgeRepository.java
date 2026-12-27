package com.widyu.retention.repository;

import com.widyu.retention.application.RetentionTarget;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 보관 기간이 지난 행을 PK 범위로 찾는다(LLD-0136 5.2).
 *
 * <p>대상 테이블에는 기준 시각 인덱스가 없다. 기준 시각이 PK와 함께 늘어나므로 PK 이분 탐색으로
 * 경계를 찾고, 경계 앞의 PK 범위만 센다. 기간 안의 행은 읽지 않는다. 지울 PK도 같은 조건으로 고른다(5.3).
 */
@Repository
@RequiredArgsConstructor
public class RetentionPurgeRepository {

    private final NamedParameterJdbcTemplate jdbc;

    /**
     * 그 PK부터 처음 만나는 행이 컷오프 이후인 가장 작은 PK 값. 이보다 작은 PK의 행은 기간이 지났다.
     * 표가 비었으면 0. 탐색 한 번은 PK 인덱스로 한 행만 읽는다.
     */
    public long findBoundary(RetentionTarget target, LocalDateTime cutoff) {
        Map<String, Object> range = jdbc.queryForMap(
                "SELECT MIN(" + target.pkColumn() + ") AS lo, MAX(" + target.pkColumn() + ") AS hi FROM "
                        + target.table(), Map.of());
        if (range.get("lo") == null) {
            return 0;
        }
        long lo = ((Number) range.get("lo")).longValue();
        long hi = ((Number) range.get("hi")).longValue() + 1;
        while (lo < hi) {
            long mid = lo + (hi - lo) / 2;
            if (isFreshFrom(target, mid, cutoff)) {
                hi = mid;
            } else {
                lo = mid + 1;
            }
        }
        return lo;
    }

    public long countTargets(RetentionTarget target, long bound, LocalDateTime cutoff, LocalDateTime now) {
        return count(target, target.targetCondition(), bound, cutoff, now);
    }

    public long countExempt(RetentionTarget target, long bound, LocalDateTime cutoff, LocalDateTime now) {
        return count(target, target.exemptCondition(), bound, cutoff, now);
    }

    /** 세는 조건과 같은 조건으로 {@code afterPk} 뒤의 PK를 오름차순으로 {@code limit}개 고른다. */
    public List<Long> findTargetIds(RetentionTarget target, long bound, LocalDateTime cutoff, LocalDateTime now,
                                    long afterPk, int limit) {
        String pk = target.pkColumn();
        return jdbc.queryForList(
                "SELECT " + pk + " FROM " + target.table() + " WHERE " + target.targetCondition()
                        + " AND " + pk + " > :afterPk ORDER BY " + pk + " LIMIT :limit",
                params(bound, cutoff, now).addValue("afterPk", afterPk).addValue("limit", limit),
                Long.class);
    }

    /**
     * {@link #findTargetIds}와 같은 조건으로 PK와 S3 원문 키를 고른다. 원문 키 칸이 있는 표만 쓴다(LLD-0136 5.5).
     */
    public List<TargetObject> findTargetObjects(RetentionTarget target, long bound, LocalDateTime cutoff,
                                                LocalDateTime now, long afterPk, int limit) {
        String pk = target.pkColumn();
        return jdbc.query(
                "SELECT " + pk + ", " + target.objectKeyColumn() + " FROM " + target.table()
                        + " WHERE " + target.targetCondition()
                        + " AND " + pk + " > :afterPk ORDER BY " + pk + " LIMIT :limit",
                params(bound, cutoff, now).addValue("afterPk", afterPk).addValue("limit", limit),
                (rs, rowNum) -> new TargetObject(rs.getLong(1), rs.getString(2)));
    }

    /**
     * 실증 참가 기록 전체를 쓰기 잠금한다. 묶음 트랜잭션이 끝날 때까지 참가 등록과 삭제 처리 표시가 줄을 서서,
     * 고른 뒤 지우기 전에 참가자가 된 회원의 행을 지우지 않는다(LLD-0136 5.3). 작은 관리자 전용 표다.
     */
    public void lockParticipants() {
        jdbc.queryForList("SELECT study_participation_id FROM study_participation FOR UPDATE", Map.of(), Long.class);
    }

    /**
     * 가리키는 행부터 지우고 고른 행을 지운다. 호출자 트랜잭션 하나에서 돈다. 지운 대상 행 수만 돌려준다.
     * 마지막 삭제는 고른 PK에 세는 조건을 다시 건다. 고른 뒤 조건이 바뀐 행(새 발송이 붙은 알림)은 남는다.
     */
    public long deleteByIds(RetentionTarget target, List<Long> ids, long bound, LocalDateTime cutoff,
                            LocalDateTime now) {
        MapSqlParameterSource params = params(bound, cutoff, now).addValue("ids", ids);
        for (String dependentDelete : target.dependentDeletes()) {
            jdbc.update(dependentDelete, params);
        }
        return jdbc.update("DELETE FROM " + target.table() + " WHERE " + target.pkColumn() + " IN (:ids) AND "
                + target.targetCondition(), params);
    }

    /** 지울 행 하나와 그 행이 가리키는 S3 원문 키. */
    public record TargetObject(long id, String objectKey) {
    }

    private boolean isFreshFrom(RetentionTarget target, long pk, LocalDateTime cutoff) {
        List<LocalDateTime> times = jdbc.queryForList(
                "SELECT " + target.timeColumn() + " FROM " + target.table()
                        + " WHERE " + target.pkColumn() + " >= :pk ORDER BY " + target.pkColumn() + " LIMIT 1",
                Map.of("pk", pk), LocalDateTime.class);
        return times.isEmpty() || !times.get(0).isBefore(cutoff);
    }

    private long count(RetentionTarget target, String condition, long bound,
                       LocalDateTime cutoff, LocalDateTime now) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM " + target.table() + " WHERE " + condition,
                params(bound, cutoff, now),
                Long.class);
        return count;
    }

    /** 조건 문장의 파라미터. 참가자를 빼지 않는 표는 {@code keepEndedFrom}을 쓰지 않는다. */
    static MapSqlParameterSource params(long bound, LocalDateTime cutoff, LocalDateTime now) {
        return new MapSqlParameterSource()
                .addValue("bound", bound)
                .addValue("cutoff", cutoff)
                .addValue("now", now)
                .addValue("keepEndedFrom", RetentionTarget.keepEndedFrom(now));
    }
}

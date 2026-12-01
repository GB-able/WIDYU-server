package com.widyu.retention.application;

import com.widyu.global.properties.RetentionPurgeProperties;
import com.widyu.retention.DataPurgeLog;
import com.widyu.retention.repository.DataPurgeLogRepository;
import com.widyu.retention.repository.RetentionPurgeRepository;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 보관 기간이 지난 자료를 테이블별로 세고, dry-run이 꺼져 있으면 지운다(LLD-0136 5.1, 5.3).
 *
 * <p>메서드에 트랜잭션이 없다. 건수 조회는 잠금 없는 읽기이고, 삭제는 1,000건 묶음마다 자기 트랜잭션이라
 * 행 잠금을 짧게 잡는다. 기록 한 행은 저장마다 자기 트랜잭션이다. 한 테이블이 실패해도 기록을 남기고 다음 테이블로 간다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RetentionPurgeService {

    /** 한 묶음에서 고르고 지우는 행 수. 3단계 S3 DeleteObjects 한 번의 상한도 1,000이다. */
    static final int CHUNK_SIZE = 1000;

    private final RetentionPurgeRepository retentionPurgeRepository;
    private final DataPurgeLogRepository dataPurgeLogRepository;
    private final RetentionPurgeProperties properties;
    private final PlatformTransactionManager transactionManager;

    public void purgeExpired(LocalDateTime now) {
        String runId = UUID.randomUUID().toString();
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        // 참가 기록 잠금이 간격까지 잡아 참가 등록을 막으려면 REPEATABLE READ여야 한다(LLD-0136 5.3).
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        for (RetentionTarget target : RetentionTarget.values()) {
            purgeTarget(runId, target, now, transaction);
        }
    }

    private void purgeTarget(String runId, RetentionTarget target, LocalDateTime now, TransactionTemplate transaction) {
        LocalDateTime startedAt = LocalDateTime.now();
        LocalDateTime cutoff = target.cutoff(now);
        boolean deleting = !properties.dryRun() && target.deletesRows();
        long deleted = 0;
        try {
            long bound = retentionPurgeRepository.findBoundary(target, cutoff);
            long targetRows = retentionPurgeRepository.countTargets(target, bound, cutoff, now);
            Long exemptRows = null;
            if (target.exemptsParticipants()) {
                exemptRows = retentionPurgeRepository.countExempt(target, bound, cutoff, now);
            }
            if (!deleting) {
                dataPurgeLogRepository.save(DataPurgeLog.counted(
                        runId, target.table(), cutoff, targetRows, exemptRows, startedAt, LocalDateTime.now()));
                log.info("[RETENTION] 보관 기간 경과 건수 dryRun=true target={} cutoff={} targetRows={} exemptRows={}",
                        target.table(), cutoff, targetRows, exemptRows);
                return;
            }

            long max = properties.maxRowsPerTable();
            long afterPk = 0;
            while (deleted < max) {
                long from = afterPk;
                int limit = (int) Math.min(CHUNK_SIZE, max - deleted);
                Chunk chunk = transaction.execute(status -> deleteChunk(target, bound, cutoff, now, from, limit));
                if (chunk == null) {
                    break;
                }
                deleted += chunk.deleted();
                afterPk = chunk.lastPk();
            }
            boolean capped = deleted >= max;
            dataPurgeLogRepository.save(DataPurgeLog.purged(runId, target.table(), cutoff, targetRows, exemptRows,
                    deleted, capped, null, startedAt, LocalDateTime.now()));
            log.info("[RETENTION] 보관 기간 경과 삭제 dryRun=false target={} cutoff={} targetRows={} exemptRows={}"
                    + " deletedRows={} capped={}", target.table(), cutoff, targetRows, exemptRows, deleted, capped);
        } catch (RuntimeException e) {
            // 예외 메시지에는 SQL 값이 섞일 수 있어 클래스 이름만 남긴다(LLD-0136 6절).
            String errorType = e.getClass().getSimpleName();
            log.warn("[RETENTION] 보관 기간 정리 실패 target={} deletedRows={} cause={}",
                    target.table(), deleted, errorType);
            if (deleting) {
                // 실패한 테이블의 건수 칸은 비운다(LLD-0136 4.3). 이미 커밋된 삭제 수는 남긴다.
                dataPurgeLogRepository.save(DataPurgeLog.purged(runId, target.table(), cutoff, null, null,
                        deleted, false, errorType, startedAt, LocalDateTime.now()));
                return;
            }
            dataPurgeLogRepository.save(DataPurgeLog.failed(
                    runId, target.table(), cutoff, errorType, startedAt, LocalDateTime.now()));
        }
    }

    /**
     * 한 트랜잭션에서 고르고 지운다. 고를 행이 없으면 null. 참가자를 빼는 표는 참가 기록을 먼저 잠가,
     * 고른 뒤 지우기 전에 참가자가 된 회원의 행(사건이면 딸린 행까지)을 지우지 않는다.
     */
    private Chunk deleteChunk(RetentionTarget target, long bound, LocalDateTime cutoff, LocalDateTime now,
                              long afterPk, int limit) {
        if (target.exemptsParticipants()) {
            retentionPurgeRepository.lockParticipants();
        }
        List<Long> ids = retentionPurgeRepository.findTargetIds(target, bound, cutoff, now, afterPk, limit);
        if (ids.isEmpty()) {
            return null;
        }
        long deleted = retentionPurgeRepository.deleteByIds(target, ids, bound, cutoff, now);
        return new Chunk(ids.get(ids.size() - 1), deleted);
    }

    private record Chunk(long lastPk, long deleted) {
    }
}

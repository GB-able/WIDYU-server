package com.widyu.retention.application;

import com.widyu.global.infrastructure.s3.deletion.S3ObjectDeletionTaskService;
import com.widyu.heart.application.AiMemberForgetClient;
import com.widyu.heart.application.AiMemberForgetClient.Result;
import com.widyu.retention.DataPurgeLog;
import com.widyu.retention.repository.DataPurgeLogRepository;
import com.widyu.retention.repository.WithdrawnMemberPurgeRepository;
import java.time.LocalDateTime;
import java.time.Period;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 탈퇴한 지 30일이 지난 회원의 개인 자료를 지운다(LLD-0187, ADR-0043 결정 7). 회원 행은 묘비로 남긴다.
 *
 * <p>회원 한 명이 트랜잭션 하나다. 한 회원이 실패해도 롤백은 그 회원뿐이고 다음 회원으로 간다.
 * 실증 참가자도 같게 지운다(2026-11-23 기획자 답변). 세기만 하는 경로는 없다(사용자 결정, 결정 9 대체).
 *
 * <p>회원마다 트랜잭션 밖에서 판정 서버의 그 회원 자료를 먼저 지운다(LLD-0225). 지웠다는 200을 받은 회원만 DB를 지우고,
 * 못 받은 회원은 DB를 그대로 두어 다음 날 다시 고른다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WithdrawnMemberPurgeService {

    static final Period GRACE = Period.ofDays(30);
    // ponytail: 한 회원의 자료를 한 트랜잭션에 지우므로 센서 묶음이 아주 많으면 길어진다
    static final int MEMBERS_PER_PAGE = 100;
    static final String MASK_TARGET = "withdrawn.album_comment_mask";
    static final String AUDIT_NAME_TARGET = "withdrawn.admin_audit_log_name";
    static final String FAILURE_TARGET = "withdrawn.member";
    static final String AI_FORGET_DEFERRED_TARGET = "withdrawn.ai_forget";

    private final WithdrawnMemberPurgeRepository repository;
    private final DataPurgeLogRepository dataPurgeLogRepository;
    private final S3ObjectDeletionTaskService s3ObjectDeletionTaskService;
    private final PlatformTransactionManager transactionManager;
    private final AiMemberForgetClient aiMemberForgetClient;

    public void purge(LocalDateTime now) {
        LocalDateTime startedAt = LocalDateTime.now();
        LocalDateTime cutoff = now.minus(GRACE);
        List<Long> memberIds = repository.findDueMemberIds(cutoff, 0L, MEMBERS_PER_PAGE);
        if (memberIds.isEmpty()) {
            return;
        }

        String runId = UUID.randomUUID().toString();
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        List<String> targets = new ArrayList<>();
        for (WithdrawnMemberPurgeStep step : WithdrawnMemberPurgeStep.values()) {
            targets.add(step.logTarget());
        }
        targets.add(MASK_TARGET);
        targets.add(AUDIT_NAME_TARGET);
        transaction.executeWithoutResult(status -> repository.startLog(runId, targets, cutoff, startedAt));

        int purged = 0;
        int failed = 0;
        int deferred = 0;
        // 실패한 회원 다음부터 이어 고른다. 앞쪽 회원이 계속 실패해도 뒤 회원이 막히지 않고, 실패 회원은 다음 날 다시 고른다.
        while (!memberIds.isEmpty()) {
            for (Long memberId : memberIds) {
                try {
                    // 판정 서버 호출은 회원 행 잠금 밖에서 한다. 대상 여부와 동의는 클라이언트가 송신 잠금을 얻은 뒤 읽는다.
                    // 고른 뒤 대상에서 빠진 회원(되살림, 내보내기, 연동 해제 대기)은 SKIPPED라 트랜잭션 안의 재확인이
                    // false인 경우와 같게 세지 않는다.
                    Result result = aiMemberForgetClient.forget(memberId, () -> keepIfDue(memberId, cutoff));
                    if (result == Result.SKIPPED) {
                        continue;
                    }
                    if (result == Result.DEFERRED) {
                        deferred++;
                        continue;
                    }
                    if (Boolean.TRUE.equals(transaction.execute(status -> purgeMember(memberId, cutoff, now, runId)))) {
                        purged++;
                    }
                } catch (RuntimeException e) {
                    failed++;
                    // 예외 메시지에는 SQL 값이 섞일 수 있어 클래스 이름만 남긴다(LLD-0136 6절).
                    log.warn("[WITHDRAWAL_PURGE] 회원 자료 삭제 실패 memberId={} cause={}",
                            memberId, e.getClass().getSimpleName());
                }
            }
            memberIds = repository.findDueMemberIds(cutoff, memberIds.get(memberIds.size() - 1), MEMBERS_PER_PAGE);
        }
        if (failed > 0) {
            dataPurgeLogRepository.save(DataPurgeLog.deleted(
                    runId, FAILURE_TARGET, cutoff, null, "FAILED_MEMBERS=" + failed, startedAt, LocalDateTime.now()));
        }
        if (deferred > 0) {
            dataPurgeLogRepository.save(DataPurgeLog.deleted(runId, AI_FORGET_DEFERRED_TARGET, cutoff, null,
                    "DEFERRED_MEMBERS=" + deferred, startedAt, LocalDateTime.now()));
        }
        log.info("[WITHDRAWAL_PURGE] cutoff={} members={} failed={} aiForgetDeferred={}",
                cutoff, purged, failed, deferred);
    }

    /**
     * 아직 정리 대상이면 가명 사본을 남길지(LLD-0225 4.1), 대상이 아니면 빈 값. 동의 항목은 이 작업이 지우므로 지우기 전에
     * 읽는다. DB 예외는 그대로 올라가 그 회원을 실패로 센다.
     */
    private Optional<Boolean> keepIfDue(Long memberId, LocalDateTime cutoff) {
        if (!repository.isDue(memberId, cutoff)) {
            return Optional.empty();
        }
        return Optional.of(repository.keepsPseudonymized(memberId));
    }

    /** 고른 뒤 되살렸거나 이미 지웠거나 회차 내보내기가 시작된 회원이면 아무것도 하지 않고 false. */
    private boolean purgeMember(Long memberId, LocalDateTime cutoff, LocalDateTime now, String runId) {
        if (!repository.lockIfDue(memberId, cutoff) || repository.lockRunsAndHasActiveExport(memberId)) {
            return false;
        }
        // 행을 지우기 전에 파일 목록을 읽는다. 작업은 이 트랜잭션과 함께 커밋되고 커밋 뒤 지워진다.
        List<String> urls = new ArrayList<>(repository.albumFileUrls(memberId));
        urls.addAll(repository.medicationProofImageUrls(memberId));
        // 사진은 원본과 썸네일 주소가 같아 한 번만 넣는다.
        s3ObjectDeletionTaskService.schedule(memberId, urls.stream().distinct().toList());
        List<String> keys = new ArrayList<>(repository.sensorObjectKeys(memberId));
        keys.addAll(repository.runExportObjectKeys(memberId));
        s3ObjectDeletionTaskService.scheduleKeys(memberId, keys);
        repository.unlinkOthersNotificationTokens(memberId);

        LocalDateTime finishedAt = LocalDateTime.now();
        for (WithdrawnMemberPurgeStep step : WithdrawnMemberPurgeStep.values()) {
            addLogRows(runId, step.logTarget(), repository.delete(step, memberId), finishedAt);
        }
        addLogRows(runId, MASK_TARGET, repository.maskComments(memberId), finishedAt);
        addLogRows(runId, AUDIT_NAME_TARGET, repository.stripNameFromStatusAuditLogs(memberId), finishedAt);
        repository.markPurged(memberId, now);
        return true;
    }

    private void addLogRows(String runId, String target, long rows, LocalDateTime finishedAt) {
        if (rows > 0) {
            repository.addLogRows(runId, target, rows, finishedAt);
        }
    }
}

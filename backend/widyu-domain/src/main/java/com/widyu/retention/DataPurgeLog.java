package com.widyu.retention;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import java.time.LocalDateTime;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 보관 기간 정리 작업 한 번, 테이블 하나의 결과(LLD-0136 4.3).
 *
 * <p>회원 ID, 좌표, 건강값을 담지 않는다. 테이블 이름과 건수만 남긴다.
 * 실패하면 건수는 비우고 예외 클래스 이름만 남긴다.
 */
@Entity
@Getter
@Table(
        name = "data_purge_log",
        indexes = @Index(name = "idx_data_purge_log_started", columnList = "started_at")
)
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class DataPurgeLog {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "data_purge_log_id")
    private Long id;

    /** 한 번의 실행을 묶는 UUID. */
    @Column(name = "run_id", nullable = false, length = 36)
    private String runId;

    /** 대상 테이블 이름. */
    @Column(name = "target", nullable = false, length = 40)
    private String target;

    /** 지우지 않고 세기만 했는지. */
    @Column(name = "dry_run", nullable = false)
    private boolean dryRun;

    /** 이 시각보다 앞선 행이 대상이다. */
    @Column(name = "cutoff_at", nullable = false)
    private LocalDateTime cutoffAt;

    /** 조건에 맞는 행 수(실증 참가자 제외 뒤). 실패하면 null. */
    @Column(name = "target_rows")
    private Long targetRows;

    /** 기간이 지났지만 실증 참가자라 뺀 행 수. 제외 규칙이 없는 테이블과 실패하면 null. */
    @Column(name = "exempt_rows")
    private Long exemptRows;

    @Column(name = "error_type", length = 100)
    private String errorType;

    /** 실제로 지운 행 수(LLD-0136 2단계). 세기만 했으면 null. 도중에 실패하면 그때까지 커밋된 수. */
    @Column(name = "deleted_rows")
    private Long deletedRows;

    /** 하룻밤 상한에 닿아 멈췄는지. 세기만 했으면 null. */
    @Column(name = "capped")
    private Boolean capped;

    /** S3 원문을 지우지 못해 행을 남긴 수(LLD-0136 3단계). 원문이 없는 테이블과 세기만 했으면 null. */
    @Column(name = "failed_objects")
    private Long failedObjects;

    @Column(name = "started_at", nullable = false)
    private LocalDateTime startedAt;

    @Column(name = "finished_at", nullable = false)
    private LocalDateTime finishedAt;

    private DataPurgeLog(String runId, String target, boolean dryRun, LocalDateTime cutoffAt,
                         Long targetRows, Long exemptRows, String errorType,
                         LocalDateTime startedAt, LocalDateTime finishedAt) {
        this.runId = runId;
        this.target = target;
        this.dryRun = dryRun;
        this.cutoffAt = cutoffAt;
        this.targetRows = targetRows;
        this.exemptRows = exemptRows;
        this.errorType = errorType;
        this.startedAt = startedAt;
        this.finishedAt = finishedAt;
    }

    public static DataPurgeLog counted(String runId, String target, LocalDateTime cutoffAt,
                                       long targetRows, Long exemptRows,
                                       LocalDateTime startedAt, LocalDateTime finishedAt) {
        return new DataPurgeLog(runId, target, true, cutoffAt, targetRows, exemptRows, null,
                startedAt, finishedAt);
    }

    /** 탈퇴 30일 뒤 삭제(LLD-0187). 지운 건수를 {@code dry_run=false}로 남긴다. 회원 실패는 {@code errorType}에 건수를 남긴다. */
    public static DataPurgeLog deleted(String runId, String target, LocalDateTime cutoffAt, Long deletedRows,
                                       String errorType, LocalDateTime startedAt, LocalDateTime finishedAt) {
        return new DataPurgeLog(runId, target, false, cutoffAt, deletedRows, null, errorType,
                startedAt, finishedAt);
    }

    public static DataPurgeLog failed(String runId, String target, LocalDateTime cutoffAt,
                                      String errorType, LocalDateTime startedAt, LocalDateTime finishedAt) {
        return new DataPurgeLog(runId, target, true, cutoffAt, null, null, errorType,
                startedAt, finishedAt);
    }

    /**
     * 보관 기간 정리가 실제로 지운 결과(LLD-0136 2단계). {@code targetRows}는 지우기 직전에 센 수다.
     * 도중에 실패하면 {@code errorType}과 그때까지 지운 수를 남긴다. {@code failedObjects}는 S3 원문이 있는 표만 채운다.
     */
    public static DataPurgeLog purged(String runId, String target, LocalDateTime cutoffAt,
                                      Long targetRows, Long exemptRows, long deletedRows, boolean capped,
                                      Long failedObjects, String errorType,
                                      LocalDateTime startedAt, LocalDateTime finishedAt) {
        DataPurgeLog log = new DataPurgeLog(runId, target, false, cutoffAt, targetRows, exemptRows, errorType,
                startedAt, finishedAt);
        log.deletedRows = deletedRows;
        log.capped = capped;
        log.failedObjects = failedObjects;
        return log;
    }
}

package com.widyu.sensor.repository;

import com.widyu.sensor.SensorBatch;
import java.util.Optional;
import java.util.Collection;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface SensorBatchRepository extends JpaRepository<SensorBatch, Long> {

    Optional<SensorBatch> findByBatchId(String batchId);

    /**
     * 같은 회원의 같은 계보(원 묶음과 그 재전송들)에서 이 묶음보다 먼저 저장된 묶음(LLD-0138 5.1).
     * 공유 잠금 조회라 다른 요청이 넣고 아직 커밋하지 않은 계보 행이 있으면 그 커밋을 기다려 본다.
     */
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("""
            SELECT batch FROM SensorBatch batch
             WHERE batch.member.id = :memberId
               AND (batch.batchId = :rootBatchId
                    OR (batch.isResend = true AND batch.originalBatchId = :rootBatchId))
               AND batch.id < (SELECT self.id FROM SensorBatch self WHERE self.batchId = :batchId)
            """)
    java.util.List<SensorBatch> findEarlierInLineageForShare(
            @Param("memberId") Long memberId,
            @Param("rootBatchId") String rootBatchId,
            @Param("batchId") String batchId);

    /** 내보내기: 회차·스트림의 배치를 잰 시각 순으로(LLD-0050 5.3). */
    java.util.List<SensorBatch> findByRunIdAndStreamOrderByMeasuredAtStartMsAscSeqAsc(
            String runId, String stream);

    java.util.List<SensorBatch> findByRunIdOrderByMeasuredAtStartMsAsc(String runId);

    /** 시간대 내보내기: 측정 구간이 내보내는 구간과 겹치는 한 회원의 모든 스트림 묶음(LLD-0108 4절). */
    @Query("""
            SELECT batch FROM SensorBatch batch
             WHERE batch.member.id = :memberId
               AND batch.measuredAtEndMs >= :startMs
               AND batch.measuredAtStartMs <= :endMs
             ORDER BY batch.measuredAtStartMs ASC, batch.seq ASC
            """)
    java.util.List<SensorBatch> findMemberWindowBatches(
            @Param("memberId") Long memberId,
            @Param("startMs") long startMs,
            @Param("endMs") long endMs);

    /**
     * 낙상 판정 창과 겹치고 입력 마감까지 저장된 묶음(LLD-0051 5.2, LLD-0221 5.4). 측정 시작에 하한({@code minStartMs})을
     * 둬 인덱스 {@code (member_id, stream, measured_at_start_ms)}를 범위로 탄다. 하한이 없으면 그 회원의 첫 묶음부터 훑는다.
     */
    @Query("""
            SELECT batch FROM SensorBatch batch
             WHERE batch.member.id = :memberId
               AND batch.stream IN :streams
               AND batch.measuredAtStartMs >= :minStartMs
               AND batch.measuredAtEndMs >= :windowStartMs
               AND batch.measuredAtStartMs <= :windowEndMs
               AND batch.persistedAtMs <= :inputCutoffMs
             ORDER BY batch.measuredAtStartMs ASC, batch.seq ASC
            """)
    java.util.List<SensorBatch> findFallInputBatches(
            @Param("memberId") Long memberId,
            @Param("streams") Collection<String> streams,
            @Param("minStartMs") long minStartMs,
            @Param("windowStartMs") long windowStartMs,
            @Param("windowEndMs") long windowEndMs,
            @Param("inputCutoffMs") long inputCutoffMs);

    /**
     * 낙상 판정의 충격 뒤 자료 도착 확인(LLD-0221 5.3): 측정 시작이 {@code minStartMs} 이후이고 측정 끝이 {@code endMs}
     * 이상이며 가속 표본이 있는 묶음이 저장됐는지. 측정 시작은 {@code endMs} 이하여야 한다. 충격 뒤 구간을 건너뛰고 한참 뒤에
     * 다시 재기 시작한 묶음은 그 구간의 가속이 도착했다는 뜻이 아니다. 자이로만 담은 묶음({@code gyro_backfill}, 가속 0개)이 충격 뒤 시각을 덮어도
     * 가속이 도착한 것이 아니다.
     */
    @Query("""
            SELECT COUNT(batch) > 0 FROM SensorBatch batch
             WHERE batch.member.id = :memberId
               AND batch.stream = :stream
               AND batch.measuredAtStartMs >= :minStartMs
               AND batch.measuredAtStartMs <= :endMs
               AND batch.measuredAtEndMs >= :endMs
               AND batch.accN > 0
            """)
    boolean existsFallPostAcc(@Param("memberId") Long memberId, @Param("stream") String stream,
                              @Param("minStartMs") long minStartMs, @Param("endMs") long endMs);
}

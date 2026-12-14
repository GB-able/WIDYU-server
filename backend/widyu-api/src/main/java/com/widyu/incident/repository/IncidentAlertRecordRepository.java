package com.widyu.incident.repository;

import com.widyu.incident.Incident;
import com.widyu.incident.IncidentKind;
import java.util.List;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

/**
 * 알림 기록 내보내기 전용 조회(LLD-0131). {@code IncidentRepository}와 나눈 것은 다른 작업이 그 파일을 고칠 때
 * 충돌을 피하기 위해서다.
 *
 * <p>보호자 대응은 알림 조회에 조인하지 않고 따로 읽는다(LLD-0131 5.5). 조인하면 대응 수만큼 알림 줄이 는다.
 */
public interface IncidentAlertRecordRepository extends Repository<Incident, Long> {

    // ponytail: opened_at_ms만으로 거는 인덱스가 없어 범위 스캔이다. 사건은 위급 판정마다 하나라 작다.
    // 기간 조회가 느려지면 (opened_at_ms) 인덱스를 더한다.
    @Query("""
            SELECT new com.widyu.incident.repository.IncidentAlertRow(
                   i.openedAtMs, i.incidentRef, i.memberId, i.kind, i.runId,
                   i.detectionCount, i.decisionId, i.level,
                   d.hrBpm, d.hrMeasuredAtMs, d.hrAccuracy, d.reason,
                   b.onBody, b.wearState,
                   i.respondByMs, i.response, i.respondedAtMs, i.responseVia,
                   i.state, i.initialAlertSentAtMs, d.alertDelivered, d.alertAtMs,
                   i.outcome,
                   i.promptDisplayedAtMs, d.decisionAtMs, d.alertDeviceReceivedAtMs,
                   i.deviceRespondedAtMs, i.promptDisplayedVia, i.resolvedBy, i.resolvedAtMs,
                   i.emergencyCalledAtMs, i.secondAlertDueAtMs, i.secondAlertSentAtMs,
                   i.secondAlertCancelledAtMs)
              FROM Incident i
              LEFT JOIN DecisionRecord d ON d.decisionId = i.decisionId
              LEFT JOIN SensorBatch b ON b.batchId = d.triggerBatchId
             WHERE i.openedAtMs >= :fromMs
               AND i.openedAtMs < :toMs
               AND i.kind IN :kinds
             ORDER BY i.openedAtMs, i.id
            """)
    List<IncidentAlertRow> findAlertRecords(
            @Param("fromMs") long fromMs, @Param("toMs") long toMs, @Param("kinds") List<IncidentKind> kinds);

    /** 회차 내보내기의 {@code diagnostics/alert_records.csv}(LLD-0188). 칸은 기간 조회와 같다. */
    @Query("""
            SELECT new com.widyu.incident.repository.IncidentAlertRow(
                   i.openedAtMs, i.incidentRef, i.memberId, i.kind, i.runId,
                   i.detectionCount, i.decisionId, i.level,
                   d.hrBpm, d.hrMeasuredAtMs, d.hrAccuracy, d.reason,
                   b.onBody, b.wearState,
                   i.respondByMs, i.response, i.respondedAtMs, i.responseVia,
                   i.state, i.initialAlertSentAtMs, d.alertDelivered, d.alertAtMs,
                   i.outcome,
                   i.promptDisplayedAtMs, d.decisionAtMs, d.alertDeviceReceivedAtMs,
                   i.deviceRespondedAtMs, i.promptDisplayedVia, i.resolvedBy, i.resolvedAtMs,
                   i.emergencyCalledAtMs, i.secondAlertDueAtMs, i.secondAlertSentAtMs,
                   i.secondAlertCancelledAtMs)
              FROM Incident i
              LEFT JOIN DecisionRecord d ON d.decisionId = i.decisionId
              LEFT JOIN SensorBatch b ON b.batchId = d.triggerBatchId
             WHERE i.runId = :runId
               AND i.kind IN :kinds
             ORDER BY i.openedAtMs, i.id
            """)
    List<IncidentAlertRow> findRunAlertRecords(
            @Param("runId") String runId, @Param("kinds") List<IncidentKind> kinds);

    /**
     * 기간 안에 열린 알림의 보호자 대응 전부(LLD-0131 3.4.4). 대응 시각이 기간 뒤여도 싣는다. 알림 순, 그 안에서
     * 대응 시각과 {@code id} 순이라 알림마다 처음 나온 행이 첫 대응이다.
     */
    @Query("""
            SELECT new com.widyu.incident.repository.IncidentGuardianResponseRow(
                   i.incidentRef, i.memberId, g.guardianMemberId, g.responseType, g.respondedAtMs)
              FROM IncidentGuardianResponse g
              JOIN Incident i ON i.id = g.incidentId
             WHERE i.openedAtMs >= :fromMs
               AND i.openedAtMs < :toMs
               AND i.kind IN :kinds
             ORDER BY i.openedAtMs, i.id, g.respondedAtMs, g.id
            """)
    List<IncidentGuardianResponseRow> findGuardianResponses(
            @Param("fromMs") long fromMs, @Param("toMs") long toMs, @Param("kinds") List<IncidentKind> kinds);

    /** 회차 알림의 보호자 대응 전부(LLD-0188 3.3). 순서는 기간 조회와 같다. */
    @Query("""
            SELECT new com.widyu.incident.repository.IncidentGuardianResponseRow(
                   i.incidentRef, i.memberId, g.guardianMemberId, g.responseType, g.respondedAtMs)
              FROM IncidentGuardianResponse g
              JOIN Incident i ON i.id = g.incidentId
             WHERE i.runId = :runId
               AND i.kind IN :kinds
             ORDER BY i.openedAtMs, i.id, g.respondedAtMs, g.id
            """)
    List<IncidentGuardianResponseRow> findRunGuardianResponses(
            @Param("runId") String runId, @Param("kinds") List<IncidentKind> kinds);
}

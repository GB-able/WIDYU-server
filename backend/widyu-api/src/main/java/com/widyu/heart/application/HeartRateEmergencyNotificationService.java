package com.widyu.heart.application;

import com.widyu.decision.DecisionRecord;
import com.widyu.decision.repository.DecisionRecordRepository;
import com.widyu.fcm.event.heart.dto.HeartRateEmergencyEvent;
import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.global.properties.SensorProperties;
import com.widyu.heart.repository.HeartRateEmergencyRepository;
import com.widyu.incident.Incident;
import com.widyu.incident.IncidentKind;
import com.widyu.incident.application.IncidentEscalation;
import com.widyu.incident.application.IncidentService;
import com.widyu.member.repository.MemberRepository;
import io.micrometer.core.annotation.Timed;
import java.time.LocalDateTime;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 심박 저장 커밋 뒤 사건을 열고 보호자 최초 알림을 사건에서만 발행한다.
 *
 * <p>커밋 후 리스너가 아니라 저장 트랜잭션이 끝난 호출자가 {@link HeartRatePersistenceService#notifyEmergency}로 부른다.
 * 커밋 후 콜백은 저장 트랜잭션의 커넥션을 돌려주기 전에 돌아 커넥션 두 개를 쥔다(LLD-0160).
 */
@Service
@RequiredArgsConstructor
public class HeartRateEmergencyNotificationService {

    private final DecisionRecordRepository decisionRecordRepository;
    private final IncidentService incidentService;
    private final IncidentEscalation incidentEscalation;
    private final SensorProperties sensorProperties;
    private final MemberRepository memberRepository;
    private final HeartRateEmergencyRepository heartRateEmergencyRepository;

    /**
     * 회원 행 잠금을 이 트랜잭션의 첫 쿼리로 둔다(LLD-0103). 잠금 전에 판정 기록을 일반 SELECT로 읽으면 MySQL
     * REPEATABLE READ 스냅샷이 그 시점에 고정돼, 같은 시니어의 동시 위급이 잠금을 기다린 뒤에도 앞 트랜잭션이
     * 방금 연 사건을 보지 못하고 사건을 하나 더 연다.
     *
     * @return 이 호출이 사건을 열거나 붙였으면 true, 이미 처리된 위급이라 아무것도 하지 않았으면 false
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @Timed("heart.emergency.notification")
    public boolean handleHeartRateEmergency(HeartRateEmergencyEvent event) {
        memberRepository.findByIdForUpdate(event.memberId())
                .orElseThrow(() -> new BusinessException(ErrorCode.MEMBER_NOT_FOUND));
        // 처리 시각을 사건과 같은 트랜잭션에서 채워 정상 경로와 복구 스케줄러 중 한 번만 연다(LLD-0242 5.1).
        if (event.measuredAt() != null && heartRateEmergencyRepository.markIncidentProcessed(
                event.memberId(), event.measuredAt(), LocalDateTime.now()) == 0) {
            return false;
        }
        Incident incident;
        if (event.decisionId() == null) {
            incident = incidentService.openForAlert(event.memberId(), IncidentKind.HR_ANOMALY);
        } else {
            DecisionRecord decision = decisionRecordRepository.findByDecisionId(event.decisionId())
                    .orElseThrow(() -> new IllegalStateException("위급 판정 기록을 찾을 수 없습니다."));
            incident = incidentService.openForAlert(decision, IncidentKind.HR_ANOMALY);
        }
        if (sensorProperties.incident().selfCheckFirst() || incident.getInitialAlertSentAtMs() != null) {
            return true;
        }
        incidentEscalation.sendImmediately(incident, System.currentTimeMillis());
        return true;
    }
}

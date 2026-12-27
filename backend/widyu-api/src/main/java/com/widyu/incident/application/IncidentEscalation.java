package com.widyu.incident.application;

import com.widyu.fcm.NotificationType;
import com.widyu.fcm.application.FcmOutboxService;
import com.widyu.fcm.dto.FcmSendDto;
import com.widyu.fcm.dto.NotificationCopy;
import com.widyu.global.entity.Status;
import com.widyu.global.properties.SensorProperties;
import com.widyu.incident.Incident;
import com.widyu.incident.IncidentKind;
import com.widyu.incident.IncidentState;
import com.widyu.incident.repository.IncidentGuardianResponseRepository;
import com.widyu.incident.repository.IncidentRepository;
import com.widyu.member.FamilyMembership;
import com.widyu.member.Member;
import com.widyu.member.repository.FamilyMembershipRepository;
import com.widyu.member.repository.MemberRepository;
import com.widyu.member.repository.SeniorProfileRepository;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 사건별 조건부 갱신과 INITIAL_ALERT enqueue를 원자적으로 수행한다. */
@Service
@Slf4j
@RequiredArgsConstructor
public class IncidentEscalation {

    private final IncidentRepository incidentRepository;
    private final IncidentGuardianResponseRepository guardianResponses;
    private final SensorProperties sensorProperties;
    private final FcmOutboxService outboxService;
    private final MemberRepository memberRepository;
    private final FamilyMembershipRepository familyMembershipRepository;
    private final SeniorProfileRepository seniorProfileRepository;

    /** 플래그 OFF에서 사건을 연 트랜잭션에 합류해 최초 알림을 즉시 예약한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void sendImmediately(Incident incident, long nowMs) {
        if (incident.getInitialAlertSentAtMs() != null) {
            return;
        }
        enqueueInitialAlert(incident);
        incident.markInitialAlertSent(nowMs);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean escalateIfDue(Long id, long nowMs) {
        // 플래그 OFF에서 이미 알림을 보냈어도 무응답 상태 전환은 계속 필요하다.
        incidentRepository.escalateTimedOutIfDue(id, nowMs);
        if (incidentRepository.claimInitialAlertIfDue(id, nowMs) == 0) {
            return false;
        }
        Incident incident = incidentRepository.findById(id).orElseThrow();
        enqueueInitialAlert(incident);
        return true;
    }

    /** 사건 행 잠금으로 보호자 멈춤과 ② 게이트의 커밋 순서를 정한다. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean sendSecondAlertIfDue(Long id) {
        Incident incident = incidentRepository.findByIdForUpdate(id).orElse(null);
        long nowMs = System.currentTimeMillis();
        if (incident == null || incident.getSecondAlertDueAtMs() == null
                || incident.getSecondAlertDueAtMs() > nowMs
                || incident.getSecondAlertSentAtMs() != null
                || incident.getSecondAlertCancelledAtMs() != null) {
            return false;
        }
        long windowMs = sensorProperties.incident().situationWindowMin() * 60_000L;
        boolean supportedKind = incident.getKind() == IncidentKind.HR_ANOMALY
                || incident.getKind() == IncidentKind.SELF_HELP_REQUEST
                || incident.getKind() == IncidentKind.FALL_SUSPECTED;
        // 시간 창은 감지가 이어지는 심박만이다. 넘어짐은 도움 요청처럼 창이 없다. 넘어짐 마감이 화면 수신으로
        // 늦어지면 2차가 연 뒤 5분을 넘을 수 있어 창을 걸면 2차가 사라진다(LLD-0223 5.3).
        boolean expiredHeart = incident.getKind() == IncidentKind.HR_ANOMALY
                && incident.lastDetectedAtOrOpenedAt() + windowMs <= nowMs;
        if (!supportedKind
                || incident.getSituationEndedAtMs() != null
                || (incident.getState() != IncidentState.OPEN
                    && incident.getState() != IncidentState.CHECKING
                    && incident.getState() != IncidentState.ESCALATED)
                || expiredHeart
                || guardianResponses.existsByIncidentId(id)) {
            incidentRepository.closeSecondAlertIfPending(id, nowMs);
            return false;
        }
        if (incidentRepository.claimSecondAlertIfDue(id, nowMs) == 0) {
            return false;
        }
        // 게이트와 같은 트랜잭션의 잠금 안에서 마지막으로 수신자와 멈춤을 확인한다.
        if (guardianResponses.existsByIncidentId(id)) {
            throw new IllegalStateException("② 게이트 이후 멈춤 기록이 바뀌었습니다.");
        }
        Member senior = memberRepository.findById(incident.getMemberId())
                .orElseThrow(() -> new IllegalStateException("사건 회원을 찾을 수 없습니다."));
        Long familyId = seniorProfileRepository.findFamilyIdByMemberId(incident.getMemberId()).orElse(null);
        if (familyId == null) {
            log.warn("보호자 2차 안전 알림 수신자 없음: incidentRef={}", incident.getIncidentRef());
            return true;
        }
        FcmSendDto notification = notificationFor(incident, senior, "SECOND_ALERT");
        int recipients = 0;
        for (FamilyMembership membership : familyMembershipRepository.findAllByFamilyIdWithGuardian(familyId)) {
            if (membership.getGuardian().getStatus() != Status.ACTIVE) {
                continue;
            }
            outboxService.enqueue(membership.getGuardian().getId(), notification);
            recipients++;
        }
        if (recipients == 0) {
            log.warn("보호자 2차 안전 알림 수신자 없음: incidentRef={}", incident.getIncidentRef());
        }
        return true;
    }

    /** 심박 S04, 워치 도움 요청 K01, 넘어짐 S04-FALL이 방장 선택을 공유한다. */
    void enqueueInitialAlert(Incident incident) {
        if (incident.getKind() != IncidentKind.HR_ANOMALY
                && incident.getKind() != IncidentKind.SELF_HELP_REQUEST
                && incident.getKind() != IncidentKind.FALL_SUSPECTED) {
            throw new IllegalArgumentException("최초 보호자 알림을 지원하지 않는 사건 종류입니다.");
        }
        Member senior = memberRepository.findById(incident.getMemberId())
                .orElseThrow(() -> new IllegalStateException("사건 회원을 찾을 수 없습니다."));
        Long familyId = seniorProfileRepository.findFamilyIdByMemberId(incident.getMemberId()).orElse(null);
        if (familyId == null) {
            log.warn("보호자 최초 안전 알림 수신자 없음: incidentRef={}", incident.getIncidentRef());
            return;
        }
        List<FamilyMembership> memberships = familyMembershipRepository.findAllByFamilyIdWithGuardian(familyId);
        FcmSendDto notification = notificationFor(incident, senior, "INITIAL_ALERT");
        FamilyMembership leader = null;
        int activeLeaders = 0;
        for (FamilyMembership membership : memberships) {
            if (!membership.isLeader() || membership.getGuardian().getStatus() != Status.ACTIVE) {
                continue;
            }
            activeLeaders++;
            if (leader == null || membership.getId() < leader.getId()) {
                leader = membership;
            }
        }
        if (leader == null) {
            log.warn("보호자 최초 안전 알림 수신자 없음: incidentRef={}", incident.getIncidentRef());
            return;
        }
        if (activeLeaders > 1) {
            log.warn("보호자 최초 안전 알림 복수 방장: incidentRef={}, familyId={}",
                    incident.getIncidentRef(), familyId);
        }
        outboxService.enqueue(leader.getGuardian().getId(), notification);
        log.info("보호자 최초 안전 알림 enqueue: incidentRef={}, recipients=1", incident.getIncidentRef());
    }

    private FcmSendDto notificationFor(Incident incident, Member senior, String stage) {
        NotificationType type = NotificationType.HEART_RATE_EMERGENCY;
        String copyCode = "S04";
        // 2차는 「아직 보호자 대응이 확인되지 않았어요」로 1차와 구분한다. eventId는 1차와 같다.
        if ("SECOND_ALERT".equals(stage)) {
            copyCode = "S06";
        }
        if (incident.getKind() == IncidentKind.SELF_HELP_REQUEST) {
            type = NotificationType.SELF_HELP_REQUESTED;
            copyCode = "K01";
        }
        // 넘어짐은 심박과 문구, 앱 화면이 다르고 저하 경로 중복 차단(HEART_RATE_EMERGENCY 전용)에 걸리면 안 된다(LLD-0223 3.1).
        if (incident.getKind() == IncidentKind.FALL_SUSPECTED) {
            type = NotificationType.FALL_EMERGENCY;
            copyCode = "S04-FALL";
            if ("SECOND_ALERT".equals(stage)) {
                copyCode = "S06-FALL";
            }
        }
        NotificationCopy copy = NotificationCopy.of(type, copyCode, Map.of("시니어 이름", senior.getName()));
        // 앱 위급 화면이 누구의 위급인지 보여 주도록 이름을 싣는다. 전화번호는 싣지 않는다(#1099).
        HashMap<String, String> data = new HashMap<>();
        data.put("deliveryStage", stage);
        data.put("safetyEventId", incident.getIncidentRef());
        data.put("seniorName", senior.getName());
        if (incident.getDecisionId() != null) {
            data.put("decisionId", incident.getDecisionId());
        }
        return FcmSendDto.builder()
                .title(copy.title()).content(copy.body()).notificationType(type)
                .eventId(incident.getIncidentRef()).seniorId(incident.getMemberId())
                .entityId(incident.getIncidentRef()).relatedMemberId(incident.getMemberId())
                .image(senior.getProfileImage()).decisionId(incident.getDecisionId())
                .data(Map.copyOf(data)).emergency(true).build();
    }
}

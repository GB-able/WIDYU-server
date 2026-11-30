package com.widyu.incident.application;

import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.heart.HeartRateEmergency;
import com.widyu.heart.HeartRateEvent;
import com.widyu.heart.HeartRateStatus;
import com.widyu.heart.application.HeartRatePersistenceService;
import com.widyu.heart.repository.HeartRateEmergencyRepository;
import com.widyu.heart.repository.HeartRateEventRepository;
import com.widyu.incident.Incident;
import com.widyu.incident.IncidentKind;
import com.widyu.incident.IncidentState;
import com.widyu.incident.dto.request.DevHeartEmergencyRequest;
import com.widyu.incident.dto.response.IncidentResponse;
import com.widyu.incident.repository.IncidentRepository;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.member.application.FamilyAccessService;
import com.widyu.member.repository.MemberRepository;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 프론트 테스트용 심박 위급 강제 발생(개발·로컬 전용). 사건·알림은 실제 단건 심박 위급 경로를 그대로 쓴다.
 * 보호자 앱의 최근 위급 조회와 그래프가 반응하도록 실제 위급과 같은 모양의 심박 기록도 남긴다(LLD-0199).
 */
@Slf4j
@Service
@Profile({"local", "dev"})
@RequiredArgsConstructor
public class DevIncidentService {

    private static final List<IncidentState> OPEN_STATES = List.of(IncidentState.CHECKING, IncidentState.ESCALATED);
    /** 빈맥 시험값. 실제 위급 판정에 해당하는 값이다. */
    private static final int TEST_HEART_RATE = 140;
    /** 그래프에 찍을 1초 간격 위급 샘플 수. 마지막 샘플 시각에 위급 기록 한 행을 남긴다. */
    private static final int TEST_SAMPLE_COUNT = 3;

    private final IncidentService incidentService;
    private final IncidentRepository incidentRepository;
    private final MemberRepository memberRepository;
    private final FamilyAccessService familyAccessService;
    private final PlatformTransactionManager transactionManager;
    private final HeartRateEventRepository heartRateEventRepository;
    private final HeartRateEmergencyRepository heartRateEmergencyRepository;
    private final HeartRatePersistenceService heartRatePersistenceService;

    /**
     * 호출자 확인은 트랜잭션 밖에서 먼저 한다. 같은 트랜잭션에서 잠금 전에 일반 SELECT를 하면 REPEATABLE READ
     * 스냅샷이 그 시점에 고정돼, 잠금을 기다린 뒤에도 동시 요청이 방금 만든 사건을 보지 못한다.
     */
    public IncidentResponse triggerHeartEmergency(Long callerId, DevHeartEmergencyRequest request) {
        Long seniorId = resolveSenior(callerId, request);
        // DATETIME 반올림으로 미래 시각이 저장되지 않게 초 단위로 자른다.
        LocalDateTime measuredAt = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        Incident opened = new TransactionTemplate(transactionManager)
                .execute(status -> reopenHeartEmergency(seniorId, measuredAt));
        // 실제 단건 경로처럼 커밋 뒤 최신값을 쓴다. 더 늦은 실제 측정이 있으면 덮지 않고, 실패해도 예외가 없다(LLD-0102).
        heartRatePersistenceService.updateLatestResult(
                seniorId, HeartRateStatus.EMERGENCY, TEST_HEART_RATE, measuredAt);
        log.info("개발용 심박 위급 발생: callerId={}, seniorId={}, incidentRef={}",
                callerId, seniorId, opened.getIncidentRef());
        return IncidentResponse.from(opened);
    }

    private Incident reopenHeartEmergency(Long seniorId, LocalDateTime measuredAt) {
        // 잠금을 트랜잭션의 첫 쿼리로 둔다. 동시 호출은 여기서 줄을 서고, 뒤 요청은 앞 요청이 만든 사건을 보고 끝낸다.
        Member senior = memberRepository.findByIdForUpdate(seniorId)
                .orElseThrow(() -> new BusinessException(ErrorCode.MEMBER_NOT_FOUND));
        // 실제 경로는 5분 안 재감지를 같은 사건에 붙여 새 푸시가 없다. 테스트마다 새 사건이 열리도록 먼저 끝낸다.
        incidentRepository
                .findFirstByMemberIdAndKindAndStateInAndSituationEndedAtMsIsNullOrderByOpenedAtMsDesc(
                        seniorId, IncidentKind.HR_ANOMALY, OPEN_STATES)
                .ifPresent(open -> open.endSituation(System.currentTimeMillis()));
        incidentRepository.flush();
        recordEmergencySamples(senior, measuredAt);
        return incidentService.openForAlert(seniorId, IncidentKind.HR_ANOMALY);
    }

    /**
     * 실제 경로와 같은 팩토리로 심박 샘플과 위급 기록을 남긴다. 보호자 위급 푸시를 내는 저장 뒤 알림 단계는 부르지 않는다.
     * 같은 시각에 실제 샘플이 있으면 그 샘플을 두고 건너뛴다({@code (member_id, measured_at)} UK).
     */
    private void recordEmergencySamples(Member senior, LocalDateTime measuredAt) {
        for (int offset = TEST_SAMPLE_COUNT - 1; offset >= 0; offset--) {
            LocalDateTime sampledAt = measuredAt.minusSeconds(offset);
            if (!heartRateEventRepository.existsByMemberIdAndMeasuredAt(senior.getId(), sampledAt)) {
                heartRateEventRepository.save(HeartRateEvent.of(
                        senior, TEST_HEART_RATE, sampledAt, HeartRateStatus.EMERGENCY, null, null));
            }
        }
        if (!heartRateEmergencyRepository.existsByMemberIdAndMeasuredAt(senior.getId(), measuredAt)) {
            heartRateEmergencyRepository.save(HeartRateEmergency.of(senior, TEST_HEART_RATE, measuredAt, null));
        }
    }

    private Long resolveSenior(Long callerId, DevHeartEmergencyRequest request) {
        Member caller = memberRepository.findById(callerId)
                .orElseThrow(() -> new BusinessException(ErrorCode.MEMBER_NOT_FOUND));
        if (caller.getType() == MemberType.SENIOR) {
            return callerId;
        }
        if (request == null || request.seniorId() == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "보호자는 seniorId를 지정해야 합니다.");
        }
        familyAccessService.verifyActiveFamilyAccess(callerId, request.seniorId());
        return request.seniorId();
    }
}

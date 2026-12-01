package com.widyu.goal.medicineschedule.application;

import com.widyu.global.entity.Status;
import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.fcm.event.goal.dto.GoalAchievedEvent;
import com.widyu.goal.medicineschedule.dto.response.MedicationProofResponse;
import com.widyu.goal.medicineschedule.dto.response.MedicationStatus;
import com.widyu.goal.medicineschedule.repository.MedicationProofRepository;
import com.widyu.goal.medicineschedule.repository.MedicineScheduleRepository;
import com.widyu.member.Member;
import com.widyu.member.SeniorProfile;
import com.widyu.member.application.SeniorProfileService;
import com.widyu.member.repository.MemberRepository;
import com.widyu.member.repository.PointHistoryRepository;
import com.widyu.medicine.MedicationProof;
import com.widyu.medicine.MedicineSchedule;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class MedicationProofTransactionService {

    private static final int ALLOWED_TIME_WINDOW_MINUTES = MedicationStatus.ALLOWED_WINDOW_MINUTES;
    private static final String POINT_DESCRIPTION = "약 복용 인증";
    private static final String POINT_OPERATION_KEY_PREFIX = "MEDICATION_PROOF:";
    private static final String BONUS_OPERATION_KEY_PREFIX = "MEDICATION_BONUS:";

    private final MedicationProofRepository medicationProofRepository;
    private final MedicineScheduleRepository medicineScheduleRepository;
    private final MemberRepository memberRepository;
    private final PointHistoryRepository pointHistoryRepository;
    private final SeniorProfileService seniorProfileService;
    private final ApplicationEventPublisher eventPublisher;

    public void validateBeforeUpload(Long memberId, Long scheduleId) {
        validateBeforeUpload(memberId, scheduleId, Clock.systemDefaultZone());
    }

    // 테스트가 시각을 고정할 수 있게 Clock을 받는다. 트랜잭션은 위 public 메서드가 연다.
    void validateBeforeUpload(Long memberId, Long scheduleId, Clock clock) {
        Member currentMember = memberRepository.findById(memberId)
                .orElseThrow(() -> new BusinessException(ErrorCode.BAD_REQUEST,
                        "존재하지 않는 사용자입니다."));
        MedicineSchedule schedule = medicineScheduleRepository
                .findByIdAndStatusWithDetails(scheduleId, Status.ACTIVE)
                .orElseThrow(() -> new BusinessException(ErrorCode.BAD_REQUEST,
                        "존재하지 않는 약 복용 스케줄입니다."));

        validateScheduleOwner(schedule, currentMember);
        LocalDate doseDate = resolveDoseDate(schedule, LocalDateTime.now(clock));
        validateNotVerified(schedule, doseDate);
    }

    @Transactional
    public MedicationProofResponse verifyMedication(Long memberId, Long scheduleId, List<String> imageUrls) {
        return verifyMedication(memberId, scheduleId, imageUrls, Clock.systemDefaultZone());
    }

    // 테스트가 시각을 고정할 수 있게 Clock을 받는다. 트랜잭션은 위 public 메서드가 연다.
    MedicationProofResponse verifyMedication(Long memberId, Long scheduleId, List<String> imageUrls, Clock clock) {
        Member currentMember = memberRepository.findByIdForUpdate(memberId)
                .orElseThrow(() -> new BusinessException(ErrorCode.BAD_REQUEST,
                        "존재하지 않는 사용자입니다."));
        MedicineSchedule schedule = medicineScheduleRepository
                .findByIdAndStatusWithDetails(scheduleId, Status.ACTIVE)
                .orElseThrow(() -> new BusinessException(ErrorCode.BAD_REQUEST,
                        "존재하지 않는 약 복용 스케줄입니다."));

        validateScheduleOwner(schedule, currentMember);
        // 회원 잠금을 얻은 뒤의 시각으로 검증한다. 잠금을 기다리는 동안 인증 창이 닫힐 수 있다.
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate doseDate = resolveDoseDate(schedule, now);
        validateNotVerified(schedule, doseDate);

        MedicationProof proof = MedicationProof.create(schedule, currentMember, imageUrls, now, doseDate);
        saveProof(proof, scheduleId);
        currentMember.incrementMedicationAlarmRevision();

        // 즉시 적립의 하루 완료 판정도 복용 기준일로 센다(자정 넘어 인증한 어제 분은 어제 몫).
        long proofCount = medicationProofRepository.countByMemberAndVerifiedDate(currentMember, doseDate);
        long totalSchedules = medicineScheduleRepository.countEffectiveByMemberAndDate(
                currentMember, Status.ACTIVE, doseDate);
        // 당일 일정이 늘면 일정을 다시 모두 채울 수 있다. 보너스는 날짜별 한 번이라 그날 보너스 이력이 있으면 주지 않는다(#940)
        String bonusKey = bonusOperationKey(currentMember, doseDate);
        boolean grantsBonus = MedicationPointPolicy.completesDay(proofCount, totalSchedules)
                && !bonusAlreadyGranted(currentMember, doseDate, bonusKey);
        long earnedPoints = MedicationPointPolicy.calculateEarnedPoints(grantsBonus);
        rewardPoints(currentMember, proof, earnedPoints, grantsBonus, bonusKey);
        log.info("약 복용 인증 완료: scheduleId={}, memberId={}, verifiedAt={}, doseDate={}, earnedPoints={}",
                scheduleId, currentMember.getId(), now, doseDate, earnedPoints);
        return MedicationProofResponse.of(currentPoints(currentMember), earnedPoints);
    }

    private void validateScheduleOwner(MedicineSchedule schedule, Member member) {
        if (!schedule.getMember().getId().equals(member.getId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "해당 스케줄에 접근할 권한이 없습니다.");
        }
    }

    /**
     * 복용 기준일: now가 알람 ±30분 안에 드는 알람의 날짜(어제·오늘·내일 중, LLD-0101).
     * 23:45 알람을 00:05에 인증하면 어제, 00:10 알람을 23:50에 인증하면 내일이다.
     * 창(60분)이 하루보다 훨씬 짧아 맞는 날짜는 많아야 하나다.
     */
    private LocalDate resolveDoseDate(MedicineSchedule schedule, LocalDateTime now) {
        for (int dayOffset = -1; dayOffset <= 1; dayOffset++) {
            LocalDate date = now.toLocalDate().plusDays(dayOffset);
            if (isWithinWindow(date.atTime(schedule.getAlarmTime()), now)) {
                validateEffectiveOn(schedule, date);
                return date;
            }
        }
        throw new BusinessException(ErrorCode.BAD_REQUEST,
                String.format("약 복용 인증은 알람 시간 전후 %d분 이내에만 가능합니다.", ALLOWED_TIME_WINDOW_MINUTES));
    }

    private boolean isWithinWindow(LocalDateTime alarmAt, LocalDateTime now) {
        return !now.isBefore(alarmAt.minusMinutes(ALLOWED_TIME_WINDOW_MINUTES))
                && !now.isAfter(alarmAt.plusMinutes(ALLOWED_TIME_WINDOW_MINUTES));
    }

    private void validateEffectiveOn(MedicineSchedule schedule, LocalDate doseDate) {
        if (!schedule.isEffectiveOn(doseDate)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "오늘 유효하지 않은 약 복용 스케줄입니다.");
        }
    }

    private void validateNotVerified(MedicineSchedule schedule, LocalDate doseDate) {
        if (medicationProofRepository.existsByMedicineScheduleAndVerifiedDate(schedule, doseDate)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "오늘은 이미 해당 약 복용을 인증했습니다.");
        }
    }

    private void saveProof(MedicationProof proof, Long scheduleId) {
        try {
            medicationProofRepository.saveAndFlush(proof);
        } catch (DataIntegrityViolationException exception) {
            log.warn("약 복용 인증 중복 저장 감지: scheduleId={}", scheduleId);
            throw new BusinessException(ErrorCode.BAD_REQUEST, "오늘은 이미 해당 약 복용을 인증했습니다.");
        }
    }

    /**
     * 인증 즉시 적립. 낙관적 락 충돌 시 재시도하지 않는다.
     * 호출 대상 포인트 서비스의 {@code @RetryOnPointConflict}는 이 트랜잭션 안에 참여하므로 동작하지 않는다.
     * 이 트랜잭션 밖에서 이미 S3 업로드가 끝나 재실행이 불가하므로 롤백 후 409로 응답한다(LLD-0003 §8).
     */
    private void rewardPoints(Member member, MedicationProof proof, long earnedPoints, boolean grantsBonus,
                              String bonusKey) {
        if (member.getSeniorProfile() == null) {
            log.warn("시니어 프로필이 없어 복약 인증 포인트를 적립하지 않습니다: memberId={}", member.getId());
            return;
        }
        // 보너스를 더한 적립은 날짜별 보너스 키로 남긴다. operation_key 유일 제약이 하루 두 번째 보너스를 막는다
        if (grantsBonus) {
            seniorProfileService.addGoalRewardPoints(member.getId(), earnedPoints, POINT_DESCRIPTION, bonusKey);
            eventPublisher.publishEvent(GoalAchievedEvent.forMedicationDay(
                    member.getId(), proof.getId(), earnedPoints));
            return;
        }
        seniorProfileService.addPointsToMember(member.getId(), earnedPoints, POINT_DESCRIPTION,
                POINT_OPERATION_KEY_PREFIX + proof.getId());
    }

    private boolean bonusAlreadyGranted(Member member, LocalDate doseDate, String bonusKey) {
        if (pointHistoryRepository.existsByOperationKey(bonusKey)) {
            return true;
        }
        // 날짜별 보너스 키 이전(#940)에 받은 보너스는 그 인증의 키에 10p보다 큰 금액으로 남아 있다.
        // ponytail: 배포 당일 이전 이력만을 위한 확인이다. 옛 키 보너스 행이 쌓일 일이 없어지면 지운다
        List<String> proofKeys = medicationProofRepository
                .findByMemberIdAndDateRange(member.getId(), doseDate, doseDate).stream()
                .map(proof -> POINT_OPERATION_KEY_PREFIX + proof.getId())
                .toList();
        return pointHistoryRepository.existsByOperationKeyInAndAmountGreaterThan(
                proofKeys, MedicationPointPolicy.POINTS_PER_MEDICATION);
    }

    private String bonusOperationKey(Member member, LocalDate doseDate) {
        return BONUS_OPERATION_KEY_PREFIX + member.getId() + ":" + doseDate;
    }

    private long currentPoints(Member member) {
        SeniorProfile seniorProfile = member.getSeniorProfile();
        if (seniorProfile == null) {
            return 0L;
        }
        return Objects.requireNonNullElse(seniorProfile.getPoints(), 0L);
    }
}

package com.widyu.goal.medicineschedule.application;

/**
 * 의약품 복용 포인트 계산 규칙.
 * 인증 즉시 적립(MedicationProofTransactionService)이 쓰는 금액 기준을 여기 한 곳에 둔다.
 * 인증 1회당 10p, 그날 유효한 일정을 모두 채운 인증에 보너스 20p를 더한다.
 * 보너스를 그날 이미 받았는지는 포인트 이력의 날짜별 보너스 키로 서비스가 판정한다(LLD-0038 §11).
 */
public final class MedicationPointPolicy {

    private static final long POINTS_PER_MEDICATION = 10L;
    private static final long BONUS_POINTS_FOR_COMPLETION = 20L;

    private MedicationPointPolicy() {
    }

    /** 이번 인증으로 그날 유효한 일정을 모두 채웠는지. proofCount는 이번 인증을 저장한 뒤의 그날 인증 수다. */
    public static boolean completesDay(long proofCount, long totalSchedules) {
        return totalSchedules > 0 && proofCount == totalSchedules;
    }

    /** 이번 인증 한 건으로 적립할 포인트. */
    public static long calculateEarnedPoints(boolean grantsBonus) {
        if (grantsBonus) {
            return POINTS_PER_MEDICATION + BONUS_POINTS_FOR_COMPLETION;
        }
        return POINTS_PER_MEDICATION;
    }
}

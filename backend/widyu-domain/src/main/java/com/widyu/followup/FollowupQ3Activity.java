package com.widyu.followup;

/** 심박 설문 HR_V2의 3번 「그때 무엇을 하고 계셨나요?」. 하나만 고른다. 옛 판본의 {@link FollowupQ3}과 다른 칸에 저장한다. */
public enum FollowupQ3Activity {
    /** 가만히 쉬고 있었어요 */
    RESTING,
    /** 자고 있었어요 */
    SLEEPING,
    /** 걷고 있었어요 */
    WALKING,
    /** 운동이나 집안일을 하고 있었어요 */
    EXERCISE_OR_HOUSEWORK,
    /** 차나 버스를 타고 있었어요 */
    IN_VEHICLE,
    /** 기억나지 않아요 */
    DONT_KNOW
}

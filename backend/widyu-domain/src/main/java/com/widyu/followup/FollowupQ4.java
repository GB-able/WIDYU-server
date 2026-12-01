package com.widyu.followup;

import com.fasterxml.jackson.annotation.JsonCreator;

/** 심박 설문 HR_V2의 4번 「기억나는 일이 있나요?」. 2개까지 고르고 NOTHING_SPECIAL, DONT_KNOW는 혼자만 고른다. */
public enum FollowupQ4 {
    /** 어지러웠어요 */
    DIZZINESS,
    /** 넘어졌지만 혼자 일어났어요 */
    FELL_AND_ROSE_ALONE,
    /** 시계가 헐거웠어요 */
    LOOSE_WATCH,
    /** 앉거나 일어났어요 */
    POSTURE_CHANGE,
    /** 특별한 일은 없었어요 */
    NOTHING_SPECIAL,
    /** 기억나지 않아요 */
    DONT_KNOW,
    /** 기타. 자유 입력 없이 값만 받는다(옛 3번 OTHER와 같다) */
    OTHER;

    /** 요청 값은 이름만 받는다. Jackson 기본 동작은 숫자나 "0" 같은 순서 번호도 받아 엉뚱한 답으로 저장한다. */
    @JsonCreator
    public static FollowupQ4 from(String name) {
        return valueOf(name);
    }
}

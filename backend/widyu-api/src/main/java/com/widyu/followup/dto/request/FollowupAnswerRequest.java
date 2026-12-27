package com.widyu.followup.dto.request;

import com.widyu.followup.FollowupQ1;
import com.widyu.followup.FollowupQ2;
import com.widyu.followup.FollowupQ3;
import com.widyu.followup.FollowupQ3Activity;
import com.widyu.followup.FollowupQ4;
import java.util.List;

/**
 * 후속 질문 답. {@code q3}는 옛 판본(HR_V1, FALL_V1) 전용이고, {@code q3Activity}와 {@code q4}는 심박 HR_V2 전용이다.
 * 카드 판본에 맞지 않는 칸을 채우면 400이다.
 */
public record FollowupAnswerRequest(String questionSetVersion, FollowupQ1 q1, FollowupQ2 q2,
        List<FollowupQ3> q3, FollowupQ3Activity q3Activity, List<FollowupQ4> q4, Long deviceSubmittedAtMs) {}

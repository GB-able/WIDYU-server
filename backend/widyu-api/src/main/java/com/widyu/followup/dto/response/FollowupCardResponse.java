package com.widyu.followup.dto.response;

import com.widyu.followup.FollowupCard;
import com.widyu.followup.FollowupQ1;
import com.widyu.followup.FollowupQ2;
import com.widyu.followup.FollowupQ3;
import com.widyu.followup.FollowupQ3Activity;
import com.widyu.followup.FollowupQ4;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 후속 질문 카드. 3번 선택지는 판본에 따라 다르다. 옛 판본은 {@link FollowupQ3}(2개까지), 심박 HR_V2는
 * {@link FollowupQ3Activity}(하나)다. 4번은 HR_V2에만 있고 옛 판본은 {@code q4Question=null}, 빈 선택지다.
 * {@code closeAllowed}는 어르신이 설문을 닫을 수 있는지다(서버 설정 {@code sensor.followup.close-allowed}).
 */
public record FollowupCardResponse(Long id, String incidentRef, String questionSetVersion,
        long eventAtMs, long issuedAtMs, long expiresAtMs, String state, String introduction, String q1Question,
        String q2Question, String q3Question, String q4Question, List<FollowupQ1> q1Options,
        List<FollowupQ2> q2Options, List<String> q3Options, List<String> q4Options, boolean closeAllowed) {
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("a h:mm", Locale.KOREAN)
            .withZone(ZoneId.of("Asia/Seoul"));

    public static FollowupCardResponse of(FollowupCard card, boolean closeAllowed) {
        String q1Question = "그때 몸의 불편함을 느끼셨나요?";
        if (card.getQuestionSetVersion().equals("FALL_V1")) {
            q1Question = "그때 실제로 넘어지셨나요?";
        }
        String q3Question = "기억나는 상황이 있나요?";
        String q4Question = null;
        List<String> q3Options = names(FollowupQ3.values());
        List<String> q4Options = List.of();
        if (card.getQuestionSetVersion().equals("HR_V2")) {
            q3Question = "그때 무엇을 하고 계셨나요?";
            q4Question = "기억나는 일이 있나요?";
            q3Options = names(FollowupQ3Activity.values());
            q4Options = names(FollowupQ4.values());
        }
        return new FollowupCardResponse(card.getId(), card.getIncidentRef(), card.getQuestionSetVersion(),
                card.getEventAtMs(), card.getIssuedAtMs(), card.getExpiresAtMs(), card.getState().name(),
                "아까 " + TIME_FORMAT.format(Instant.ofEpochMilli(card.getEventAtMs()))
                        + " 상황을 알려주세요. 기억나지 않거나 답하고 싶지 않으셔도 괜찮아요.",
                q1Question, "그때 다른 사람의 도움이 필요했나요?", q3Question, q4Question,
                List.of(FollowupQ1.values()), List.of(FollowupQ2.values()), q3Options, q4Options, closeAllowed);
    }

    private static List<String> names(Enum<?>[] values) {
        return Arrays.stream(values).map(Enum::name).toList();
    }
}

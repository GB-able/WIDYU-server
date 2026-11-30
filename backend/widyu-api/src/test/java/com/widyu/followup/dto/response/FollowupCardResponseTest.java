package com.widyu.followup.dto.response;

import static org.assertj.core.api.Assertions.assertThat;

import com.widyu.followup.FollowupCard;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class FollowupCardResponseTest {

    @Test
    @DisplayName("새 심박 판본 카드를 내려주면 바뀐 3번, 새 4번 문구와 선택지, 닫기 허용 값을 싣는다")
    void 새_심박_판본_카드는_바뀐_3번과_새_4번을_싣는다() {
        // given
        FollowupCard card = FollowupCard.issue("inc-hr-v2", 1L, "HR_V2", 1L, 1_000L);

        // when
        FollowupCardResponse response = FollowupCardResponse.of(card, false);

        // then
        assertThat(response.q3Question()).isEqualTo("그때 무엇을 하고 계셨나요?");
        assertThat(response.q4Question()).isEqualTo("기억나는 일이 있나요?");
        assertThat(response.q3Options()).containsExactly(
                "RESTING", "SLEEPING", "WALKING", "EXERCISE_OR_HOUSEWORK", "IN_VEHICLE", "DONT_KNOW");
        assertThat(response.q4Options()).containsExactly("DIZZINESS", "FELL_AND_ROSE_ALONE", "LOOSE_WATCH",
                "POSTURE_CHANGE", "NOTHING_SPECIAL", "DONT_KNOW", "OTHER");
        assertThat(response.closeAllowed()).isFalse();
    }

    @Test
    @DisplayName("옛 판본 카드를 내려주면 옛 3번 문구와 선택지를 싣고 4번은 비운다")
    void 옛_판본_카드는_옛_3번을_싣고_4번을_비운다() {
        // given
        FollowupCard card = FollowupCard.issue("inc-hr-v1", 1L, "HR_V1", 1L, 1_000L);

        // when
        FollowupCardResponse response = FollowupCardResponse.of(card, true);

        // then
        assertThat(response.q3Question()).isEqualTo("기억나는 상황이 있나요?");
        assertThat(response.q3Options()).containsExactly("EXERCISE", "POSTURE_CHANGE", "LOOSE_WATCH",
                "DIZZINESS", "FELL_AND_ROSE_ALONE", "OTHER", "DONT_KNOW");
        assertThat(response.q4Question()).isNull();
        assertThat(response.q4Options()).isEmpty();
        assertThat(response.closeAllowed()).isTrue();
    }
}

package com.widyu.followup.dto.request;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.widyu.followup.FollowupQ3Activity;
import com.widyu.followup.FollowupQ4;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class FollowupAnswerRequestTest {

    @Test
    @DisplayName("새 3번, 4번을 이름으로 보내면 그 값으로 읽는다")
    void 새_3번_4번을_이름으로_보내면_그_값으로_읽는다() throws JsonProcessingException {
        // given
        String body = "{\"questionSetVersion\":\"HR_V2\",\"q3Activity\":\"WALKING\","
                + "\"q4\":[\"DIZZINESS\",\"OTHER\"],\"deviceSubmittedAtMs\":1}";

        // when
        FollowupAnswerRequest request = new ObjectMapper().readValue(body, FollowupAnswerRequest.class);

        // then
        assertThat(request.q3Activity()).isEqualTo(FollowupQ3Activity.WALKING);
        assertThat(request.q4()).containsExactly(FollowupQ4.DIZZINESS, FollowupQ4.OTHER);
    }

    @Test
    @DisplayName("새 3번을 순서 번호 문자열로 보내면 읽기 예외가 발생한다")
    void 새_3번을_순서_번호_문자열로_보내면_읽기_예외가_발생한다() {
        // given
        String body = "{\"questionSetVersion\":\"HR_V2\",\"q3Activity\":\"0\",\"deviceSubmittedAtMs\":1}";

        // when / then
        assertThatThrownBy(() -> new ObjectMapper().readValue(body, FollowupAnswerRequest.class))
                .isInstanceOf(JsonProcessingException.class);
    }

    @Test
    @DisplayName("새 4번을 숫자로 보내면 읽기 예외가 발생한다")
    void 새_4번을_숫자로_보내면_읽기_예외가_발생한다() {
        // given
        String body = "{\"questionSetVersion\":\"HR_V2\",\"q4\":[1],\"deviceSubmittedAtMs\":1}";

        // when / then
        assertThatThrownBy(() -> new ObjectMapper().readValue(body, FollowupAnswerRequest.class))
                .isInstanceOf(JsonProcessingException.class);
    }
}

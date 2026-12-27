package com.widyu.heart.application;

import static com.widyu.heart.application.Stage0Fixture.properties;
import static com.widyu.heart.application.Stage0Fixture.sensorProperties;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.widyu.global.config.RestClientConfig;
import com.widyu.global.properties.AiProperties;
import com.widyu.heart.application.Stage0Fixture.MutableClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.web.client.RestTemplate;

/**
 * 실제 판정 서버 컨테이너(AI 저장소 main)의 회원 삭제 입구에 요청 계약이 맞는지 확인한다(LLD-0225 7절 마지막 항목).
 *
 * <pre>
 * docker build -t widyu-ai-forget-local &lt;WIDYU-ai&gt;/HearRate_ver2
 * docker build -t widyu-stage0-forget-local &lt;WIDYU-ai&gt;/HearRate_ver3
 * docker run -d --name widyu-ai-forget-local -p 127.0.0.1:5002:5000 widyu-ai-forget-local
 * docker run -d --name widyu-stage0-forget-local -p 127.0.0.1:5003:5000 widyu-stage0-forget-local
 * AI_FORGET_TEST_VER2_URL=http://127.0.0.1:5002 AI_FORGET_TEST_VER3_URL=http://127.0.0.1:5003 \
 *   ./gradlew :backend:widyu-api:test --tests '*AiMemberForgetClientContainerTest'
 * </pre>
 */
@EnabledIfEnvironmentVariable(named = "AI_FORGET_TEST_VER2_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "AI_FORGET_TEST_VER3_URL", matches = ".+")
@Tag("stage0-ai")
@DisplayName("실제 판정 서버 컨테이너 회원 삭제 확인")
class AiMemberForgetClientContainerTest {

    @Test
    @DisplayName("없는 회원을 가명 사본 여부와 함께 지우라고 부르면 두 판정 서버 모두 삭제 응답을 준다")
    void 없는_회원을_지우라고_부르면_두_서버_모두_삭제_응답을_준다() {
        // given
        String ver2Url = System.getenv("AI_FORGET_TEST_VER2_URL");
        String ver3Url = System.getenv("AI_FORGET_TEST_VER3_URL");
        RestTemplate restTemplate = RestClientConfig.stage0RestTemplate(new RestTemplateBuilder(), 5_000, 10_000);
        ObjectMapper objectMapper = new ObjectMapper();
        Stage0SampleBuffer buffer = new Stage0SampleBuffer(properties(ver3Url), new SimpleMeterRegistry(),
                new MutableClock(System.currentTimeMillis()));
        Stage0Sender sender = new Stage0Sender(properties(ver3Url), buffer, restTemplate, objectMapper,
                new SimpleMeterRegistry(), sensorProperties(), new MutableClock(System.currentTimeMillis()));
        AiMemberForgetClient client = new AiMemberForgetClient(new AiProperties(new AiProperties.Server(ver2Url), false),
                properties(ver3Url), sender, buffer, restTemplate, objectMapper);
        long memberId = System.nanoTime();

        // when, then
        assertThat(client.forget(memberId, () -> Optional.of(false))).isEqualTo(AiMemberForgetClient.Result.DELETED);
        assertThat(client.forget(memberId, () -> Optional.of(true))).isEqualTo(AiMemberForgetClient.Result.DELETED);
    }
}

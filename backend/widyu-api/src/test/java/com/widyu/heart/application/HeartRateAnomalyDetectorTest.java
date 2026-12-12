package com.widyu.heart.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.times;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.global.properties.AiProperties;
import com.widyu.heart.HeartRateStatus;
import com.widyu.heart.application.HeartRateAnomalyDetector.DetectionResult;
import com.widyu.heart.dto.request.AiHeartBaseline;
import com.widyu.heart.dto.request.HeartRateMeasurement;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.SocketTimeoutException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpEntity;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

@ExtendWith(MockitoExtension.class)
@DisplayName("HeartRateAnomalyDetector 예외 처리 단위 테스트")
class HeartRateAnomalyDetectorTest {

    @Mock private RestTemplate aiRestTemplate;
    @Mock private HeartBaselineService heartBaselineService;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

    @Test
    @DisplayName("측정값 한 건을 AI에 한 번 요청해 판정한다")
    void 측정값_한건을_AI에_한번_요청해_판정한다() {
        // given
        HeartRateAnomalyDetector detector = detector();
        given(aiRestTemplate.postForObject(eq("http://ai-server/api/hr"), any(), eq(String.class)))
                .willReturn("{\"alert\":true,\"level\":\"EMERGENCY\"}");

        // when
        DetectionResult result = detector.detect(1L, measurement(), "UNKNOWN");

        // then
        assertThat(result.status()).isEqualTo(HeartRateStatus.EMERGENCY);
        assertThat(result.emergency()).isTrue();
        then(aiRestTemplate).should(times(1))
                .postForObject(eq("http://ai-server/api/hr"), any(), eq(String.class));
    }

    @Test
    @DisplayName("AI 서버 통신 실패 시 INTERNAL_SERVER_ERROR 예외를 던진다")
    void AI_서버_통신_실패_시_예외가_발생한다() {
        // given
        HeartRateAnomalyDetector detector = detector();
        given(aiRestTemplate.postForObject(eq("http://ai-server/api/hr"), any(), eq(String.class)))
                .willThrow(new RestClientException("connection refused"));

        // when & then
        assertThatThrownBy(() -> detector.detect(1L, measurement(), "REST"))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.INTERNAL_SERVER_ERROR)
                .hasMessageContaining("AI 서버와의 통신에 실패했습니다.");
    }

    @Test
    @DisplayName("AI 서버 timeout이 발생하면 timeout 메트릭을 기록한다")
    void AI_서버_timeout이_발생하면_timeout_메트릭을_기록한다() {
        // given
        HeartRateAnomalyDetector detector = detector();
        ResourceAccessException timeout = new ResourceAccessException(
                "Read timed out",
                new SocketTimeoutException("Read timed out")
        );
        given(aiRestTemplate.postForObject(eq("http://ai-server/api/hr"), any(), eq(String.class)))
                .willThrow(timeout);

        // when & then
        assertThatThrownBy(() -> detector.detect(1L, measurement(), "REST"))
                .isInstanceOf(BusinessException.class);
        assertThat(meterRegistry.find("heart.ai.request")
                .tag("outcome", "timeout")
                .timer())
                .isNotNull()
                .extracting(timer -> timer.count())
                .isEqualTo(1L);
    }

    @Test
    @DisplayName("측정값을 AI 계약의 JSON으로 전송한다")
    void 측정값을_AI_계약의_JSON으로_전송한다() {
        // given
        HeartRateAnomalyDetector detector = detector();
        given(aiRestTemplate.postForObject(eq("http://ai-server/api/hr"), any(), eq(String.class)))
                .willReturn("{\"alert\":false,\"level\":\"NORMAL\"}");

        // when
        DetectionResult result = detector.detect(1023L, measurement(), "ACTIVE");

        // then
        assertThat(result.status()).isEqualTo(HeartRateStatus.NORMAL);
        assertThat(result.emergency()).isFalse();

        @SuppressWarnings("rawtypes")
        ArgumentCaptor<HttpEntity> requestCaptor = ArgumentCaptor.forClass(HttpEntity.class);
        then(aiRestTemplate).should(times(1))
                .postForObject(eq("http://ai-server/api/hr"), requestCaptor.capture(), eq(String.class));

        JsonNode request = objectMapper.valueToTree(requestCaptor.getValue().getBody());
        assertThat(request.get("user_id").asText()).isEqualTo("1023");
        assertThat(request.get("bpm").asInt()).isEqualTo(70);
        assertThat(request.get("context").asText()).isEqualTo("ACTIVE");
        assertThat(request.get("timestamp").asDouble()).isEqualTo(
                LocalDateTime.of(2026, 7, 26, 12, 0)
                        .atZone(ZoneId.of("Asia/Seoul"))
                        .toEpochSecond()
        );
        // 기준 스위치가 꺼져 있으면 LLD-0019 계약 그대로다(LLD-0208).
        assertThat(request.has("baselines")).isFalse();
        then(heartBaselineService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("기준 스위치를 켜면 저장된 낮과 밤 기준을 요청에 싣고 응답의 기준을 저장에 넘긴다")
    void 기준_스위치를_켜면_저장된_기준을_요청에_싣고_응답의_기준을_저장에_넘긴다() {
        // given
        HeartRateAnomalyDetector detector = detector(true);
        Map<String, AiHeartBaseline> stored = Map.of(
                "DAY", new AiHeartBaseline(68.5, 4.0, "2026-11-20"),
                "NIGHT", new AiHeartBaseline(58.0, 3.5, null));
        given(heartBaselineService.find(1023L)).willReturn(stored);
        given(aiRestTemplate.postForObject(eq("http://ai-server/api/hr"), any(), eq(String.class)))
                .willReturn("{\"alert\":false,\"level\":\"NORMAL\","
                        + "\"baselines\":{\"DAY\":{\"usual_bpm\":69.0,\"spread_bpm\":4.2,"
                        + "\"established_on\":\"2026-11-20\"}}}");

        // when
        DetectionResult result = detector.detect(1023L, measurement(), "UNKNOWN");

        // then
        assertThat(result.status()).isEqualTo(HeartRateStatus.NORMAL);
        @SuppressWarnings("rawtypes")
        ArgumentCaptor<HttpEntity> requestCaptor = ArgumentCaptor.forClass(HttpEntity.class);
        then(aiRestTemplate).should().postForObject(eq("http://ai-server/api/hr"), requestCaptor.capture(),
                eq(String.class));
        JsonNode baselines = objectMapper.valueToTree(requestCaptor.getValue().getBody()).get("baselines");
        assertThat(baselines.get("DAY").get("usual_bpm").asDouble()).isEqualTo(68.5);
        assertThat(baselines.get("DAY").get("spread_bpm").asDouble()).isEqualTo(4.0);
        assertThat(baselines.get("DAY").get("established_on").asText()).isEqualTo("2026-11-20");
        assertThat(baselines.get("NIGHT").get("established_on").isNull()).isTrue();
        then(heartBaselineService).should().save(1023L, stored,
                Map.of("DAY", new AiHeartBaseline(69.0, 4.2, "2026-11-20")));
    }

    @Test
    @DisplayName("응답의 한 구간 형식이 틀리면 그 구간만 버리고 나머지 구간은 저장에 넘긴다")
    void 응답의_한_구간_형식이_틀리면_그_구간만_버린다() {
        // given
        HeartRateAnomalyDetector detector = detector(true);
        given(heartBaselineService.find(1L)).willReturn(Map.of());
        given(aiRestTemplate.postForObject(eq("http://ai-server/api/hr"), any(), eq(String.class)))
                .willReturn("{\"alert\":false,\"level\":\"NORMAL\",\"baselines\":{"
                        + "\"DAY\":{\"usual_bpm\":69.0,\"spread_bpm\":4.2,\"established_on\":null},"
                        + "\"NIGHT\":{\"usual_bpm\":\"invalid\",\"spread_bpm\":3.0,\"established_on\":null}}}");

        // when
        detector.detect(1L, measurement(), "UNKNOWN");

        // then
        then(heartBaselineService).should().save(1L, Map.of(),
                Map.of("DAY", new AiHeartBaseline(69.0, 4.2, null)));
    }

    @Test
    @DisplayName("따옴표로 감싼 숫자나 날짜 키가 빠진 구간은 버린다")
    void 따옴표로_감싼_숫자나_날짜_키가_빠진_구간은_버린다() {
        // given
        HeartRateAnomalyDetector detector = detector(true);
        given(heartBaselineService.find(1L)).willReturn(Map.of());
        given(aiRestTemplate.postForObject(eq("http://ai-server/api/hr"), any(), eq(String.class)))
                .willReturn("{\"alert\":false,\"level\":\"NORMAL\",\"baselines\":{"
                        + "\"DAY\":{\"usual_bpm\":\"69.0\",\"spread_bpm\":4.2,\"established_on\":null},"
                        + "\"NIGHT\":{\"usual_bpm\":58.0,\"spread_bpm\":3.5}}}");

        // when
        detector.detect(1L, measurement(), "UNKNOWN");

        // then: 날짜 키가 빠진 응답이 저장된 기준이 선 날짜를 지우지 않는다
        then(heartBaselineService).should().save(1L, Map.of(), Map.of());
    }

    @Test
    @DisplayName("확장 연도 날짜는 계약 형식이 아니라서 그 구간을 버린다")
    void 확장_연도_날짜는_그_구간을_버린다() {
        // given
        HeartRateAnomalyDetector detector = detector(true);
        given(heartBaselineService.find(1L)).willReturn(Map.of());
        given(aiRestTemplate.postForObject(eq("http://ai-server/api/hr"), any(), eq(String.class)))
                .willReturn("{\"alert\":false,\"level\":\"NORMAL\",\"baselines\":{"
                        + "\"DAY\":{\"usual_bpm\":69.0,\"spread_bpm\":4.2,\"established_on\":\"+02026-11-20\"}}}");

        // when
        detector.detect(1L, measurement(), "UNKNOWN");

        // then
        then(heartBaselineService).should().save(1L, Map.of(), Map.of());
    }

    @Test
    @DisplayName("기준 동기화를 끄고 부르면 스위치가 켜져 있어도 기준을 읽거나 쓰지 않는다")
    void 기준_동기화를_끄고_부르면_기준을_읽거나_쓰지_않는다() {
        // given: DB 장애 중 단건 저하 경로가 이렇게 부른다
        HeartRateAnomalyDetector detector = detector(true);
        given(aiRestTemplate.postForObject(eq("http://ai-server/api/hr"), any(), eq(String.class)))
                .willReturn("{\"alert\":true,\"level\":\"EMERGENCY\",\"baselines\":{"
                        + "\"DAY\":{\"usual_bpm\":69.0,\"spread_bpm\":4.2,\"established_on\":null}}}");

        // when
        DetectionResult result = detector.detect(1L, measurement(), "UNKNOWN", false);

        // then
        assertThat(result.emergency()).isTrue();
        then(heartBaselineService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("AI 요청의 문자열 표현에는 심박 값과 본인 기준이 없다")
    void AI_요청의_문자열_표현에는_심박_값과_본인_기준이_없다() {
        // given: RestTemplate은 DEBUG에서 요청 본문을 toString()으로 남긴다
        HeartRateAnomalyDetector detector = detector(true);
        given(heartBaselineService.find(1L)).willReturn(
                Map.of("DAY", new AiHeartBaseline(68.5, 4.25, "2026-11-20")));
        given(aiRestTemplate.postForObject(eq("http://ai-server/api/hr"), any(), eq(String.class)))
                .willReturn("{\"alert\":false,\"level\":\"NORMAL\"}");

        // when
        detector.detect(1L, new HeartRateMeasurement(173, LocalDateTime.of(2026, 7, 26, 12, 0)), "UNKNOWN");

        // then
        @SuppressWarnings("rawtypes")
        ArgumentCaptor<HttpEntity> requestCaptor = ArgumentCaptor.forClass(HttpEntity.class);
        then(aiRestTemplate).should().postForObject(eq("http://ai-server/api/hr"), requestCaptor.capture(),
                eq(String.class));
        assertThat(requestCaptor.getValue().getBody().toString())
                .doesNotContain("173", "68.5", "4.25", "2026-11-20");
    }

    @Test
    @DisplayName("저장된 기준이 없으면 요청에 baselines 키를 넣지 않는다")
    void 저장된_기준이_없으면_요청에_baselines_키를_넣지_않는다() {
        // given
        HeartRateAnomalyDetector detector = detector(true);
        given(heartBaselineService.find(1023L)).willReturn(Map.of());
        given(aiRestTemplate.postForObject(eq("http://ai-server/api/hr"), any(), eq(String.class)))
                .willReturn("{\"alert\":false,\"level\":\"NORMAL\"}");

        // when
        detector.detect(1023L, measurement(), "UNKNOWN");

        // then
        @SuppressWarnings("rawtypes")
        ArgumentCaptor<HttpEntity> requestCaptor = ArgumentCaptor.forClass(HttpEntity.class);
        then(aiRestTemplate).should().postForObject(eq("http://ai-server/api/hr"), requestCaptor.capture(),
                eq(String.class));
        assertThat(objectMapper.valueToTree(requestCaptor.getValue().getBody()).has("baselines")).isFalse();
        then(heartBaselineService).should(times(0)).save(any(), any(), any());
    }

    @Test
    @DisplayName("응답의 기준 형식이 틀려도 판정 결과는 그대로 돌려주고 기준은 저장하지 않는다")
    void 응답의_기준_형식이_틀려도_판정_결과는_그대로_돌려준다() {
        // given
        HeartRateAnomalyDetector detector = detector(true);
        given(heartBaselineService.find(1L)).willReturn(Map.of());
        given(aiRestTemplate.postForObject(eq("http://ai-server/api/hr"), any(), eq(String.class)))
                .willReturn("{\"alert\":true,\"level\":\"EMERGENCY\",\"baselines\":\"broken\"}");

        // when
        DetectionResult result = detector.detect(1L, measurement(), "UNKNOWN");

        // then
        assertThat(result.emergency()).isTrue();
        then(heartBaselineService).should(times(0)).save(any(), any(), any());
    }

    @Test
    @DisplayName("AI 서버가 지원하지 않는 level을 반환하면 INTERNAL_SERVER_ERROR 예외를 던진다")
    void AI_서버가_지원하지않는_level을_반환하면_예외가_발생한다() {
        // given
        HeartRateAnomalyDetector detector = detector();
        given(aiRestTemplate.postForObject(eq("http://ai-server/api/hr"), any(), eq(String.class)))
                .willReturn("{\"alert\":false,\"level\":\"UNKNOWN\"}");

        // when & then
        assertThatThrownBy(() -> detector.detect(1L, measurement(), "UNKNOWN"))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.INTERNAL_SERVER_ERROR)
                .hasMessageContaining("올바르지 않은 응답");
        assertThat(meterRegistry.find("heart.ai.request")
                .tag("outcome", "error")
                .timer())
                .isNotNull()
                .extracting(timer -> timer.count())
                .isEqualTo(1L);
    }

    @Test
    @DisplayName("판정 서버가 모르는 level을 주면 ERROR 로그를 한 줄 남기고 level 값과 심박 값은 남기지 않는다")
    void 판정_서버가_모르는_level을_주면_ERROR_로그를_남기고_level과_심박_값은_남기지_않는다() {
        // given
        HeartRateAnomalyDetector detector = detector();
        given(aiRestTemplate.postForObject(eq("http://ai-server/api/hr"), any(), eq(String.class)))
                .willReturn("{\"alert\":true,\"level\":\"synthetic-level\"}");
        HeartRateMeasurement measurement = new HeartRateMeasurement(173, LocalDateTime.of(2026, 7, 26, 12, 0));
        ListAppender<ILoggingEvent> appender = attachAppender();

        try {
            // when
            assertThatThrownBy(() -> detector.detect(1L, measurement, "UNKNOWN"))
                    .isInstanceOf(BusinessException.class);

            // then
            assertThat(errorMessages(appender))
                    .singleElement()
                    .satisfies(message -> {
                        assertThat(message).contains("problem=UNKNOWN_LEVEL");
                        assertThat(message).doesNotContain("synthetic-");
                        assertThat(message).doesNotContain("173");
                    });
        } finally {
            detachAppender(appender);
        }
    }

    @Test
    @DisplayName("판정 서버 응답에 alert나 level이 없으면 ERROR 로그를 한 줄 남긴다")
    void 판정_서버_응답에_alert나_level이_없으면_ERROR_로그를_남긴다() {
        // given
        HeartRateAnomalyDetector detector = detector();
        given(aiRestTemplate.postForObject(eq("http://ai-server/api/hr"), any(), eq(String.class)))
                .willReturn("{\"alert\":true}");
        ListAppender<ILoggingEvent> appender = attachAppender();

        try {
            // when
            assertThatThrownBy(() -> detector.detect(1L, measurement(), "UNKNOWN"))
                    .isInstanceOf(BusinessException.class);

            // then
            assertThat(errorMessages(appender))
                    .singleElement()
                    .satisfies(message -> {
                        assertThat(message).contains("problem=MISSING_FIELD");
                        assertThat(message).contains("levelPresent=false");
                    });
        } finally {
            detachAppender(appender);
        }
    }

    @Test
    @DisplayName("판정 서버 응답 본문이 null이면 ERROR 로그를 한 줄 남기고 실패로 센다")
    void 판정_서버_응답_본문이_null이면_ERROR_로그를_남기고_실패로_센다() {
        // given
        HeartRateAnomalyDetector detector = detector();
        given(aiRestTemplate.postForObject(eq("http://ai-server/api/hr"), any(), eq(String.class)))
                .willReturn("null");
        ListAppender<ILoggingEvent> appender = attachAppender();

        try {
            // when
            assertThatThrownBy(() -> detector.detect(1L, measurement(), "UNKNOWN"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("올바르지 않은 응답");

            // then
            assertThat(errorMessages(appender))
                    .singleElement()
                    .satisfies(message -> {
                        assertThat(message).contains("problem=MISSING_FIELD");
                        assertThat(message).contains("alertPresent=false");
                        assertThat(message).contains("levelPresent=false");
                    });
            assertThat(meterRegistry.find("heart.ai.request")
                    .tag("outcome", "error")
                    .timer())
                    .isNotNull()
                    .extracting(timer -> timer.count())
                    .isEqualTo(1L);
        } finally {
            detachAppender(appender);
        }
    }

    @Test
    @DisplayName("CAUTION 응답은 alert가 true여도 긴급으로 판단하지 않는다")
    void CAUTION_응답은_alert가_true여도_긴급으로_판단하지않는다() {
        // given
        HeartRateAnomalyDetector detector = detector();
        given(aiRestTemplate.postForObject(eq("http://ai-server/api/hr"), any(), eq(String.class)))
                .willReturn("{\"alert\":true,\"level\":\"CAUTION\"}");

        // when
        DetectionResult result = detector.detect(1L, measurement(), "REST");

        // then
        assertThat(result.status()).isEqualTo(HeartRateStatus.CAUTION);
        assertThat(result.emergency()).isFalse();
    }

    @Test
    @DisplayName("AI가 판정 사유를 주면 결과에 담되 어떤 로그에도 남기지 않는다")
    void AI가_판정_사유를_주면_결과에_담되_어떤_로그에도_남기지_않는다() {
        // given
        HeartRateAnomalyDetector detector = detector();
        given(aiRestTemplate.postForObject(eq("http://ai-server/api/hr"), any(), eq(String.class)))
                .willReturn("{\"alert\":true,\"level\":\"EMERGENCY\",\"reason\":\"synthetic-reason\","
                        + "\"layer\":\"L1\",\"baseline_source\":\"synthetic-baseline\",\"sample_count\":42}");
        Logger logger = (Logger) LoggerFactory.getLogger(HeartRateAnomalyDetector.class);
        Level oldLevel = logger.getLevel();
        logger.setLevel(Level.TRACE);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        try {
            // when
            DetectionResult result = detector.detect(1L, measurement(), "UNKNOWN");

            // then
            // #640이 로그에서 뺀 자리는 판정 기록 행이다. 사유는 거기로만 흘러간다(ADR-0035 결정 2).
            assertThat(result.reason()).isEqualTo("synthetic-reason");
            assertThat(result.level()).isEqualTo("EMERGENCY");
            for (ILoggingEvent event : appender.list) {
                assertThat(event.getFormattedMessage()).doesNotContain("synthetic-");
            }
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(oldLevel);
            appender.stop();
        }
    }

    private HeartRateAnomalyDetector detector() {
        return detector(false);
    }

    private HeartRateAnomalyDetector detector(boolean baselineSyncEnabled) {
        AiProperties properties = new AiProperties(new AiProperties.Server("http://ai-server"), baselineSyncEnabled);
        return new HeartRateAnomalyDetector(
                aiRestTemplate, properties, objectMapper, meterRegistry, heartBaselineService);
    }

    private HeartRateMeasurement measurement() {
        return new HeartRateMeasurement(70, LocalDateTime.of(2026, 7, 26, 12, 0));
    }

    private ListAppender<ILoggingEvent> attachAppender() {
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        ((Logger) LoggerFactory.getLogger(HeartRateAnomalyDetector.class)).addAppender(appender);
        return appender;
    }

    private void detachAppender(ListAppender<ILoggingEvent> appender) {
        ((Logger) LoggerFactory.getLogger(HeartRateAnomalyDetector.class)).detachAppender(appender);
        appender.stop();
    }

    private List<String> errorMessages(ListAppender<ILoggingEvent> appender) {
        return appender.list.stream()
                .filter(event -> event.getLevel() == Level.ERROR)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }
}

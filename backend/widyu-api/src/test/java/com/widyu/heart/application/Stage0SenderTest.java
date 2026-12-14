package com.widyu.heart.application;

import static com.widyu.heart.application.Stage0Fixture.MEMBER_ID;
import static com.widyu.heart.application.Stage0Fixture.NOW_MS;
import static com.widyu.heart.application.Stage0Fixture.URL;
import static com.widyu.heart.application.Stage0Fixture.acc;
import static com.widyu.heart.application.Stage0Fixture.deviceClock;
import static com.widyu.heart.application.Stage0Fixture.hr;
import static com.widyu.heart.application.Stage0Fixture.properties;
import static com.widyu.heart.application.Stage0Fixture.sensorProperties;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.widyu.global.properties.Stage0Properties;
import com.widyu.heart.application.Stage0Fixture.MutableClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

@ExtendWith(MockitoExtension.class)
@DisplayName("Stage0Sender 단위 테스트(LLD-0220)")
class Stage0SenderTest {

    private static final String INGEST_URL = "http://ver3:5000/api/stage0/ingest";
    /** ver3 수집 응답의 최소 형태. processed_until 키가 있는 JSON 객체다. */
    private static final String OK_BODY = "{\"processed_until\":1796000000.0,\"judged_until\":null,\"dropped_now\":0,"
            + "\"warnings\":[]}";

    @Mock private RestTemplate restTemplate;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @DisplayName("보낼 회원이 있으면 ver3 계약의 JSON으로 지금 − wait 앞 표본만 보낸다")
    void 보낼_회원이_있으면_ver3_계약의_JSON으로_보낸다() throws Exception {
        // given
        MutableClock clock = new MutableClock(NOW_MS);
        Stage0SampleBuffer buffer = buffer(clock, new SimpleMeterRegistry());
        long anchorEpochMs = NOW_MS - 20_000L;
        buffer.addWatchImu(MEMBER_ID, deviceClock(anchorEpochMs),
                acc("1000000000", List.of(), List.of(List.of(0, 0, 1000))), anchorEpochMs, true, null);
        buffer.addHeartRate(MEMBER_ID, List.of(hr(72, NOW_MS - 19_000L, "HIGH"), hr(73, NOW_MS - 1_000L, "HIGH")),
                true, null);
        buffer.addLocation(MEMBER_ID, NOW_MS - 18_000L, 1.2, 8.0);
        given(restTemplate.postForEntity(eq(INGEST_URL), any(HttpEntity.class), eq(String.class))).willReturn(ResponseEntity.ok(OK_BODY));

        // when
        sender(buffer, clock, new SimpleMeterRegistry()).sendCycle();

        // then
        JsonNode body = objectMapper.readTree(objectMapper.writeValueAsString(sentBodies(1).get(0)));
        assertThat(body.get("member_id").asText()).isEqualTo("7");
        assertThat(body.get("until").asDouble()).isEqualTo((NOW_MS - 15_000L) / 1_000.0);
        assertThat(body.get("fs_nominal").asDouble()).isEqualTo(50.0);
        assertThat(body.get("local_offset_s").asInt()).isEqualTo(32_400);
        assertThat(body.get("acc").toString()).isEqualTo("[[1.79599998E9,0.0,0.0,1.0]]");
        // 지금 − 1초 심박은 cutoff 뒤라 이번에 나가지 않는다.
        assertThat(body.get("hr").toString()).isEqualTo("[[1.795999981E9,72,1,\"HIGH\"]]");
        assertThat(body.get("worn").toString()).isEqualTo("[[1.79599998E9,1],[1.795999981E9,1]]");
        assertThat(body.get("gps").toString()).isEqualTo("[[1.795999982E9,1.2,8.0]]");
    }

    @Test
    @DisplayName("200을 받으면 보낸 표본을 지우고 다음 요청은 새 표본과 until만 싣는다")
    void 성공하면_보낸_표본을_지우고_다음_요청은_새_표본만_싣는다() throws Exception {
        // given
        MutableClock clock = new MutableClock(NOW_MS);
        Stage0SampleBuffer buffer = buffer(clock, new SimpleMeterRegistry());
        buffer.addLocation(MEMBER_ID, NOW_MS - 20_000L, 1.0, 5.0);
        given(restTemplate.postForEntity(eq(INGEST_URL), any(HttpEntity.class), eq(String.class))).willReturn(ResponseEntity.ok(OK_BODY));
        Stage0Sender sender = sender(buffer, clock, new SimpleMeterRegistry());

        // when
        sender.sendCycle();
        clock.set(NOW_MS + 5_000L);
        sender.sendCycle();

        // then
        JsonNode second = objectMapper.readTree(objectMapper.writeValueAsString(sentBodies(2).get(1)));
        assertThat(second.get("gps")).isEmpty();
        assertThat(second.get("until").asDouble()).isEqualTo((NOW_MS - 10_000L) / 1_000.0);
    }

    @Test
    @DisplayName("ver3가 500을 주면 표본과 until을 그대로 두고 다음 주기에 같은 표본을 다시 싣는다")
    void 서버_오류면_표본을_남기고_다음_주기에_다시_싣는다() throws Exception {
        // given
        MutableClock clock = new MutableClock(NOW_MS);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Stage0SampleBuffer buffer = buffer(clock, registry);
        buffer.addLocation(MEMBER_ID, NOW_MS - 20_000L, 1.0, 5.0);
        given(restTemplate.postForEntity(eq(INGEST_URL), any(HttpEntity.class), eq(String.class)))
                .willThrow(new HttpServerErrorException(HttpStatus.INTERNAL_SERVER_ERROR))
                .willReturn(ResponseEntity.ok(OK_BODY));
        Stage0Sender sender = sender(buffer, clock, registry);

        // when
        sender.sendCycle();
        clock.set(NOW_MS + 5_000L);
        sender.sendCycle();

        // then
        JsonNode retried = objectMapper.readTree(objectMapper.writeValueAsString(sentBodies(2).get(1)));
        assertThat(retried.get("gps").toString()).isEqualTo("[[1.79599998E9,1.0,5.0]]");
        assertThat(requests(registry, "error")).isEqualTo(1L);
        assertThat(requests(registry, "success")).isEqualTo(1L);
    }

    @Test
    @DisplayName("ver3가 200이 아닌 성공 계열이나 리다이렉트를 주면 error로 세고 표본과 until을 남긴다")
    void 응답이_200이_아니면_error로_세고_표본을_남긴다() throws Exception {
        // given: 주소를 잘못 넣어 리다이렉트가 오거나 202가 온 경우. RestTemplate은 예외 없이 돌려준다
        MutableClock clock = new MutableClock(NOW_MS);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Stage0SampleBuffer buffer = buffer(clock, registry);
        buffer.addLocation(MEMBER_ID, NOW_MS - 20_000L, 1.0, 5.0);
        given(restTemplate.postForEntity(eq(INGEST_URL), any(HttpEntity.class), eq(String.class)))
                .willReturn(ResponseEntity.status(HttpStatus.FOUND).body(""))
                .willReturn(ResponseEntity.status(HttpStatus.ACCEPTED).body("{}"))
                .willReturn(ResponseEntity.ok(OK_BODY));
        Stage0Sender sender = sender(buffer, clock, registry);

        // when
        sender.sendCycle();
        sender.sendCycle();
        clock.set(NOW_MS + 5_000L);
        sender.sendCycle();

        // then
        List<Object> bodies = sentBodies(3);
        JsonNode third = objectMapper.readTree(objectMapper.writeValueAsString(bodies.get(2)));
        assertThat(third.get("gps").toString()).isEqualTo("[[1.79599998E9,1.0,5.0]]");
        assertThat(requests(registry, "error")).isEqualTo(2L);
        assertThat(requests(registry, "success")).isEqualTo(1L);
        assertThat(registry.counter(Stage0SampleBuffer.SAMPLES_METRIC, "stream", "gps", "result", "sent").count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("200이어도 본문이 ver3 수집 응답이 아니면 error로 세고 표본과 until을 남겨 다음 주기에 다시 싣는다")
    void 응답_본문이_ver3_수집_응답이_아니면_표본을_남긴다() throws Exception {
        // given: OkHttp가 리다이렉트를 따라가 옮겨 간 페이지가 200을 주거나, 주소를 다른 서버로 잘못 준 경우
        MutableClock clock = new MutableClock(NOW_MS);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Stage0SampleBuffer buffer = buffer(clock, registry);
        buffer.addLocation(MEMBER_ID, NOW_MS - 20_000L, 1.0, 5.0);
        given(restTemplate.postForEntity(eq(INGEST_URL), any(HttpEntity.class), eq(String.class)))
                .willReturn(ResponseEntity.ok("<html><body>login</body></html>"))
                .willReturn(ResponseEntity.ok(""))
                .willReturn(ResponseEntity.ok((String) null))
                .willReturn(ResponseEntity.ok("{\"status\":\"ok\"}"))
                .willReturn(ResponseEntity.ok("[1,2]"))
                .willReturn(ResponseEntity.ok(OK_BODY));
        Stage0Sender sender = sender(buffer, clock, registry);

        // when
        for (int i = 0; i < 5; i++) {
            sender.sendCycle();
        }
        clock.set(NOW_MS + 5_000L);
        sender.sendCycle();

        // then
        List<Object> bodies = sentBodies(6);
        JsonNode last = objectMapper.readTree(objectMapper.writeValueAsString(bodies.get(5)));
        assertThat(last.get("gps").toString()).isEqualTo("[[1.79599998E9,1.0,5.0]]");
        assertThat(requests(registry, "error")).isEqualTo(5L);
        assertThat(requests(registry, "success")).isEqualTo(1L);
        assertThat(registry.counter(Stage0SampleBuffer.SAMPLES_METRIC, "stream", "gps", "result", "sent").count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("200 본문의 첫 JSON 값 뒤에 내용이 더 붙어 있으면 ver3 응답으로 보지 않고 표본을 남긴다")
    void 첫_JSON_값_뒤에_내용이_붙은_본문은_ver3_응답으로_보지_않는다() {
        // given
        MutableClock clock = new MutableClock(NOW_MS);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Stage0SampleBuffer buffer = buffer(clock, registry);
        buffer.addLocation(MEMBER_ID, NOW_MS - 20_000L, 1.0, 5.0);
        given(restTemplate.postForEntity(eq(INGEST_URL), any(HttpEntity.class), eq(String.class)))
                .willReturn(ResponseEntity.ok("{\"processed_until\":null}{}"));

        // when
        sender(buffer, clock, registry).sendCycle();

        // then
        assertThat(requests(registry, "error")).isEqualTo(1L);
        assertThat(buffer.snapshot(MEMBER_ID, Stage0Fixture.micros(NOW_MS)).rows(Stage0SampleBuffer.Stream.GPS))
                .hasSize(1);
    }

    @Test
    @DisplayName("시간 초과 뒤 더 이른 표본이 오면 재시도는 더 이른 구간만 싣지만 첫 요청의 표본은 버퍼에 남아 다음 요청들에 모두 실린다")
    void 시간_초과_뒤_재시도가_더_이른_구간을_실어도_첫_요청의_표본은_사라지지_않는다() throws Exception {
        // given: 지금 − 20초 위치를 실은 첫 요청이 시간 초과다
        MutableClock clock = new MutableClock(NOW_MS);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Stage0SampleBuffer buffer = buffer(clock, registry);
        buffer.addLocation(MEMBER_ID, NOW_MS - 20_000L, 1.0, 5.0);
        buffer.addLocation(MEMBER_ID, NOW_MS - 17_000L, 1.1, 5.0);
        given(restTemplate.postForEntity(eq(INGEST_URL), any(HttpEntity.class), eq(String.class)))
                .willThrow(new ResourceAccessException("I/O error", new SocketTimeoutException("Read timed out")))
                .willReturn(ResponseEntity.ok(OK_BODY));
        Stage0Sender sender = sender(buffer, clock, registry);
        sender.sendCycle();
        // 그 뒤 2분 전 표본이 늦게 도착한다(보낸 until이 없어 late가 아니다)
        buffer.addLocation(MEMBER_ID, NOW_MS - 120_000L, 0.5, 5.0);

        // when: 재시도는 가장 이른 표본 + 60초까지만 싣는다. 이어지는 주기들이 나머지를 싣는다
        for (int i = 1; i <= 3; i++) {
            clock.set(NOW_MS + i * 5_000L);
            sender.sendCycle();
        }

        // then
        List<Object> bodies = sentBodies(4);
        JsonNode first = objectMapper.readTree(objectMapper.writeValueAsString(bodies.get(0)));
        JsonNode retry = objectMapper.readTree(objectMapper.writeValueAsString(bodies.get(1)));
        assertThat(first.get("gps")).hasSize(2);
        assertThat(retry.get("until").asDouble()).isLessThan(first.get("until").asDouble());
        assertThat(retry.get("gps").toString()).isEqualTo("[[1.79599988E9,0.5,5.0]]");
        List<String> laterRows = new ArrayList<>();
        for (Object body : bodies.subList(2, 4)) {
            for (JsonNode row : objectMapper.readTree(objectMapper.writeValueAsString(body)).get("gps")) {
                laterRows.add(row.toString());
            }
        }
        assertThat(laterRows).containsExactly("[1.79599998E9,1.0,5.0]", "[1.795999983E9,1.1,5.0]");
        assertThat(buffer.snapshot(MEMBER_ID, Stage0Fixture.micros(NOW_MS + 60_000L)).rows(Stage0SampleBuffer.Stream.GPS))
                .isEmpty();
    }

    @Test
    @DisplayName("ver3 응답의 processed_until이 null이어도 수집 응답으로 보고 반영한다")
    void processed_until이_null이어도_반영한다() {
        // given
        MutableClock clock = new MutableClock(NOW_MS);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Stage0SampleBuffer buffer = buffer(clock, registry);
        buffer.addLocation(MEMBER_ID, NOW_MS - 20_000L, 1.0, 5.0);
        given(restTemplate.postForEntity(eq(INGEST_URL), any(HttpEntity.class), eq(String.class)))
                .willReturn(ResponseEntity.ok("{\"processed_until\":null,\"judged_until\":null,\"dropped_now\":0}"));

        // when
        sender(buffer, clock, registry).sendCycle();

        // then
        assertThat(requests(registry, "success")).isEqualTo(1L);
        assertThat(buffer.snapshot(MEMBER_ID, Stage0Fixture.micros(NOW_MS)).rows(Stage0SampleBuffer.Stream.GPS))
                .isEmpty();
    }

    @Test
    @DisplayName("시간 초과면 timeout으로 세고 표본을 남긴다")
    void 시간_초과면_timeout으로_세고_표본을_남긴다() {
        // given
        MutableClock clock = new MutableClock(NOW_MS);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Stage0SampleBuffer buffer = buffer(clock, registry);
        buffer.addLocation(MEMBER_ID, NOW_MS - 20_000L, 1.0, 5.0);
        given(restTemplate.postForEntity(eq(INGEST_URL), any(HttpEntity.class), eq(String.class)))
                .willThrow(new ResourceAccessException("I/O error", new SocketTimeoutException("Read timed out")));

        // when
        sender(buffer, clock, registry).sendCycle();

        // then
        assertThat(requests(registry, "timeout")).isEqualTo(1L);
        assertThat(buffer.snapshot(MEMBER_ID, Stage0Fixture.micros(NOW_MS)).rows(Stage0SampleBuffer.Stream.GPS))
                .hasSize(1);
    }

    @Test
    @DisplayName("400이면 보낸 표본을 버리고 rejected로 세며 응답 본문을 로그에 남기지 않는다")
    void 거절되면_보낸_표본을_버리고_본문을_로그에_남기지_않는다() {
        // given
        MutableClock clock = new MutableClock(NOW_MS);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Stage0SampleBuffer buffer = buffer(clock, registry);
        buffer.addLocation(MEMBER_ID, NOW_MS - 20_000L, 1.0, 5.0);
        byte[] errorBody = "{\"reason\":\"gps[0].speed_mps: synthetic-value-777\"}".getBytes(StandardCharsets.UTF_8);
        given(restTemplate.postForEntity(eq(INGEST_URL), any(HttpEntity.class), eq(String.class)))
                .willThrow(HttpClientErrorException.create(HttpStatus.BAD_REQUEST, "BAD REQUEST", new HttpHeaders(),
                        errorBody, StandardCharsets.UTF_8));
        ListAppender<ILoggingEvent> appender = attachAppender();

        try {
            // when
            sender(buffer, clock, registry).sendCycle();

            // then
            assertThat(requests(registry, "rejected")).isEqualTo(1L);
            assertThat(registry.counter(Stage0SampleBuffer.SAMPLES_METRIC, "stream", "gps", "result", "rejected")
                    .count()).isEqualTo(1.0);
            assertThat(buffer.snapshot(MEMBER_ID, Stage0Fixture.micros(NOW_MS)).rows(Stage0SampleBuffer.Stream.GPS))
                    .isEmpty();
            assertThat(appender.list).isNotEmpty();
            for (ILoggingEvent event : appender.list) {
                assertThat(event.getFormattedMessage()).doesNotContain("synthetic-value");
            }
        } finally {
            detachAppender(appender);
        }
    }

    @Test
    @DisplayName("400 뒤 다음 요청에는 거절된 표본이 다시 실리지 않아 같은 400이 되풀이되지 않는다")
    void 거절된_표본은_다음_요청에_다시_실리지_않는다() throws Exception {
        // given
        MutableClock clock = new MutableClock(NOW_MS);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Stage0SampleBuffer buffer = buffer(clock, registry);
        buffer.addLocation(MEMBER_ID, NOW_MS - 20_000L, 1.0, 5.0);
        given(restTemplate.postForEntity(eq(INGEST_URL), any(HttpEntity.class), eq(String.class)))
                .willThrow(HttpClientErrorException.create(HttpStatus.BAD_REQUEST, "BAD REQUEST", new HttpHeaders(),
                        new byte[0], StandardCharsets.UTF_8))
                .willReturn(ResponseEntity.ok(OK_BODY));
        Stage0Sender sender = sender(buffer, clock, registry);

        // when
        sender.sendCycle();
        clock.set(NOW_MS + 5_000L);
        sender.sendCycle();

        // then
        JsonNode second = objectMapper.readTree(objectMapper.writeValueAsString(sentBodies(2).get(1)));
        assertThat(second.get("gps")).isEmpty();
        assertThat(requests(registry, "rejected")).isEqualTo(1L);
        assertThat(requests(registry, "success")).isEqualTo(1L);
    }

    @Test
    @DisplayName("응답의 dropped_now와 경고 코드를 지표로 남기고 모르는 코드는 other로 센다")
    void 응답의_dropped_now와_경고_코드를_지표로_남긴다() {
        // given
        MutableClock clock = new MutableClock(NOW_MS);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Stage0SampleBuffer buffer = buffer(clock, registry);
        buffer.addLocation(MEMBER_ID, NOW_MS - 20_000L, 1.0, 5.0);
        given(restTemplate.postForEntity(eq(INGEST_URL), any(HttpEntity.class), eq(String.class))).willReturn(ResponseEntity.ok(
                "{\"alert\":true,\"processed_until\":1796000000.0,\"dropped_now\":3,\"warnings\":[{\"code\":\"acc_unit_suspect\",\"detail\":\"x\"},"
                        + "{\"code\":\"brand_new\",\"detail\":\"y\"}]}"));

        // when
        sender(buffer, clock, registry).sendCycle();

        // then
        assertThat(registry.counter(Stage0Sender.AI_DROPPED_METRIC).count()).isEqualTo(3.0);
        assertThat(registry.counter(Stage0Sender.AI_WARNINGS_METRIC, "code", "acc_unit_suspect").count())
                .isEqualTo(1.0);
        assertThat(registry.counter(Stage0Sender.AI_WARNINGS_METRIC, "code", "other").count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("요청의 문자열 표현에는 심박, 가속, 속도 값이 없다")
    void 요청의_문자열_표현에는_심박_가속_속도_값이_없다() {
        // given: RestTemplate은 DEBUG에서 요청 본문을 toString()으로 남긴다
        MutableClock clock = new MutableClock(NOW_MS);
        Stage0SampleBuffer buffer = buffer(clock, new SimpleMeterRegistry());
        long anchorEpochMs = NOW_MS - 20_000L;
        buffer.addWatchImu(MEMBER_ID, deviceClock(anchorEpochMs),
                acc("1000000000", List.of(), List.of(List.of(1234, 0, 0))), anchorEpochMs, true, null);
        buffer.addHeartRate(MEMBER_ID, List.of(hr(187, NOW_MS - 19_000L, "HIGH")), true, null);
        buffer.addLocation(MEMBER_ID, NOW_MS - 18_000L, 9.87, 6.54);
        given(restTemplate.postForEntity(eq(INGEST_URL), any(HttpEntity.class), eq(String.class))).willReturn(ResponseEntity.ok(OK_BODY));

        // when
        sender(buffer, clock, new SimpleMeterRegistry()).sendCycle();

        // then
        String text = sentBodies(1).get(0).toString();
        assertThat(text).contains("memberId=7").contains("acc=1").contains("hr=1").contains("gps=1");
        assertThat(text).doesNotContain("187").doesNotContain("1.234").doesNotContain("9.87").doesNotContain("6.54");
    }

    @Test
    @DisplayName("두 스레드가 동시에 송신 주기를 불러도 한 회원의 요청은 한 번에 하나다")
    void 두_스레드가_동시에_송신_주기를_불러도_한_회원의_요청은_한_번에_하나다() throws Exception {
        // given
        MutableClock clock = new MutableClock(NOW_MS);
        Stage0SampleBuffer buffer = buffer(clock, new SimpleMeterRegistry());
        buffer.addLocation(MEMBER_ID, NOW_MS - 20_000L, 1.0, 5.0);
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        willAnswer(invocation -> {
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            Thread.sleep(200);
            inFlight.decrementAndGet();
            return ResponseEntity.ok(OK_BODY);
        }).given(restTemplate).postForEntity(eq(INGEST_URL), any(HttpEntity.class), eq(String.class));
        Stage0Sender sender = sender(buffer, clock, new SimpleMeterRegistry());
        CountDownLatch done = new CountDownLatch(2);

        // when
        for (int i = 0; i < 2; i++) {
            new Thread(() -> {
                sender.sendCycle();
                done.countDown();
            }).start();
        }
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();

        // then
        then(restTemplate).should(times(2)).postForEntity(eq(INGEST_URL), any(HttpEntity.class), eq(String.class));
        assertThat(maxInFlight.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("ver3 주소가 비어 있으면 송신 스레드를 만들지 않고 ver3를 부르지 않는다")
    void ver3_주소가_비어_있으면_송신_스레드를_만들지_않는다() {
        // given
        Stage0Properties empty = new Stage0Properties("", Duration.ofSeconds(15), Duration.ofMillis(10));
        Stage0SampleBuffer buffer = new Stage0SampleBuffer(empty, new SimpleMeterRegistry());
        buffer.addLocation(MEMBER_ID, System.currentTimeMillis() - 20_000L, 1.0, 5.0);
        Stage0Sender sender = new Stage0Sender(empty, buffer, restTemplate, objectMapper, new SimpleMeterRegistry(),
                sensorProperties());

        // when
        sender.start();

        // then
        assertThat(sender.running()).isFalse();
        then(restTemplate).should(never()).postForEntity(any(String.class), any(), eq(String.class));
    }

    @Test
    @DisplayName("ver3 주소가 있으면 전용 스레드가 주기마다 보낸다")
    void ver3_주소가_있으면_전용_스레드가_주기마다_보낸다() {
        // given
        Stage0Properties configured = new Stage0Properties(URL, Duration.ofMillis(10), Duration.ofMillis(20));
        Stage0SampleBuffer buffer = new Stage0SampleBuffer(configured, new SimpleMeterRegistry());
        buffer.addLocation(MEMBER_ID, System.currentTimeMillis() - 20_000L, 1.0, 5.0);
        given(restTemplate.postForEntity(eq(INGEST_URL), any(HttpEntity.class), eq(String.class))).willReturn(ResponseEntity.ok(OK_BODY));
        Stage0Sender sender = new Stage0Sender(configured, buffer, restTemplate, objectMapper,
                new SimpleMeterRegistry(), sensorProperties());

        try {
            // when
            sender.start();

            // then
            assertThat(sender.running()).isTrue();
            then(restTemplate).should(timeout(2_000).atLeast(2))
                    .postForEntity(eq(INGEST_URL), any(HttpEntity.class), eq(String.class));
        } finally {
            sender.stop();
        }
    }

    private Stage0SampleBuffer buffer(MutableClock clock, SimpleMeterRegistry registry) {
        return new Stage0SampleBuffer(properties(URL), registry, clock);
    }

    private Stage0Sender sender(Stage0SampleBuffer buffer, MutableClock clock, SimpleMeterRegistry registry) {
        return new Stage0Sender(properties(URL), buffer, restTemplate, objectMapper, registry, sensorProperties(),
                clock);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private List<Object> sentBodies(int times) {
        ArgumentCaptor<HttpEntity> captor = ArgumentCaptor.forClass(HttpEntity.class);
        then(restTemplate).should(times(times)).postForEntity(eq(INGEST_URL), captor.capture(), eq(String.class));
        return captor.getAllValues().stream().map(entity -> (Object) entity.getBody()).toList();
    }

    private static long requests(SimpleMeterRegistry registry, String outcome) {
        return registry.timer(Stage0Sender.REQUEST_METRIC, "outcome", outcome).count();
    }

    private static ListAppender<ILoggingEvent> attachAppender() {
        Logger logger = (Logger) LoggerFactory.getLogger(Stage0Sender.class);
        logger.setLevel(Level.TRACE);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }

    private static void detachAppender(ListAppender<ILoggingEvent> appender) {
        Logger logger = (Logger) LoggerFactory.getLogger(Stage0Sender.class);
        logger.detachAppender(appender);
        logger.setLevel(null);
        appender.stop();
    }
}

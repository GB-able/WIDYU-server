package com.widyu.heart.application;

import static com.widyu.heart.application.Stage0Fixture.MEMBER_ID;
import static com.widyu.heart.application.Stage0Fixture.NOW_MS;
import static com.widyu.heart.application.Stage0Fixture.micros;
import static com.widyu.heart.application.Stage0Fixture.properties;
import static com.widyu.heart.application.Stage0Fixture.sensorProperties;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.widyu.global.config.RestClientConfig;
import com.widyu.heart.application.Stage0Fixture.MutableClock;
import com.widyu.heart.application.Stage0SampleBuffer.Snapshot;
import com.widyu.heart.application.Stage0SampleBuffer.Stream;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.web.client.RestTemplate;

/**
 * 실제 HTTP로 ver3 전용 클라이언트({@link RestClientConfig#stage0RestTemplate})를 확인한다(LLD-0220 5.4). JDK 내장 서버를
 * 임의 포트에 띄운다. 리다이렉트를 따라가지 않아 옮겨 간 곳의 200이나 400을 ver3 응답으로 보지 않고, 시간 제한이 걸린다.
 */
@DisplayName("ver3 전용 HTTP 클라이언트 실제 호출 테스트(LLD-0220)")
class Stage0SenderHttpTest {

    private static final String VER3_BODY = "{\"processed_until\":1796000000.0,\"judged_until\":null,\"dropped_now\":0,"
            + "\"warnings\":[]}";

    @Test
    @DisplayName("수집 경로가 302로 옮겨 가면 옮겨 간 곳(200)을 부르지 않고 표본과 until을 남긴다")
    void 리다이렉트_뒤_200이어도_따라가지_않고_표본을_남긴다() throws Exception {
        assertRedirectKeepsSamples(200, VER3_BODY);
    }

    @Test
    @DisplayName("수집 경로가 302로 옮겨 가면 옮겨 간 곳(400)을 부르지 않고 표본을 거절로 지우지 않는다")
    void 리다이렉트_뒤_400이어도_따라가지_않고_표본을_남긴다() throws Exception {
        assertRedirectKeepsSamples(400, "{\"reason\":\"bad\"}");
    }

    @Test
    @DisplayName("ver3가 읽기 제한보다 늦게 답하면 timeout으로 세고 표본을 남긴다")
    void 읽기_제한보다_늦으면_timeout으로_세고_표본을_남긴다() throws Exception {
        // given
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(Stage0Sender.INGEST_PATH, exchange -> {
            sleep(1_500L);
            respond(exchange, 200, VER3_BODY);
        });
        server.start();
        try {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            MutableClock clock = new MutableClock(NOW_MS);
            Stage0SampleBuffer buffer = buffer(urlOf(server), clock, registry);
            buffer.addLocation(MEMBER_ID, NOW_MS - 20_000L, 1.0, 5.0);
            Stage0Sender sender = sender(urlOf(server), buffer, clock, registry, 300);

            // when
            sender.sendCycle();

            // then
            assertThat(registry.timer(Stage0Sender.REQUEST_METRIC, "outcome", "timeout").count()).isEqualTo(1L);
            assertThat(buffer.snapshot(MEMBER_ID, micros(NOW_MS)).rows(Stream.GPS)).hasSize(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("ver3가 헤더를 보낸 뒤 본문 전송을 멈추면 읽기 제한 뒤 timeout으로 세고 다음 회원 전송이 이어진다")
    void 본문_전송이_멈추면_읽기_제한_뒤_timeout으로_세고_다음_회원이_이어진다() throws Exception {
        // given: 첫 요청에는 200과 Content-Length를 바로 보내고 본문 일부만 보낸 채 멈춘다. 그 뒤 요청은 정상 응답이다
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable);
            thread.setDaemon(true);
            return thread;
        }));
        server.createContext(Stage0Sender.INGEST_PATH, exchange -> {
            if (requests.incrementAndGet() == 1) {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, VER3_BODY.length());
                exchange.getResponseBody().write("{\"processed".getBytes(StandardCharsets.UTF_8));
                exchange.getResponseBody().flush();
                sleep(30_000L);
                exchange.close();
                return;
            }
            respond(exchange, 200, VER3_BODY);
        });
        server.start();
        try {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            MutableClock clock = new MutableClock(NOW_MS);
            Stage0SampleBuffer buffer = buffer(urlOf(server), clock, registry);
            buffer.addLocation(MEMBER_ID, NOW_MS - 20_000L, 1.0, 5.0);
            buffer.addLocation(MEMBER_ID + 1, NOW_MS - 20_000L, 1.0, 5.0);
            Stage0Sender sender = sender(urlOf(server), buffer, clock, registry, 300);

            // when: 송신 스레드가 붙잡히면 이 제한을 넘는다
            assertTimeoutPreemptively(Duration.ofSeconds(5), sender::sendCycle);

            // then: 멈춘 응답의 회원은 timeout으로 표본이 남고, 다른 회원은 정상으로 보냈다
            assertThat(registry.timer(Stage0Sender.REQUEST_METRIC, "outcome", "timeout").count()).isEqualTo(1L);
            assertThat(registry.timer(Stage0Sender.REQUEST_METRIC, "outcome", "success").count()).isEqualTo(1L);
            int remaining = buffer.snapshot(MEMBER_ID, micros(NOW_MS)).rows(Stream.GPS).size()
                    + buffer.snapshot(MEMBER_ID + 1, micros(NOW_MS)).rows(Stream.GPS).size();
            assertThat(remaining).isEqualTo(1);
        } finally {
            server.stop(0);
        }
    }

    private void assertRedirectKeepsSamples(int movedStatus, String movedBody) throws Exception {
        // given
        AtomicInteger movedCalls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(Stage0Sender.INGEST_PATH, exchange -> {
            exchange.getResponseHeaders().add("Location", "/moved");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/moved", exchange -> {
            movedCalls.incrementAndGet();
            respond(exchange, movedStatus, movedBody);
        });
        server.start();
        try {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            MutableClock clock = new MutableClock(NOW_MS);
            Stage0SampleBuffer buffer = buffer(urlOf(server), clock, registry);
            buffer.addLocation(MEMBER_ID, NOW_MS - 20_000L, 1.0, 5.0);
            Stage0Sender sender = sender(urlOf(server), buffer, clock, registry, 2_000);

            // when
            sender.sendCycle();

            // then
            assertThat(movedCalls.get()).isZero();
            assertThat(registry.timer(Stage0Sender.REQUEST_METRIC, "outcome", "error").count()).isEqualTo(1L);
            assertThat(registry.timer(Stage0Sender.REQUEST_METRIC, "outcome", "success").count()).isZero();
            assertThat(registry.timer(Stage0Sender.REQUEST_METRIC, "outcome", "rejected").count()).isZero();
            // until이 올라가지 않았으면 더 이른 cutoff로 뜬 스냅숏도 그 cutoff를 그대로 쓴다
            Snapshot next = buffer.snapshot(MEMBER_ID, micros(NOW_MS - 30_000L));
            assertThat(next.cutoffMicros()).isEqualTo(micros(NOW_MS - 30_000L));
            assertThat(buffer.snapshot(MEMBER_ID, micros(NOW_MS)).rows(Stream.GPS)).hasSize(1);
        } finally {
            server.stop(0);
        }
    }

    private static Stage0SampleBuffer buffer(String url, MutableClock clock, SimpleMeterRegistry registry) {
        return new Stage0SampleBuffer(properties(url), registry, clock);
    }

    private static Stage0Sender sender(String url, Stage0SampleBuffer buffer, MutableClock clock,
                                       SimpleMeterRegistry registry, int readTimeoutMs) {
        RestTemplate restTemplate = RestClientConfig.stage0RestTemplate(new RestTemplateBuilder(), 1_000, readTimeoutMs);
        return new Stage0Sender(properties(url), buffer, restTemplate, new ObjectMapper(), registry,
                sensorProperties(), clock);
    }

    private static String urlOf(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

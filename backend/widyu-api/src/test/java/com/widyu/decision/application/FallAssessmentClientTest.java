package com.widyu.decision.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.widyu.global.config.RestClientConfig;
import com.widyu.global.properties.AiProperties;
import com.widyu.global.properties.SensorProperties;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.web.client.HttpClientErrorException;

/**
 * 실제 HTTP로 넘어짐 판정 클라이언트를 확인한다(LLD-0221 3.4). JDK 내장 서버를 임의 포트에 띄운다. 판정 결과로 사건을 열므로
 * 200이 아닌 응답, 리다이렉트, 판정 칸이 없는 본문을 판정으로 읽지 않아야 한다.
 */
@DisplayName("넘어짐 판정 HTTP 클라이언트 실제 호출 테스트(LLD-0221)")
class FallAssessmentClientTest {

    private static final String ALERT_BODY = "{\"decision\":\"ALERT\",\"decider_id\":\"widyu-ai-fall\","
            + "\"decider_version\":\"emerg-v2\",\"severity\":\"band60\",\"trigger_path\":\"emerg_layer\"}";

    @Test
    @DisplayName("넘어짐 판정 주소가 있으면 심박 판정 주소 대신 그 주소의 /api/fall을 부르고 판정을 읽는다")
    void 넘어짐_판정_주소가_있으면_그_주소를_부른다() throws Exception {
        // given
        HttpServer server = server();
        server.createContext("/api/fall", exchange -> respond(exchange, 200, ALERT_BODY));
        server.start();
        try {
            FallAssessmentClient client = client("http://127.0.0.1:1", urlOf(server) + "/");

            // when
            FallAssessmentClient.Result result = client.assess(Map.of("user_id", "1"));

            // then
            assertThat(result.decision()).isEqualTo("ALERT");
            assertThat(result.severity()).isEqualTo("band60");
            assertThat(result.triggerPath()).isEqualTo("emerg_layer");
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("넘어짐 판정 주소가 비어 있으면 심박 판정과 같은 ai.server.url을 부른다")
    void 넘어짐_판정_주소가_비어_있으면_심박_판정_주소를_부른다() throws Exception {
        // given
        HttpServer server = server();
        server.createContext("/api/fall", exchange -> respond(exchange, 200, ALERT_BODY));
        server.start();
        try {
            FallAssessmentClient client = client(urlOf(server), " ");

            // when
            FallAssessmentClient.Result result = client.assess(Map.of("user_id", "1"));

            // then
            assertThat(result.decision()).isEqualTo("ALERT");
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("판정 경로가 302로 옮겨 가면 옮겨 간 곳의 위급 응답을 부르지 않고 실패로 끝난다")
    void 리다이렉트를_따라가지_않고_실패로_끝난다() throws Exception {
        // given
        AtomicInteger movedCalls = new AtomicInteger();
        HttpServer server = server();
        server.createContext("/api/fall", exchange -> {
            exchange.getResponseHeaders().add("Location", "/moved");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/moved", exchange -> {
            movedCalls.incrementAndGet();
            respond(exchange, 200, ALERT_BODY);
        });
        server.start();
        try {
            FallAssessmentClient client = client(urlOf(server), "");

            // when & then
            assertThatThrownBy(() -> client.assess(Map.of("user_id", "1")))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(movedCalls.get()).isZero();
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("200이 아닌 2xx 응답은 본문이 위급이어도 판정으로 읽지 않는다")
    void 이백이_아닌_응답은_판정으로_읽지_않는다() throws Exception {
        // given
        HttpServer server = server();
        server.createContext("/api/fall", exchange -> respond(exchange, 202, ALERT_BODY));
        server.start();
        try {
            FallAssessmentClient client = client(urlOf(server), "");

            // when & then
            assertThatThrownBy(() -> client.assess(Map.of("user_id", "1")))
                    .isInstanceOf(IllegalArgumentException.class);
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("옛 판정 서버 이미지라 /api/fall이 404면 HTTP 오류로 끝난다")
    void 판정_경로가_없으면_404_오류로_끝난다() throws Exception {
        // given
        HttpServer server = server();
        server.createContext("/api/hr", exchange -> respond(exchange, 200, "{}"));
        server.start();
        try {
            FallAssessmentClient client = client(urlOf(server), "");

            // when & then
            assertThatThrownBy(() -> client.assess(Map.of("user_id", "1")))
                    .isInstanceOf(HttpClientErrorException.NotFound.class);
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("200이어도 판정 칸이 없는 본문은 판정으로 읽지 않는다")
    void 판정_칸이_없는_본문은_판정으로_읽지_않는다() throws Exception {
        // given
        HttpServer server = server();
        server.createContext("/api/fall", exchange -> respond(exchange, 200, "{\"error\":\"Need JSON request\"}"));
        server.start();
        try {
            FallAssessmentClient client = client(urlOf(server), "");

            // when & then
            assertThatThrownBy(() -> client.assess(Map.of("user_id", "1")))
                    .isInstanceOf(IllegalArgumentException.class);
        } finally {
            server.stop(0);
        }
    }

    private FallAssessmentClient client(String aiServerUrl, String fallUrl) {
        SensorProperties sensorProperties = new SensorProperties(32_768, null, null,
                new SensorProperties.FallAi(true, fallUrl, "/api/fall", 300, 15, 60, 300, "server", "v1"),
                null, null, null, null);
        return new FallAssessmentClient(RestClientConfig.stage0RestTemplate(new RestTemplateBuilder(), 1_000, 2_000),
                new AiProperties(new AiProperties.Server(aiServerUrl), false), sensorProperties);
    }

    private HttpServer server() throws IOException {
        return HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    }

    private String urlOf(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }
}

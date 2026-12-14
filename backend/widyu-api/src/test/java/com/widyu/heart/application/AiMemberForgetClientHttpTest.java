package com.widyu.heart.application;

import static com.widyu.heart.application.Stage0Fixture.MEMBER_ID;
import static com.widyu.heart.application.Stage0Fixture.NOW_MS;
import static com.widyu.heart.application.Stage0Fixture.micros;
import static com.widyu.heart.application.Stage0Fixture.properties;
import static com.widyu.heart.application.Stage0Fixture.sensorProperties;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.widyu.global.config.RestClientConfig;
import com.widyu.global.properties.AiProperties;
import com.widyu.heart.application.AiMemberForgetClient.ForgetRequest;
import com.widyu.heart.application.AiMemberForgetClient.Result;
import com.widyu.heart.application.Stage0Fixture.MutableClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.web.client.RestTemplate;

/**
 * 실제 HTTP로 판정 서버 회원 삭제 호출을 확인한다(LLD-0225 7절). JDK 내장 서버 하나에 ver3, ver2 삭제 경로를 함께 띄운다.
 */
@DisplayName("판정 서버 회원 삭제 호출 테스트(LLD-0225)")
class AiMemberForgetClientHttpTest {

    private static final String VER3_OK = "{\"ok\":true,\"state_in_memory\":false,\"state_files\":0,\"deleted_rows\":{},"
            + "\"pseudonymized_rows\":0}";
    private static final String VER2_OK = "{\"ok\":true,\"model_in_memory\":false,\"deleted_rows\":{},"
            + "\"pseudonymized_rows\":0}";

    @Test
    @DisplayName("두 판정 서버가 삭제 응답을 주면 지웠다고 답하고 회원 번호와 가명 사본 여부를 싣고 ver3 버퍼 항목을 지운다")
    void 두_판정_서버가_지우면_지웠다고_답하고_ver3_버퍼를_지운다() throws Exception {
        // given
        Recorder recorder = new Recorder();
        HttpServer server = server(recorder, Map.of(
                AiMemberForgetClient.VER3_FORGET_PATH, new Reply(200, VER3_OK),
                AiMemberForgetClient.VER2_FORGET_PATH, new Reply(200, VER2_OK)));
        try {
            Stage0SampleBuffer buffer = buffer(urlOf(server));
            buffer.addLocation(MEMBER_ID, NOW_MS - 20_000L, 1.0, 5.0);
            AiMemberForgetClient client = client(urlOf(server), urlOf(server), buffer);

            // when
            Result result = client.forget(MEMBER_ID, () -> Optional.of(true));

            // then
            assertThat(result).isEqualTo(Result.DELETED);
            assertThat(recorder.paths).containsExactly(AiMemberForgetClient.VER3_FORGET_PATH, AiMemberForgetClient.VER2_FORGET_PATH);
            ObjectMapper mapper = new ObjectMapper();
            assertThat(mapper.readTree(recorder.bodies.get(AiMemberForgetClient.VER3_FORGET_PATH)))
                    .isEqualTo(mapper.readTree("{\"member_id\":\"7\",\"keep_pseudonymized\":true}"));
            assertThat(mapper.readTree(recorder.bodies.get(AiMemberForgetClient.VER2_FORGET_PATH)))
                    .isEqualTo(mapper.readTree("{\"user_id\":\"7\",\"keep_pseudonymized\":true}"));
            assertThat(buffer.snapshot(MEMBER_ID, micros(NOW_MS))).isNull();
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("ver2에 삭제 입구가 없어 404면 미룬다")
    void ver2가_404면_미룬다() throws Exception {
        // given: 경로를 등록하지 않으면 JDK 서버가 404로 답한다
        Recorder recorder = new Recorder();
        HttpServer server = server(recorder, Map.of(AiMemberForgetClient.VER3_FORGET_PATH, new Reply(200, VER3_OK)));
        try {
            AiMemberForgetClient client = client(urlOf(server), urlOf(server), buffer(urlOf(server)));

            // when
            Result result = client.forget(MEMBER_ID, () -> Optional.of(false));

            // then
            assertThat(result).isEqualTo(Result.DEFERRED);
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("ver3 삭제 경로가 302로 옮겨 가면 따라가지 않고 미루며 ver2를 부르지 않는다")
    void ver3가_리다이렉트면_따라가지_않고_ver2를_부르지_않는다() throws Exception {
        // given
        Recorder recorder = new Recorder();
        HttpServer server = server(recorder, Map.of(
                AiMemberForgetClient.VER3_FORGET_PATH, new Reply(302, null),
                "/moved", new Reply(200, VER3_OK),
                AiMemberForgetClient.VER2_FORGET_PATH, new Reply(200, VER2_OK)));
        try {
            AiMemberForgetClient client = client(urlOf(server), urlOf(server), buffer(urlOf(server)));

            // when
            Result result = client.forget(MEMBER_ID, () -> Optional.of(false));

            // then
            assertThat(result).isEqualTo(Result.DEFERRED);
            assertThat(recorder.paths).containsExactly(AiMemberForgetClient.VER3_FORGET_PATH);
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("200이어도 본문이 삭제 응답이 아니면 미룬다")
    void 본문이_삭제_응답이_아니면_미룬다() throws Exception {
        for (String body : List.of("{\"ok\":false}", "{\"ok\":\"true\"}", "{\"status\":\"up\"}", "[true]",
                VER2_OK + "{}", "<html></html>", "")) {
            // given
            HttpServer server = server(new Recorder(), Map.of(AiMemberForgetClient.VER2_FORGET_PATH, new Reply(200, body)));
            try {
                AiMemberForgetClient client = client("", urlOf(server), buffer(""));

                // when
                Result result = client.forget(MEMBER_ID, () -> Optional.of(false));

                // then
                assertThat(result).as(body).isEqualTo(Result.DEFERRED);
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    @DisplayName("ver3 주소가 비어 있으면 ver3를 부르지 않고 ver2 결과만 본다")
    void ver3_주소가_없으면_ver2만_부른다() throws Exception {
        // given
        Recorder recorder = new Recorder();
        HttpServer server = server(recorder, Map.of(
                AiMemberForgetClient.VER3_FORGET_PATH, new Reply(500, "{}"),
                AiMemberForgetClient.VER2_FORGET_PATH, new Reply(200, VER2_OK)));
        try {
            AiMemberForgetClient client = client("", urlOf(server), buffer(""));

            // when
            Result result = client.forget(MEMBER_ID, () -> Optional.of(false));

            // then
            assertThat(result).isEqualTo(Result.DELETED);
            assertThat(recorder.paths).containsExactly(AiMemberForgetClient.VER2_FORGET_PATH);
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("ver3가 오류로 답하면 미루고 ver2를 부르지 않는다")
    void ver3가_오류면_ver2를_부르지_않는다() throws Exception {
        // given
        Recorder recorder = new Recorder();
        HttpServer server = server(recorder, Map.of(
                AiMemberForgetClient.VER3_FORGET_PATH, new Reply(500, "{\"error\":\"internal error: OSError\"}"),
                AiMemberForgetClient.VER2_FORGET_PATH, new Reply(200, VER2_OK)));
        try {
            AiMemberForgetClient client = client(urlOf(server), urlOf(server), buffer(urlOf(server)));

            // when
            Result result = client.forget(MEMBER_ID, () -> Optional.of(false));

            // then
            assertThat(result).isEqualTo(Result.DEFERRED);
            assertThat(recorder.paths).containsExactly(AiMemberForgetClient.VER3_FORGET_PATH);
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("판정 서버에 연결할 수 없으면 미룬다")
    void 연결할_수_없으면_미룬다() throws Exception {
        // given: 띄웠다 내린 서버의 포트는 연결이 거절된다
        HttpServer server = server(new Recorder(), Map.of());
        String url = urlOf(server);
        server.stop(0);
        AiMemberForgetClient client = client("", url, buffer(""));

        // when
        Result result = client.forget(MEMBER_ID, () -> Optional.of(false));

        // then
        assertThat(result).isEqualTo(Result.DEFERRED);
    }

    @Test
    @DisplayName("ver2 주소가 상대 경로처럼 잘못된 꼴이면 예외를 내지 않고 미룬다")
    void 주소가_잘못된_꼴이면_미룬다() {
        // given
        AiMemberForgetClient client = client("", "ver2-relative", buffer(""));

        // when
        Result result = client.forget(MEMBER_ID, () -> Optional.of(false));

        // then
        assertThat(result).isEqualTo(Result.DEFERRED);
    }

    @Test
    @DisplayName("송신 잠금을 기다리는 동안 대상에서 빠진 회원은 두 서버를 부르지 않고 버퍼를 남기며 건너뛴다")
    void 송신_잠금을_기다리는_동안_대상에서_빠지면_부르지_않고_버퍼를_남긴다() throws Exception {
        // given
        Recorder recorder = new Recorder();
        HttpServer server = server(recorder, Map.of(
                AiMemberForgetClient.VER3_FORGET_PATH, new Reply(200, VER3_OK),
                AiMemberForgetClient.VER2_FORGET_PATH, new Reply(200, VER2_OK)));
        try {
            Stage0SampleBuffer buffer = buffer(urlOf(server));
            buffer.addLocation(MEMBER_ID, NOW_MS - 20_000L, 1.0, 5.0);
            Stage0Sender sender = sender(urlOf(server), buffer);
            AiMemberForgetClient client = client(urlOf(server), urlOf(server), buffer, sender);
            AtomicReference<Optional<Boolean>> keepIfDue = new AtomicReference<>(Optional.of(true));

            // when: 잠금을 기다리는 동안 관리자가 회원을 되살렸다
            Result result = forgetWhileSendingHeld(client, sender, keepIfDue::get,
                    () -> keepIfDue.set(Optional.empty()));

            // then
            assertThat(result).isEqualTo(Result.SKIPPED);
            assertThat(recorder.paths).isEmpty();
            assertThat(buffer.snapshot(MEMBER_ID, micros(NOW_MS)).rows(Stage0SampleBuffer.Stream.GPS)).hasSize(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("송신 잠금을 기다리는 동안 동의가 철회되면 두 서버 모두 바뀐 값으로 부른다")
    void 송신_잠금을_기다리는_동안_동의가_바뀌면_바뀐_값으로_부른다() throws Exception {
        // given
        Recorder recorder = new Recorder();
        HttpServer server = server(recorder, Map.of(
                AiMemberForgetClient.VER3_FORGET_PATH, new Reply(200, VER3_OK),
                AiMemberForgetClient.VER2_FORGET_PATH, new Reply(200, VER2_OK)));
        try {
            Stage0SampleBuffer buffer = buffer(urlOf(server));
            Stage0Sender sender = sender(urlOf(server), buffer);
            AiMemberForgetClient client = client(urlOf(server), urlOf(server), buffer, sender);
            AtomicReference<Optional<Boolean>> keepIfDue = new AtomicReference<>(Optional.of(true));

            // when: 잠금을 기다리는 동안 관리자가 선택 동의 5번을 철회했다
            Result result = forgetWhileSendingHeld(client, sender, keepIfDue::get,
                    () -> keepIfDue.set(Optional.of(false)));

            // then
            assertThat(result).isEqualTo(Result.DELETED);
            ObjectMapper mapper = new ObjectMapper();
            assertThat(mapper.readTree(recorder.bodies.get(AiMemberForgetClient.VER3_FORGET_PATH))
                    .get("keep_pseudonymized").booleanValue()).isFalse();
            assertThat(mapper.readTree(recorder.bodies.get(AiMemberForgetClient.VER2_FORGET_PATH))
                    .get("keep_pseudonymized").booleanValue()).isFalse();
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("삭제 요청 객체의 문자열에는 회원 번호와 동의 값이 없고 JSON 칸은 서버별 이름 그대로다")
    void 삭제_요청_객체의_문자열에는_회원_번호와_동의_값이_없다() throws Exception {
        // given
        ForgetRequest ver3 = ForgetRequest.ver3(123_456_789L, true);
        ForgetRequest ver2 = ForgetRequest.ver2(123_456_789L, false);

        // when
        String text = ver3 + " " + ver2;

        // then
        assertThat(text).doesNotContain("123456789", "true", "false");
        ObjectMapper mapper = new ObjectMapper();
        assertThat(mapper.readTree(mapper.writeValueAsString(ver3)))
                .isEqualTo(mapper.readTree("{\"member_id\":\"123456789\",\"keep_pseudonymized\":true}"));
        assertThat(mapper.readTree(mapper.writeValueAsString(ver2)))
                .isEqualTo(mapper.readTree("{\"user_id\":\"123456789\",\"keep_pseudonymized\":false}"));
    }

    @Test
    @DisplayName("ver2 주소가 file: 처럼 HTTP가 아니면 예외를 내지 않고 미룬다")
    void HTTP가_아닌_주소면_미룬다() {
        // given
        AiMemberForgetClient client = client("", "file:///tmp/ai", buffer(""));

        // when
        Result result = client.forget(MEMBER_ID, () -> Optional.of(false));

        // then
        assertThat(result).isEqualTo(Result.DEFERRED);
    }

    private static Stage0SampleBuffer buffer(String ver3Url) {
        return new Stage0SampleBuffer(properties(ver3Url), new SimpleMeterRegistry(), new MutableClock(NOW_MS));
    }

    private static AiMemberForgetClient client(String ver3Url, String ver2Url, Stage0SampleBuffer buffer) {
        return client(ver3Url, ver2Url, buffer, sender(ver3Url, buffer));
    }

    private static Stage0Sender sender(String ver3Url, Stage0SampleBuffer buffer) {
        return new Stage0Sender(properties(ver3Url), buffer, restTemplate(), new ObjectMapper(),
                new SimpleMeterRegistry(), sensorProperties(), new MutableClock(NOW_MS));
    }

    private static AiMemberForgetClient client(String ver3Url, String ver2Url, Stage0SampleBuffer buffer,
                                               Stage0Sender sender) {
        return new AiMemberForgetClient(new AiProperties(new AiProperties.Server(ver2Url), false),
                properties(ver3Url), sender, buffer, restTemplate(), new ObjectMapper());
    }

    private static RestTemplate restTemplate() {
        return RestClientConfig.stage0RestTemplate(new RestTemplateBuilder(), 1_000, 2_000);
    }

    /**
     * 송신 주기가 잠금을 쥔 상태를 흉내 낸다. 다른 스레드의 삭제 호출이 잠금을 기다리는(BLOCKED) 동안 whileWaiting을 실행하고
     * 잠금을 놓은 뒤 결과를 돌려준다.
     */
    private static Result forgetWhileSendingHeld(AiMemberForgetClient client, Stage0Sender sender,
                                                 Supplier<Optional<Boolean>> keepIfDue, Runnable whileWaiting)
            throws InterruptedException {
        AtomicReference<Result> result = new AtomicReference<>();
        Thread caller = new Thread(() -> result.set(client.forget(MEMBER_ID, keepIfDue)));
        synchronized (sender) {
            caller.start();
            long deadline = System.currentTimeMillis() + 5_000L;
            while (caller.getState() != Thread.State.BLOCKED && System.currentTimeMillis() < deadline) {
                Thread.sleep(5L);
            }
            assertThat(caller.getState()).isEqualTo(Thread.State.BLOCKED);
            whileWaiting.run();
        }
        caller.join(5_000L);
        return result.get();
    }

    private static HttpServer server(Recorder recorder, Map<String, Reply> replies) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        replies.forEach((path, reply) -> server.createContext(path, exchange -> {
            recorder.paths.add(path);
            recorder.bodies.put(path, new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            if (reply.status() == 302) {
                exchange.getResponseHeaders().add("Location", "/moved");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
                return;
            }
            respond(exchange, reply.status(), reply.body());
        }));
        server.start();
        return server;
    }

    private static String urlOf(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        if (bytes.length == 0) {
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
            return;
        }
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private record Reply(int status, String body) {
    }

    private static final class Recorder {
        private final List<String> paths = new CopyOnWriteArrayList<>();
        private final Map<String, String> bodies = new ConcurrentHashMap<>();
    }
}

package com.widyu.fcm.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.widyu.fcm.dto.FcmSendDto;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.actuate.health.Status;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.io.DefaultResourceLoader;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assumptions.assumeThat;

@ExtendWith(OutputCaptureExtension.class)
class FirebaseCredentialsTest {
    private static final String LOG_TAG = "[FCM_CREDENTIALS]";

    @TempDir
    Path directory;

    @Test
    @DisplayName("키 파일이 없으면 상태 확인이 DOWN이고 원인을 ERROR로 남긴다")
    void 키_파일이_없으면_상태_확인이_DOWN이다(CapturedOutput output) {
        // given
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        FirebaseCredentials credentials = credentials(directory.resolve("missing.json"), registry);

        // when
        Status status = new FirebaseCredentialsHealthIndicator(credentials).health().getStatus();

        // then
        assertThat(status).isEqualTo(Status.DOWN);
        assertThat(failures(registry, "key_file")).isEqualTo(1);
        assertThat(output).contains("ERROR", LOG_TAG + " Reason=key_file", "missing.json", "FileNotFoundException");
    }

    @Test
    @DisplayName("키 파일을 읽을 권한이 없으면 상태 확인이 DOWN이고 권한 문제임을 ERROR로 남긴다")
    void 키_파일을_읽을_수_없으면_상태_확인이_DOWN이다(CapturedOutput output) throws Exception {
        // given
        Path key = serviceAccount("http://127.0.0.1:1/token");
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("---------"));
        assumeThat(Files.isReadable(key)).as("root는 권한과 관계없이 읽는다").isFalse();

        // when
        Status status = new FirebaseCredentialsHealthIndicator(credentials(key, new SimpleMeterRegistry()))
                .health().getStatus();

        // then
        assertThat(status).isEqualTo(Status.DOWN);
        assertThat(output).contains(LOG_TAG + " Reason=key_file", "Permission denied");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "not json SECRET-PART", "{\"type\":\"service_account\",\"private_key\":\"SECRET-PART\"}",
            "{\"type\":\"service_account\",\"client_id\":\"1\",\"client_email\":\"a@b.c\",\"private_key_id\":\"k\","
                    + "\"private_key\":\"SECRET-PART\"}",
            "{\"type\":\"authorized_user\",\"client_id\":\"1\",\"client_secret\":\"SECRET-PART\","
                    + "\"refresh_token\":\"SECRET-PART\"}"})
    @DisplayName("키 파일 형식이 틀리면 상태 확인이 DOWN이고 파일 내용은 로그에 남기지 않는다")
    void 키_파일_형식이_틀리면_상태_확인이_DOWN이다(String content, CapturedOutput output) throws Exception {
        // given
        Path key = Files.writeString(directory.resolve("broken.json"), content);

        // when
        Status status = new FirebaseCredentialsHealthIndicator(credentials(key, new SimpleMeterRegistry()))
                .health().getStatus();

        // then
        assertThat(status).isEqualTo(Status.DOWN);
        assertThat(output).contains(LOG_TAG + " Reason=key_file").doesNotContain("SECRET-PART");
    }

    @Test
    @DisplayName("키 파일이 정상이면 Google에 요청하지 않고 상태 확인이 UP이다")
    void 키_파일이_정상이면_상태_확인이_UP이다(CapturedOutput output) throws Exception {
        // given
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = tokenServer(500, requests);
        try {
            Path key = serviceAccount(tokenUri(server));

            // when
            Status status = new FirebaseCredentialsHealthIndicator(credentials(key, new SimpleMeterRegistry()))
                    .health().getStatus();

            // then
            assertThat(status).isEqualTo(Status.UP);
            assertThat(requests).hasValue(0);
            assertThat(output).doesNotContain(LOG_TAG);
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("키 파일을 못 읽는 채로 발송을 반복하면 지표는 매번 세고 로그는 한 번만 남기며 재시도로 돌려준다")
    void 발송_중_키_파일_실패를_지표와_로그로_남긴다(CapturedOutput output) {
        // given
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        FirebaseProperties properties = properties(directory.resolve("missing.json"));
        FcmHttpTransport transport = new FcmHttpTransport(
                new FcmMessagingUrl("https://fcm.googleapis.com/v1/projects/test/messages:send"), new ObjectMapper(),
                new FirebaseCredentials(new DefaultResourceLoader(), properties, registry), properties,
                new NotificationContractValidator(false, registry));
        FcmSendDto message = FcmSendDto.builder().title("제목").content("본문").build();
        try {
            // when
            FcmTransport.Result first = transport.send("device-token", message);
            FcmTransport.Result second = transport.send("device-token", message);

            // then
            assertThat(first.retryable()).isTrue();
            assertThat(second.retryable()).isTrue();
            assertThat(failures(registry, "key_file")).isEqualTo(2);
            assertThat(output.getOut().split("\\[FCM_CREDENTIALS]", -1)).hasSize(2);
            assertThat(output).doesNotContain("device-token");
        } finally {
            transport.close();
        }
    }

    @ParameterizedTest
    @CsvSource({"400, token_rejected, ERROR", "503, token_unavailable, WARN"})
    @DisplayName("Google이 키를 거부하면 ERROR로, 일시적인 토큰 서버 오류면 WARN으로 구분해 남긴다")
    void 토큰_발급_실패를_이유별로_남긴다(int status, String reason, String level, CapturedOutput output) throws Exception {
        // given
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        HttpServer server = tokenServer(status, new AtomicInteger());
        try {
            FirebaseCredentials credentials = credentials(serviceAccount(tokenUri(server)), registry);

            // when
            Throwable thrown = catchThrowable(credentials::accessToken);

            // then
            assertThat(thrown).isInstanceOf(IOException.class);
            assertThat(failures(registry, reason)).isEqualTo(1);
            assertThat(output.getOut().lines().filter(line -> line.contains(LOG_TAG))).singleElement().asString()
                    .contains(level, "Reason=" + reason).doesNotContain("fcm@test", "invalid_grant");
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @CsvSource({"dev, true", "prod, true", "local, false", "test, false"})
    @DisplayName("키 파일이 없는 채로 기동하면 모든 프로필이 기동하고 상태 확인은 개발과 운영에만 붙는다")
    void 상태_확인은_개발과_운영에만_붙는다(String profile, boolean checked) {
        // given
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withInitializer(context -> context.getEnvironment().setActiveProfiles(profile))
                .withBean(SimpleMeterRegistry.class)
                .withBean(FirebaseProperties.class, () -> properties(directory.resolve("missing.json")))
                .withUserConfiguration(FirebaseCredentials.class, FirebaseCredentialsHealthIndicator.class);

        // when & then
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.containsBean("firebaseCredentialsHealthIndicator")).isEqualTo(checked);
        });
    }

    private static FirebaseCredentials credentials(Path key, SimpleMeterRegistry registry) {
        return new FirebaseCredentials(new DefaultResourceLoader(), properties(key), registry);
    }

    private static FirebaseProperties properties(Path key) {
        // 배포 환경의 FIREBASE_CONFIG_PATH와 같은 file: 형식이다.
        return new FirebaseProperties("file:" + key, new FirebaseProperties.Http(Duration.ofSeconds(10)));
    }

    private static double failures(SimpleMeterRegistry registry, String reason) {
        return registry.get("fcm.credentials.failure").tag("reason", reason).counter().count();
    }

    private static String tokenUri(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/token";
    }

    private static HttpServer tokenServer(int status, AtomicInteger requests) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            byte[] body = "{\"error\":\"invalid_grant\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return server;
    }

    /** 테스트가 만든 임시 키다. */
    private Path serviceAccount(String tokenUri) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        String privateKey = "-----BEGIN " + "PRIVATE KEY-----\n"
                + Base64.getMimeEncoder().encodeToString(generator.generateKeyPair().getPrivate().getEncoded())
                + "\n-----END " + "PRIVATE KEY-----\n";
        return Files.write(directory.resolve("key.json"), new ObjectMapper().writeValueAsBytes(Map.of(
                "type", "service_account", "project_id", "test", "private_key_id", "test-key",
                "private_key", privateKey, "client_email", "fcm@test.iam.gserviceaccount.com", "client_id", "1",
                "token_uri", tokenUri)));
    }
}

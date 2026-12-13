package com.widyu.heart.application;

import static com.widyu.heart.application.Stage0Fixture.acc;
import static com.widyu.heart.application.Stage0Fixture.deviceClock;
import static com.widyu.heart.application.Stage0Fixture.hr;
import static com.widyu.heart.application.Stage0Fixture.sensorProperties;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.widyu.global.properties.Stage0Properties;
import com.widyu.heart.application.Stage0Fixture.MutableClock;
import com.widyu.sensor.dto.request.SensorBatchRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.web.client.RestTemplate;

/**
 * 실제 ver3 컨테이너에 합성 표본을 보내 요청 계약을 확인한다(LLD-0220 7절 마지막 항목).
 * Spring 컨텍스트 없이 버퍼와 송신기를 직접 만들고, 시계를 옮겨 가며 주기를 손으로 돌린다.
 *
 * <pre>
 * docker build -t widyu-stage0-local &lt;WIDYU-ai&gt;/HearRate_ver3
 * docker run -d --name widyu-stage0-local -p 5001:5000 widyu-stage0-local
 * STAGE0_TEST_URL=http://localhost:5001 ./gradlew :backend:widyu-api:test --tests '*Stage0SenderContainerTest'
 * </pre>
 *
 * ver3는 입력 시각이 자기 시계 + 600초 이하여야 하므로 시계는 지금 기준으로 잡는다. 회원 번호는 실행마다 새로 정해
 * 컨테이너에 남은 상태와 섞이지 않게 한다.
 */
@EnabledIfEnvironmentVariable(named = "STAGE0_TEST_URL", matches = ".+")
@Tag("stage0-ai")
@DisplayName("실제 ver3 컨테이너 전송 확인")
class Stage0SenderContainerTest {

    private static final int ACC_HZ = 50;
    private static final int SECONDS = 90;
    private static final long CYCLE_MS = 5_000L;

    @Test
    @DisplayName("합성 표본을 주기마다 보내면 모두 200이고 판정 시각이 앞으로 가며 늦게 넣은 표본은 서버가 late로 뺀다")
    void 합성_표본을_주기마다_보내면_판정_시각이_앞으로_간다() throws Exception {
        // given
        String url = System.getenv("STAGE0_TEST_URL");
        Stage0Properties properties = new Stage0Properties(url, Duration.ofSeconds(15), Duration.ofSeconds(5));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        long startMs = (System.currentTimeMillis() / 1_000L) * 1_000L - (SECONDS + 30) * 1_000L;
        MutableClock clock = new MutableClock(startMs);
        Stage0SampleBuffer buffer = new Stage0SampleBuffer(properties, registry, clock);
        RestTemplate restTemplate = new RestTemplate();
        ObjectMapper objectMapper = new ObjectMapper();
        Stage0Sender sender = new Stage0Sender(properties, buffer, restTemplate, objectMapper, registry,
                sensorProperties(), clock);
        Long memberId = 900_000_000L + (System.currentTimeMillis() % 1_000_000L);

        // when: 1초마다 워치 묶음(가속 50개, 심박 1개)과 위치 하나를 넣고, 5초마다 송신 주기를 돈다
        for (int second = 0; second < SECONDS; second++) {
            long batchStartMs = startMs + second * 1_000L;
            clock.set(batchStartMs + 1_000L);
            buffer.addWatchImu(memberId, deviceClock(batchStartMs), oneSecondOfAcc(second), batchStartMs, true, null);
            buffer.addHeartRate(memberId, List.of(hr(70 + (second % 5), batchStartMs + 500L, "HIGH")), true, null);
            buffer.addLocation(memberId, batchStartMs + 200L, 0.8, 12.0);
            if ((second + 1) % (CYCLE_MS / 1_000L) == 0) {
                sender.sendCycle();
            }
        }
        double judgedBeforeLate = judgedUntil(restTemplate, objectMapper, url, memberId);
        // 이미 보낸 구간(시작 직후)의 심박을 늦게 넣는다
        buffer.addHeartRate(memberId, List.of(hr(80, startMs + 3_000L, "HIGH")), true, null);
        clock.set(startMs + (SECONDS + 20) * 1_000L);
        sender.sendCycle();
        double judgedAfter = judgedUntil(restTemplate, objectMapper, url, memberId);

        // then
        long success = registry.timer(Stage0Sender.REQUEST_METRIC, "outcome", "success").count();
        long notSuccess = registry.timer(Stage0Sender.REQUEST_METRIC, "outcome", "error").count()
                + registry.timer(Stage0Sender.REQUEST_METRIC, "outcome", "rejected").count()
                + registry.timer(Stage0Sender.REQUEST_METRIC, "outcome", "timeout").count();
        double accSent = registry.counter(Stage0SampleBuffer.SAMPLES_METRIC, "stream", "acc", "result", "sent")
                .count();
        double hrLate = registry.counter(Stage0SampleBuffer.SAMPLES_METRIC, "stream", "hr", "result", "late").count();
        double aiDropped = registry.counter(Stage0Sender.AI_DROPPED_METRIC).count();
        double unitWarnings = registry.counter(Stage0Sender.AI_WARNINGS_METRIC, "code", "acc_unit_suspect").count();
        System.out.printf("stage0 container: requests success=%d other=%d, accSent=%.0f, hrLate=%.0f, "
                        + "aiDropped=%.0f, accUnitWarnings=%.0f, judgedUntil %.3f -> %.3f (start %.3f)%n",
                success, notSuccess, accSent, hrLate, aiDropped, unitWarnings,
                judgedBeforeLate, judgedAfter, startMs / 1_000.0);

        assertThat(notSuccess).isZero();
        assertThat(success).isEqualTo(SECONDS / (CYCLE_MS / 1_000L) + 1);
        assertThat(accSent).isGreaterThan(60.0 * ACC_HZ);
        assertThat(judgedBeforeLate).isGreaterThan(startMs / 1_000.0 + 60.0);
        assertThat(judgedAfter).isGreaterThan(judgedBeforeLate);
        assertThat(aiDropped).isZero();
        assertThat(unitWarnings).isZero();
        assertThat(hrLate).isEqualTo(1.0);
    }

    /** 1초 치 50Hz 가속. 손목을 가볍게 흔드는 모양이라 크기 중앙값이 1g 근처다. */
    private static SensorBatchRequest.Axis oneSecondOfAcc(int second) {
        List<Long> dtNs = new ArrayList<>();
        List<List<Integer>> mg = new ArrayList<>();
        for (int i = 0; i < ACC_HZ; i++) {
            if (i > 0) {
                dtNs.add(20_000_000L);
            }
            double phase = 2 * Math.PI * (second * ACC_HZ + i) / 25.0;
            mg.add(List.of((int) Math.round(40 * Math.sin(phase)), (int) Math.round(30 * Math.cos(phase)), 1000));
        }
        // 기기 시계 기준점(경과 1,000,000,000ns)이 묶음 시작이다
        return acc("1000000000", dtNs, mg);
    }

    private static double judgedUntil(RestTemplate restTemplate, ObjectMapper objectMapper, String url,
                                      Long memberId) throws Exception {
        JsonNode health = objectMapper.readTree(restTemplate.getForObject(url + "/health", String.class));
        JsonNode status = health.path("member_status").path(memberId.toString());
        System.out.printf("stage0 health member=%s: %s%n", memberId, status);
        return status.path("judged_until").asDouble(Double.NaN);
    }
}

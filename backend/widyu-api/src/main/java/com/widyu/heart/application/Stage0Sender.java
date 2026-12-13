package com.widyu.heart.application;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.widyu.global.properties.SensorProperties;
import com.widyu.global.properties.Stage0Properties;
import com.widyu.heart.application.Stage0SampleBuffer.Snapshot;
import com.widyu.heart.application.Stage0SampleBuffer.Stream;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.net.SocketTimeoutException;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

/**
 * 회원별 버퍼를 ver3 {@code POST /api/stage0/ingest}로 보낸다(LLD-0220 5.2~5.6). 기록만 하고 응답의 판정은 쓰지 않는다.
 *
 * <p>ver3 주소가 있을 때만 전용 단일 스레드를 만든다. 공유 {@code @Scheduled} 스케줄러는 스레드 수가 CPU 수이고 FCM 발송이
 * 1초마다 같은 곳에서 돌아, ver3가 읽기 제한(10초)까지 걸리면 위급 알림 발송이 밀린다. ver3는 전역 잠금 하나로 회원을 한 명씩
 * 처리하므로 여러 스레드로 보내도 빨라지지 않는다.
 *
 * <p>회원마다 {@code max(보낸 until, 지금 − wait)}보다 이른 표본만 보낸다. ver3는 스트림마다 마지막으로 받은 시각보다 이른 표본을
 * 버리므로, 그보다 늦은 표본까지 보내면 대기 시간 안에 도착한 늦은 묶음이 버려진다.
 *
 * <p>ponytail: 송신 스레드 하나라 ver3가 응답하지 않으면 한 주기가 회원 수 × 10초까지 걸린다. 회원 수 × 평균 응답 시간이
 * interval을 넘으면 시간 초과 뒤 남은 회원 건너뛰기와 시작 회원 돌리기를 넣는다.
 */
@Slf4j
@Component
public class Stage0Sender {

    public static final String REQUEST_METRIC = "heart.stage0.request";
    public static final String AI_DROPPED_METRIC = "heart.stage0.ai.dropped";
    public static final String AI_WARNINGS_METRIC = "heart.stage0.ai.warnings";
    static final String INGEST_PATH = "/api/stage0/ingest";
    static final String FORGET_PATH = "/api/stage0/forget";
    /** 회원 시간대 칸이 없고 서버는 심박 시각을 Asia/Seoul로 환산한다. 한국 표준시는 일광 절약 시간이 없다. */
    static final int LOCAL_OFFSET_S = 32_400;
    private static final Set<String> KNOWN_WARNINGS = Set.of(
            "acc_unit_suspect", "fs_nominal_differs", "state_reset", "log_write_failed", "state_save_failed");
    private static final String OTHER_WARNING = "other";
    private static final long MICROS_PER_MILLI = 1_000L;
    private static final int HTTP_OK = 200;
    /** ver3 수집 응답에 늘 있는 키. 이 키가 있는 JSON 객체만 ver3가 반영한 응답으로 본다. */
    private static final String PROCESSED_UNTIL = "processed_until";

    private final Stage0Properties properties;
    private final Stage0SampleBuffer buffer;
    private final RestTemplate restTemplate;
    private final ObjectReader responseReader;
    private final MeterRegistry meterRegistry;
    private final SensorProperties sensorProperties;
    private final Clock clock;
    private ScheduledExecutorService executor;

    @Autowired
    public Stage0Sender(Stage0Properties properties, Stage0SampleBuffer buffer,
                        @Qualifier("stage0RestTemplate") RestTemplate restTemplate, ObjectMapper objectMapper,
                        MeterRegistry meterRegistry, SensorProperties sensorProperties) {
        this(properties, buffer, restTemplate, objectMapper, meterRegistry, sensorProperties, Clock.systemUTC());
    }

    Stage0Sender(Stage0Properties properties, Stage0SampleBuffer buffer, RestTemplate restTemplate,
                 ObjectMapper objectMapper, MeterRegistry meterRegistry, SensorProperties sensorProperties,
                 Clock clock) {
        this.properties = properties;
        this.buffer = buffer;
        this.restTemplate = restTemplate;
        // 첫 JSON 값 뒤에 내용이 더 붙은 본문({"processed_until":null}{} 등)은 ver3 응답이 아니다. 공용 매퍼 설정은 두고 읽기만 엄격히 한다.
        this.responseReader = objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.meterRegistry = meterRegistry;
        this.sensorProperties = sensorProperties;
        this.clock = clock;
    }

    @PostConstruct
    void start() {
        if (!properties.configured()) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "stage0-sender");
            thread.setDaemon(true);
            return thread;
        });
        long intervalMs = properties.interval().toMillis();
        executor.scheduleWithFixedDelay(this::sendCycle, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void stop() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    /** 송신 스레드를 만들었는지. ver3 주소가 비어 있으면 false다. */
    boolean running() {
        return executor != null && !executor.isShutdown();
    }

    /**
     * 회원마다 한 번씩 보낸다. {@code synchronized}라 한 회원의 요청이 끝나기 전에 같은 회원의 다음 요청이 나가지 않는다.
     * 예외를 밖으로 내지 않는다. 예약 실행기는 작업이 예외로 끝나면 다음 실행을 멈춘다.
     */
    synchronized void sendCycle() {
        for (Long memberId : buffer.memberIds()) {
            try {
                send(memberId);
                buffer.evictIfIdle(memberId);
            } catch (RuntimeException e) {
                log.warn("ver3 송신 주기 오류: memberId={}, errorType={}", memberId, e.getClass().getSimpleName());
            }
        }
    }

    private void send(Long memberId) {
        long cutoffMicros = (clock.millis() - properties.waitTime().toMillis()) * MICROS_PER_MILLI;
        // 시간 초과 뒤 재시도도 스냅숏을 새로 뜬다. 지우지 않은 표본은 버퍼에 남아 다음 요청들에 다시 실리고, ver3가 앞 요청을
        // 이미 반영했다면 그 until(내려가지 않는다) 앞 표본은 ver3가 dropped로 버린다. 앞 스냅숏을 보관해 그대로 다시 보내도
        // 결과가 같아 상태를 늘리지 않는다(LLD-0220 5.4).
        Snapshot snapshot = buffer.snapshot(memberId, cutoffMicros);
        if (snapshot == null) {
            return;
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        Stage0Request body = Stage0Request.of(memberId, snapshot, sensorProperties.config().accFsHz());
        Timer.Sample sample = Timer.start(meterRegistry);
        String outcome = "error";
        try {
            ResponseEntity<String> response =
                    restTemplate.postForEntity(ingestUrl(), new HttpEntity<>(body, headers), String.class);
            // 200이고 본문이 ver3 수집 응답일 때만 반영으로 본다. 202 같은 다른 2xx와 3xx는 ver3가 반영했다는 뜻이 아니다.
            // stage0RestTemplate은 리다이렉트를 따라가지 않아 3xx가 상태 코드로 여기 온다. 주소를 다른 서버로 잘못 준
            // 경우의 200은 본문으로 가린다. 아니면 표본과 until을 남겨 다시 보낸다.
            int status = response.getStatusCode().value();
            JsonNode ingestResponse = ingestResponseOf(response.getBody());
            if (status != HTTP_OK || ingestResponse == null) {
                log.warn("ver3 예상 밖 응답: memberId={}, status={}, responseLength={}",
                        memberId, status, lengthOf(response.getBody()));
                return;
            }
            outcome = "success";
            buffer.acknowledge(memberId, snapshot);
            recordResponse(ingestResponse);
        } catch (HttpClientErrorException.BadRequest e) {
            // 400 본문의 reason에는 어긋난 값이 그대로 들어 있어 남기지 않는다.
            outcome = "rejected";
            buffer.reject(memberId, snapshot);
            log.warn("ver3 요청 거절: memberId={}, status=400", memberId);
        } catch (RestClientException e) {
            outcome = classifyFailure(e);
            log.warn("ver3 호출 실패: memberId={}, outcome={}, exception={}, cause={}",
                    memberId, outcome, e.getClass().getSimpleName(), causeName(e));
        } finally {
            sample.stop(Timer.builder(REQUEST_METRIC).tag("outcome", outcome).register(meterRegistry));
        }
    }

    /**
     * 탈퇴 30일 삭제 때 ver3 {@code POST /api/stage0/forget}을 부른다(LLD-0225). 송신 주기와 같은 잠금 안에서 그 회원의 버퍼
     * 항목을 먼저 지운다. 그래야 보내는 중이던 수집 요청이 삭제 뒤에 도착하거나, 실패해 버퍼에 남은 표본이 다음 주기에 다시 가서
     * ver3에 그 회원 상태를 새로 만드는 일이 없다. 응답 판단은 호출자({@link AiMemberForgetClient})가 한다.
     */
    synchronized ResponseEntity<String> forget(Long memberId, boolean keepPseudonymized) {
        buffer.remove(memberId);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        Map<String, Object> body = Map.of("member_id", memberId.toString(), "keep_pseudonymized", keepPseudonymized);
        return restTemplate.postForEntity(urlOf(properties.url(), FORGET_PATH), new HttpEntity<>(body, headers),
                String.class);
    }

    private String ingestUrl() {
        return urlOf(properties.url(), INGEST_PATH);
    }

    /** 주소 끝의 공백과 {@code /}를 떼고 경로를 붙인다. */
    static String urlOf(String base, String path) {
        String trimmed = base.strip();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed + path;
    }

    /**
     * ver3 수집 응답이면 그 JSON을, 아니면 null을 돌려준다. ver3의 200 본문은 늘 {@code processed_until} 키를 가진 JSON
     * 객체다(값은 null일 수 있다, ver3 {@code app.py _response}). 본문 없음, JSON 아님, 객체 아님, 키 없음은 모두 null이다.
     * 본문이 깨져 온 진짜 ver3 응답이면 같은 표본을 다시 보내고 ver3가 {@code dropped}로 버린다(두 번 판정되지 않는다).
     */
    private JsonNode ingestResponseOf(String body) {
        if (body == null) {
            return null;
        }
        JsonNode root;
        try {
            root = responseReader.readTree(body);
        } catch (JsonProcessingException e) {
            return null;
        }
        if (root == null || !root.isObject() || !root.has(PROCESSED_UNTIL)) {
            return null;
        }
        return root;
    }

    /** 응답에서 늦게 와 버린 수와 경고 코드만 읽는다. 판정 결과는 쓰지 않고 본문을 로그에 남기지 않는다. */
    private void recordResponse(JsonNode root) {
        JsonNode droppedNow = root.path("dropped_now");
        if (droppedNow.isNumber() && droppedNow.asLong() > 0) {
            meterRegistry.counter(AI_DROPPED_METRIC).increment(droppedNow.asLong());
        }
        for (JsonNode warning : root.path("warnings")) {
            meterRegistry.counter(AI_WARNINGS_METRIC, "code", warningTag(warning.path("code").asText())).increment();
        }
    }

    private static String warningTag(String code) {
        if (KNOWN_WARNINGS.contains(code)) {
            return code;
        }
        return OTHER_WARNING;
    }

    /** {@code heart.ai.request}와 같은 분류다. 원인 사슬에 소켓 시간 초과가 있으면 timeout이다. */
    private static String classifyFailure(RestClientException exception) {
        Throwable cause = exception;
        while (cause != null) {
            if (cause instanceof SocketTimeoutException) {
                return "timeout";
            }
            cause = cause.getCause();
        }
        return "error";
    }

    private static String causeName(Throwable throwable) {
        if (throwable.getCause() == null) {
            return "-";
        }
        return throwable.getCause().getClass().getSimpleName();
    }

    private static int lengthOf(String response) {
        if (response == null) {
            return 0;
        }
        return response.length();
    }

    /** ver3 요청 본문(LLD-0220 3.1). 행은 버퍼가 만든 JSON 행 그대로다. */
    private record Stage0Request(
            @JsonProperty("member_id") String memberId,
            double until,
            @JsonProperty("fs_nominal") double fsNominal,
            @JsonProperty("local_offset_s") int localOffsetS,
            List<List<Object>> acc,
            List<List<Object>> hr,
            List<List<Object>> worn,
            List<List<Object>> gps
    ) {

        private static Stage0Request of(Long memberId, Snapshot snapshot, int fsNominal) {
            return new Stage0Request(memberId.toString(), snapshot.until(), fsNominal, LOCAL_OFFSET_S,
                    snapshot.rows(Stream.ACC), snapshot.rows(Stream.HR), snapshot.rows(Stream.WORN),
                    snapshot.rows(Stream.GPS));
        }

        /** RestTemplate은 DEBUG에서 요청 본문을 {@code toString()}으로 남긴다. 심박, 가속, 속도 값은 뺀다(#639). */
        @Override
        public String toString() {
            return "Stage0Request[memberId=" + memberId + ", until=" + until + ", acc=" + acc.size()
                    + ", hr=" + hr.size() + ", worn=" + worn.size() + ", gps=" + gps.size() + "]";
        }
    }
}

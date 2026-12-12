package com.widyu.heart.application;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.global.properties.AiProperties;
import com.widyu.heart.HeartRateStatus;
import com.widyu.heart.dto.request.AiHeartBaseline;
import com.widyu.heart.dto.request.HeartRateMeasurement;
import io.micrometer.core.annotation.Timed;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

@Slf4j
@Component
@RequiredArgsConstructor
public class HeartRateAnomalyDetector {

    private static final ZoneId HEART_RATE_ZONE = ZoneId.of("Asia/Seoul");
    // LocalDate.parse는 +02026-11-20 같은 확장 연도도 받으므로 계약 형식(YYYY-MM-DD)을 먼저 본다.
    private static final Pattern ISO_DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    private final RestTemplate aiRestTemplate;
    private final AiProperties aiProperties;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;
    private final HeartBaselineService heartBaselineService;

    /**
     * 측정값 1건을 AI에 전달하고 판정 결과를 반환한다.
     *
     * <p>기준 스위치가 켜져 있으면 그 회원의 저장된 본인 기준을 요청에 싣고, 응답에 온 기준을 저장한다(LLD-0208).
     * ponytail: 샘플마다 기준을 한 번 읽는다(UK로 최대 2행). 부담이 되면 배치에서 한 번 읽어 넘긴다.
     */
    @Timed("heart.ai.detection")
    public DetectionResult detect(Long memberId, HeartRateMeasurement measurement, String context) {
        return detect(memberId, measurement, context, true);
    }

    /**
     * {@code syncBaseline}이 false면 스위치와 관계없이 기준을 읽거나 쓰지 않는다. DB 장애로 저하 경로에 들어선 단건 판정이
     * 다시 DB를 기다려 Redis 위급 알림을 늦추지 않게 한다(ADR-0040, LLD-0208 5절).
     */
    @Timed("heart.ai.detection")
    public DetectionResult detect(
            Long memberId, HeartRateMeasurement measurement, String context, boolean syncBaseline) {
        long startedAt = System.nanoTime();
        Map<String, AiHeartBaseline> baselines = null;
        if (syncBaseline && aiProperties.baselineSyncEnabled()) {
            baselines = heartBaselineService.find(memberId);
        }
        AiHeartRateResponse response = requestAnalysis(memberId, measurement, context, baselines);
        HeartRateStatus status = parseStatus(response);
        boolean emergency = Boolean.TRUE.equals(response.alert()) && status == HeartRateStatus.EMERGENCY;

        logAnalysis(memberId, context, response, startedAt);
        if (baselines != null) {
            saveBaselines(memberId, baselines, response.baselines());
        }

        return new DetectionResult(status, emergency, response.level(), response.reason());
    }

    /**
     * 응답의 {@code baselines}는 형식이 틀려도 판정을 막지 않는다. 판정 필드와 따로 구간마다 읽어, 틀린 구간만 버리고
     * 나머지는 저장한다(LLD-0208 5절).
     */
    private void saveBaselines(Long memberId, Map<String, AiHeartBaseline> sent, JsonNode received) {
        if (received == null || received.isNull()) {
            return;
        }
        if (!received.isObject()) {
            log.warn("심박 본인 기준 응답 형식 오류: memberId={}", memberId);
            return;
        }
        Map<String, AiHeartBaseline> values = new HashMap<>();
        Iterator<Map.Entry<String, JsonNode>> fields = received.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            if (!isBaselineShape(field.getValue())) {
                log.warn("심박 본인 기준 응답 형식 오류: memberId={}", memberId);
                continue;
            }
            try {
                values.put(field.getKey(), objectMapper.convertValue(field.getValue(), AiHeartBaseline.class));
            } catch (IllegalArgumentException e) {
                log.warn("심박 본인 기준 응답 형식 오류: memberId={}, errorType={}",
                        memberId, e.getClass().getSimpleName());
            }
        }
        heartBaselineService.save(memberId, sent, values);
    }

    /**
     * 두 bpm은 JSON 숫자, {@code established_on}은 키가 있고 날짜 문자열이나 null이어야 한다. 따옴표로 감싼 숫자를
     * 바꿔 읽지 않고, 날짜 키가 빠진 응답이 저장된 날짜를 지우지 않게 한다(LLD-0208 3절).
     */
    private boolean isBaselineShape(JsonNode value) {
        if (value == null || !value.isObject()) {
            return false;
        }
        JsonNode establishedOn = value.get("established_on");
        if (establishedOn == null) {
            return false;
        }
        if (!establishedOn.isNull() && !(establishedOn.isTextual() && ISO_DATE.matcher(establishedOn.asText()).matches())) {
            return false;
        }
        return value.path("usual_bpm").isNumber() && value.path("spread_bpm").isNumber();
    }

    /**
     * AI 호출의 소요 시간과 누적 표본 수만 남긴다.
     * 판정 상태·이상 사유·기준선 출처는 개인 건강정보이므로 어느 레벨에도 남기지 않는다
     * (#639, 정책 1.6.7·완료기준 C9-6).
     */
    private void logAnalysis(
            Long memberId,
            String context,
            AiHeartRateResponse response,
            long startedAt
    ) {
        if (!log.isDebugEnabled()) {
            return;
        }

        long elapsedMillis = Duration.ofNanos(System.nanoTime() - startedAt).toMillis();
        log.debug(
                "심박 AI 판정: memberId={}, context={}, 소요={}ms, sampleCount={}",
                memberId,
                context,
                elapsedMillis,
                response.sampleCount()
        );
    }

    private AiHeartRateResponse requestAnalysis(
            Long memberId,
            HeartRateMeasurement measurement,
            String context,
            Map<String, AiHeartBaseline> baselines
    ) {
        String url = aiProperties.server().url() + "/api/hr";
        Timer.Sample sample = Timer.start(meterRegistry);
        String outcome = "error";
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            AiHeartRateRequest body = AiHeartRateRequest.of(memberId, measurement, context, baselines);
            HttpEntity<AiHeartRateRequest> request = new HttpEntity<>(body, headers);
            String result = aiRestTemplate.postForObject(url, request, String.class);
            AiHeartRateResponse response = parseResponse(result);
            parseStatus(response);
            outcome = "success";
            return response;
        } catch (RestClientException e) {
            outcome = classifyAiRequestFailure(e);
            log.error(
                    "AI 서버 호출 실패: url={}, exception={}, cause={}",
                    url,
                    e.getClass().getSimpleName(),
                    causeName(e));
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "AI 서버와의 통신에 실패했습니다. 잠시 후 다시 시도해주세요."
            );
        } finally {
            sample.stop(Timer.builder("heart.ai.request")
                    .tag("outcome", outcome)
                    .register(meterRegistry));
        }
    }

    private String causeName(Throwable throwable) {
        Throwable cause = throwable.getCause();
        if (cause == null) {
            return "-";
        }
        return cause.getClass().getSimpleName();
    }

    private String classifyAiRequestFailure(RestClientException exception) {
        Throwable cause = exception;
        while (cause != null) {
            if (cause instanceof SocketTimeoutException) {
                return "timeout";
            }
            cause = cause.getCause();
        }
        return "error";
    }

    private AiHeartRateResponse parseResponse(String jsonResponse) {
        try {
            AiHeartRateResponse response = objectMapper.readValue(jsonResponse, AiHeartRateResponse.class);
            // 본문이 JSON null이면 readValue가 null을 돌려준다. 필드가 빠진 응답과 같은 계약 위반이다.
            boolean alertPresent = response != null && response.alert() != null;
            boolean levelPresent = response != null && response.level() != null;
            if (!alertPresent || !levelPresent) {
                // 값과 본문은 남기지 않는다. 판정 단계도 건강정보다(#639, LLD-0222 3.2).
                log.error(
                        "AI 서버 응답 처리 실패: problem=MISSING_FIELD, alertPresent={}, levelPresent={}",
                        alertPresent,
                        levelPresent);
                throw invalidResponse();
            }
            return response;
        } catch (JsonProcessingException | IllegalArgumentException e) {
            log.error(
                    "AI 서버 응답 처리 실패: exception={}, responseLength={}",
                    e.getClass().getSimpleName(),
                    responseLength(jsonResponse));
            throw invalidResponse();
        }
    }

    private int responseLength(String jsonResponse) {
        if (jsonResponse == null) {
            return 0;
        }
        return jsonResponse.length();
    }

    private HeartRateStatus parseStatus(AiHeartRateResponse response) {
        return switch (response.level()) {
            case "NORMAL" -> HeartRateStatus.NORMAL;
            case "CAUTION" -> HeartRateStatus.CAUTION;
            case "EMERGENCY" -> HeartRateStatus.EMERGENCY;
            default -> {
                // 묶음 경로는 이 예외를 삼키므로 로그가 유일한 단서다. level 값은 남기지 않는다(LLD-0222 3.2).
                log.error("AI 서버 응답 처리 실패: problem=UNKNOWN_LEVEL, levelLength={}", response.level().length());
                throw invalidResponse();
            }
        };
    }

    private BusinessException invalidResponse() {
        return new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR, "AI 서버가 올바르지 않은 응답을 반환했습니다.");
    }

    /**
     * {@code level}·{@code reason}은 판정 기록 행에만 들어간다(ADR-0035 결정 2).
     * 로그·응답 DTO로 흘려보내지 않는다.
     */
    public record DetectionResult(HeartRateStatus status, boolean emergency, String level, String reason) {

        /** AI를 부르지 않은 결과. 착용이 확실하지 않은 심박이 이 값으로 저장된다(LLD-0126). */
        public static DetectionResult notAssessed() {
            return new DetectionResult(HeartRateStatus.UNKNOWN, false, null, null);
        }
    }

    /** {@code baselines}는 비어 있으면 키째 빠진다. 스위치가 꺼져 있으면 본문이 LLD-0019 계약 그대로다. */
    private record AiHeartRateRequest(
            @JsonProperty("user_id") String userId,
            Integer bpm,
            String context,
            Double timestamp,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, AiHeartBaseline> baselines
    ) {
        private static AiHeartRateRequest of(
                Long memberId,
                HeartRateMeasurement measurement,
                String context,
                Map<String, AiHeartBaseline> baselines
        ) {
            double timestamp = measurement.measuredAt()
                    .atZone(HEART_RATE_ZONE)
                    .toInstant()
                    .toEpochMilli() / 1000.0;
            return new AiHeartRateRequest(
                    memberId.toString(),
                    measurement.heartRate(),
                    context,
                    timestamp,
                    baselines
            );
        }

        /**
         * RestTemplate은 DEBUG에서 요청 본문을 {@code toString()}으로 남긴다. 심박 값과 본인 기준은 건강정보라 뺀다(#639).
         */
        @Override
        public String toString() {
            return "AiHeartRateRequest[userId=" + userId + ", context=" + context + "]";
        }
    }

    /**
     * 판정에 사용하는 필드는 {@code alert}, {@code level}이고 {@code sample_count}는 로그 관측용이다.
     * {@code reason}은 판정 사유(개인 건강정보)라 <b>받되 로그에 남기지 않는다</b> — 판정 기록 행이 유일한
     * 보관처다(#639에서 로그를 뺀 자리, ADR-0035 결정 2). {@code layer}·{@code baseline_source}는 계속 받지 않는다.
     * 영속화 범위는 LLD-0019를 따른다. {@code baselines}는 AI가 가진 본인 기준이고 형식 오류가 판정을 막지 않게
     * 트리로만 받는다(LLD-0208).
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record AiHeartRateResponse(
            Boolean alert,
            String level,
            String reason,
            @JsonProperty("sample_count") Integer sampleCount,
            JsonNode baselines
    ) {
    }
}

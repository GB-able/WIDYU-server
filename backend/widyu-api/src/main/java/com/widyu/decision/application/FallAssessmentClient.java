package com.widyu.decision.application;

import com.fasterxml.jackson.annotation.JsonValue;
import com.widyu.global.properties.AiProperties;
import com.widyu.global.properties.SensorProperties;
import java.util.Map;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

/**
 * 낙상 판정 서버 입구(LLD-0051 3절, LLD-0221 3.4).
 *
 * <p>주소는 {@code sensor.fall-ai.url}이 있으면 그것, 비어 있으면 심박 판정과 같은 {@code ai.server.url}이다. 200이 아닌 응답은
 * 판정으로 읽지 않는다. 4xx, 5xx는 {@link RestClientException}으로, 그 밖의 상태(리다이렉트를 따라가지 않아 오는 3xx, 202 등)와
 * 판정 칸이 없는 본문은 {@link IllegalArgumentException}으로 끝난다.
 */
@Component
public class FallAssessmentClient {

    private static final int HTTP_OK = 200;

    private final RestTemplate restTemplate;
    private final AiProperties aiProperties;
    private final SensorProperties sensorProperties;

    public FallAssessmentClient(@Qualifier("fallAiRestTemplate") RestTemplate restTemplate, AiProperties aiProperties,
                                SensorProperties sensorProperties) {
        this.restTemplate = restTemplate;
        this.aiProperties = aiProperties;
        this.sensorProperties = sensorProperties;
    }

    @SuppressWarnings("unchecked")
    public Result assess(Map<String, Object> body) throws RestClientException {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> entity = restTemplate.postForEntity(
                baseUrl() + sensorProperties.fallAi().path(), new HttpEntity<>(new Body(body), headers), Map.class);
        if (entity.getStatusCode().value() != HTTP_OK) {
            throw new IllegalArgumentException("fall AI status is not 200: " + entity.getStatusCode().value());
        }
        Map<String, Object> response = entity.getBody();
        if (response == null || !(response.get("decision") instanceof String decision)
                || !(response.get("decider_id") instanceof String deciderId)
                || !(response.get("decider_version") instanceof String deciderVersion)) {
            throw new IllegalArgumentException("fall AI response is invalid");
        }
        Object severity = response.get("severity");
        Object triggerPath = response.get("trigger_path");
        return new Result(decision, deciderId, deciderVersion,
                optionalString(severity), optionalString(triggerPath));
    }

    /**
     * 요청 본문을 감싼다. JSON은 안의 맵 그대로 나간다. RestTemplate은 DEBUG에서 요청 본문을 {@code toString()}으로 남기는데,
     * 맵을 그대로 넘기면 회원 번호와 가속, 기압, 심박 원값이 찍힌다(#639).
     */
    private record Body(@JsonValue Map<String, Object> fields) {

        @Override
        public String toString() {
            return "FallRequest[값 생략]";
        }
    }

    private String baseUrl() {
        String url = sensorProperties.fallAi().url();
        if (url == null || url.isBlank()) {
            return aiProperties.server().url();
        }
        String base = url.strip();
        if (base.endsWith("/")) {
            return base.substring(0, base.length() - 1);
        }
        return base;
    }

    private String optionalString(Object value) {
        if (value instanceof String string) {
            return string;
        }
        return null;
    }

    public record Result(String decision, String deciderId, String deciderVersion, String severity, String triggerPath) {}
}

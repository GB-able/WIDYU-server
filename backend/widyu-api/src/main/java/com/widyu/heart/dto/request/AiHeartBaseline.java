package com.widyu.heart.dto.request;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.widyu.heart.HeartBaseline;

/**
 * AI {@code POST /api/hr} 요청과 응답의 {@code baselines} 값 하나(LLD-0208 3절). 요청에는 저장된 기준을 싣고,
 * 응답에서는 AI가 가진 현재 기준을 받는다. {@code established_on}은 ISO 날짜 문자열이고 기준이 서기 전이면 null이다.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record AiHeartBaseline(
        @JsonProperty("usual_bpm") Double usualBpm,
        @JsonProperty("spread_bpm") Double spreadBpm,
        @JsonProperty("established_on") String establishedOn
) {

    public static AiHeartBaseline from(HeartBaseline baseline) {
        String establishedOn = null;
        if (baseline.getEstablishedOn() != null) {
            establishedOn = baseline.getEstablishedOn().toString();
        }
        return new AiHeartBaseline(baseline.getUsualBpm(), baseline.getSpreadBpm(), establishedOn);
    }
}

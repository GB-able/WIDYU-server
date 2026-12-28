package com.widyu.auth.dto.response;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

// 네이버 토큰 갱신 응답. 거절도 HTTP 200으로 오고 error에 이유가 담긴다
@JsonIgnoreProperties(ignoreUnknown = true)
public record NaverTokenResponse(
        @JsonProperty("access_token") String accessToken,
        String error,
        @JsonProperty("error_description") String errorDescription
) {
}

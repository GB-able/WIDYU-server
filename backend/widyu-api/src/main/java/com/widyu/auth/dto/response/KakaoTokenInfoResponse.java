package com.widyu.auth.dto.response;

import com.fasterxml.jackson.annotation.JsonProperty;

// 카카오 액세스 토큰 정보 조회 응답. app_id는 토큰을 발급한 앱 ID다
public record KakaoTokenInfoResponse(
        @JsonProperty("app_id") Long appId
) {
}

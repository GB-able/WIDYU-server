package com.widyu.global.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "oauth.kakao")
public record KakaoProperties(
        String clientId,
        String redirectUri,
        String adminKey,
        // 우리 카카오 앱 ID. 다른 앱에서 발급된 액세스 토큰을 거부하는 데 쓴다
        Long appId
) {

    // 앱 ID가 없으면 토큰 발급 앱을 확인할 수 없으므로 기동하지 않는다
    public KakaoProperties {
        if (appId == null) {
            throw new IllegalStateException("oauth.kakao.app-id(OAUTH_KAKAO_APP_ID)가 필요합니다.");
        }
    }
}

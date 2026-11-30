package com.widyu.global.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code baselineSyncEnabled}는 회원별 평소 심박 기준을 AI 요청에 싣고 응답의 기준을 저장하는 스위치다(LLD-0208).
 * 꺼져 있으면 요청 본문이 지금과 같고 응답의 기준도 읽지 않는다. AI가 새 필드를 받도록 배포한 뒤 켠다.
 */
@ConfigurationProperties(prefix = "ai")
public record AiProperties(
        Server server,
        boolean baselineSyncEnabled
) {
    public record Server(
            String url
    ) {}
}

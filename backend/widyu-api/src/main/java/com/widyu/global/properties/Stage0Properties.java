package com.widyu.global.properties;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 새 심박 판정 서버(ver3, 0단계)로 워치와 폰 원값을 보내는 설정(LLD-0220 3.3).
 * 켜고 끄는 스위치가 따로 없다. {@code url}이 비어 있으면 버퍼에 넣지 않고 보내지 않는다.
 *
 * @param url      ver3 주소. ver2({@code ai.server.url})와 다른 컨테이너다
 * @param waitTime 늦게 오는 묶음을 기다리는 시간. 보내는 {@code until}은 지금 − wait다
 * @param interval 송신 주기. 앞 주기가 끝난 뒤 이만큼 쉬고 다시 돈다
 */
@ConfigurationProperties(prefix = "ai.stage0")
public record Stage0Properties(String url, Duration waitTime, Duration interval) {

    public boolean configured() {
        return url != null && !url.isBlank();
    }
}

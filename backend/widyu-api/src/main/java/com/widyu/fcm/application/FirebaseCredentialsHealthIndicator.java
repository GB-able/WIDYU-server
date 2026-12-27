package com.widyu.fcm.application;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * 키 파일을 쓸 수 없으면 상태 확인을 DOWN으로 만들어 배포를 실패시킨다(LLD-0036 6절). 기동은 막지 않는다.
 * 운영 배포에는 자동 되돌리기가 없어, 기동을 막으면 푸시뿐 아니라 심박과 위치 수신까지 멈춘다.
 * Google 장애로 DOWN이 되지 않게 파일만 확인한다. 키 없이 띄우는 로컬과 테스트에는 적용하지 않는다.
 */
@Component
@Profile("dev | prod")
@RequiredArgsConstructor
class FirebaseCredentialsHealthIndicator implements HealthIndicator {
    private final FirebaseCredentials credentials;

    @Override
    public Health health() {
        try {
            credentials.load();
            return Health.up().build();
        } catch (IOException | RuntimeException exception) {
            // 원인은 FirebaseCredentials가 로그로 남긴다. 상태 확인은 공개 주소라 여기에 싣지 않는다.
            return Health.down().build();
        }
    }
}

package com.widyu.fcm.application;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/** @Import로 빈을 고르는 슬라이스 테스트에 strict 알림 계약 검증기를 준다(LLD-0198). */
@TestConfiguration
public class StrictContractValidatorConfig {

    @Bean
    NotificationContractValidator notificationContractValidator() {
        return new NotificationContractValidator(true, new SimpleMeterRegistry());
    }
}

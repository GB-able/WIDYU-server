package com.widyu.global.properties;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

@DisplayName("보관 기간 정리 설정 기본값 테스트")
class RetentionPurgePropertiesTest {

    /** 워치 30명이 24시간 착용할 때 하루에 쌓이는 심박 행(1초 1행). 가장 빨리 쌓이는 표다(LLD-0229 1절). */
    private static final long DAILY_HEART_ROWS_OF_30_WATCHES = 30 * 86_400L;

    @Test
    @DisplayName("상한을 지정하지 않으면 설정 파일이 있든 없든 워치 30명의 하루치보다 큰 같은 값을 쓰고 세기만 한다")
    void 상한을_지정하지_않으면_워치_30명의_하루치보다_큰_같은_값을_쓴다() {
        ApplicationContextRunner withoutFile = new ApplicationContextRunner().withUserConfiguration(Config.class);

        withoutFile.run(codeDefault -> withoutFile
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .run(fileDefault -> {
                    RetentionPurgeProperties properties = fileDefault.getBean(RetentionPurgeProperties.class);
                    assertThat(properties).isEqualTo(codeDefault.getBean(RetentionPurgeProperties.class));
                    assertThat(properties.maxRowsPerTable()).isGreaterThan(DAILY_HEART_ROWS_OF_30_WATCHES);
                    assertThat(properties.dryRun()).isTrue();
                }));
    }

    @EnableConfigurationProperties(RetentionPurgeProperties.class)
    static class Config {
    }
}

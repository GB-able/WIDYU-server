package com.widyu.global.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 보관 기간 정리 작업 설정(LLD-0136 3절). {@code enabled}, {@code cron}은 스케줄러가 직접 읽는다.
 *
 * @param dryRun 지우지 않고 세기만 한다. 키가 빠져도 켜진다. 삭제는 되돌릴 수 없다
 * @param maxRowsPerTable 하룻밤 테이블당 지우는 행 수 상한. 닿으면 그 테이블을 멈추고 다음 날 잇는다
 */
@ConfigurationProperties(prefix = "retention.purge")
public record RetentionPurgeProperties(
        @DefaultValue("true") boolean dryRun,
        @DefaultValue("5000000") long maxRowsPerTable
) {
}

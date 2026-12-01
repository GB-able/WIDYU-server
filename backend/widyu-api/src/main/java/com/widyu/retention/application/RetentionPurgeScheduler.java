package com.widyu.retention.application;

import java.time.LocalDateTime;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 매일 밤 보관 기간이 지난 행을 센다. {@code retention.purge.dry-run=false}면 지운다(LLD-0136 5.1, 5.3).
 *
 * <p>단일 인스턴스 전제다(ADR-0023). 두 번 돌아도 기록이 두 벌 남고, 두 번째 삭제는 같은 조건이라 0건을 지운다.
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "retention.purge.enabled", havingValue = "true")
public class RetentionPurgeScheduler {

    private final RetentionPurgeService retentionPurgeService;

    @Scheduled(cron = "${retention.purge.cron}", zone = "Asia/Seoul")
    public void run() {
        retentionPurgeService.purgeExpired(LocalDateTime.now());
    }
}

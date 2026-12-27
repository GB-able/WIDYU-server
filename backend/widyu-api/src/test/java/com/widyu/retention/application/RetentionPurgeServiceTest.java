package com.widyu.retention.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

import com.widyu.global.infrastructure.s3.S3Service;
import com.widyu.global.properties.RetentionPurgeProperties;
import com.widyu.retention.DataPurgeLog;
import com.widyu.retention.repository.DataPurgeLogRepository;
import com.widyu.retention.repository.RetentionPurgeRepository;
import com.widyu.retention.repository.RetentionPurgeRepository.TargetObject;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.transaction.PlatformTransactionManager;
import software.amazon.awssdk.core.exception.SdkClientException;

@ExtendWith(MockitoExtension.class)
@DisplayName("보관 기간 정리 테스트")
class RetentionPurgeServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 11, 12, 3, 30);

    @Mock private RetentionPurgeRepository retentionPurgeRepository;
    @Mock private DataPurgeLogRepository dataPurgeLogRepository;
    @Mock private S3Service s3Service;
    private final MeterRegistry meterRegistry = new SimpleMeterRegistry();

    @Test
    @DisplayName("dry-run이면 대상 테이블마다 건수만 센 기록을 한 행씩 남기고 아무것도 지우지 않는다")
    void dry_run이면_대상_테이블마다_건수만_센_기록을_남기고_지우지_않는다() {
        // given
        RetentionPurgeService service = service(true, 300_000);
        given(retentionPurgeRepository.findBoundary(any(), any()))
                .willReturn(100L);
        given(retentionPurgeRepository.countTargets(any(), eq(100L), any(), eq(NOW))).willReturn(7L);
        given(retentionPurgeRepository.countExempt(any(), eq(100L), any(), eq(NOW))).willReturn(2L);

        // when
        service.purgeExpired(NOW);

        // then
        Map<String, DataPurgeLog> logs = savedLogs();
        assertThat(logs).hasSize(RetentionTarget.values().length);
        assertThat(logs.values()).allSatisfy(log -> {
            assertThat(log.isDryRun()).isTrue();
            assertThat(log.getTargetRows()).isEqualTo(7L);
            assertThat(log.getDeletedRows()).isNull();
            assertThat(log.getCapped()).isNull();
            assertThat(log.getErrorType()).isNull();
        });
        assertThat(logs.get("heart_rate_event").getExemptRows()).isEqualTo(2L);
        assertThat(logs.get("heart_rate_event").getCutoffAt()).isEqualTo(NOW.minusDays(30));
        assertThat(logs.get("fcm_outbox").getExemptRows()).isEqualTo(2L);
        assertThat(logs.get("location_access_log").getExemptRows()).isNull();
        assertThat(logs.get("location_access_log").getCutoffAt()).isEqualTo(NOW.minusYears(1));
        then(retentionPurgeRepository).should(never())
                .countExempt(eq(RetentionTarget.LOCATION_ACCESS_LOG), anyLong(), any(), any());
        then(retentionPurgeRepository).should(never())
                .findTargetIds(any(), anyLong(), any(), any(), anyLong(), anyInt());
        then(retentionPurgeRepository).should(never()).deleteByIds(any(), anyList(), anyLong(), any(), any());
        then(retentionPurgeRepository).should(never())
                .findTargetObjects(any(), anyLong(), any(), any(), anyLong(), anyInt());
        then(s3Service).shouldHaveNoInteractions();
        assertThat(remainingRows("heart_rate_event")).isNull();
    }

    @Test
    @DisplayName("dry-run을 끄면 같은 경계로 고른 PK를 묶음마다 지우고 지운 건수를 남긴다")
    void dry_run을_끄면_같은_경계로_고른_PK를_묶음마다_지우고_지운_건수를_남긴다() {
        // given
        RetentionPurgeService service = service(false, 300_000);
        LocalDateTime cutoff = RetentionTarget.HEART_RATE_EVENT.cutoff(NOW);
        given(retentionPurgeRepository.findBoundary(any(), any()))
                .willReturn(100L);
        given(retentionPurgeRepository.countTargets(any(), eq(100L), any(), eq(NOW))).willReturn(0L);
        given(retentionPurgeRepository.countTargets(eq(RetentionTarget.HEART_RATE_EVENT), eq(100L), eq(cutoff), eq(NOW)))
                .willReturn(3L);
        given(retentionPurgeRepository.findTargetIds(
                eq(RetentionTarget.HEART_RATE_EVENT), eq(100L), eq(cutoff), eq(NOW), eq(0L), eq(1000)))
                .willReturn(List.of(4L, 9L));
        given(retentionPurgeRepository.findTargetIds(
                eq(RetentionTarget.HEART_RATE_EVENT), eq(100L), eq(cutoff), eq(NOW), eq(9L), eq(1000)))
                .willReturn(List.of(12L));
        given(retentionPurgeRepository.deleteByIds(
                eq(RetentionTarget.HEART_RATE_EVENT), eq(List.of(4L, 9L)), anyLong(), any(), any()))
                .willReturn(2L);
        given(retentionPurgeRepository.deleteByIds(
                eq(RetentionTarget.HEART_RATE_EVENT), eq(List.of(12L)), anyLong(), any(), any()))
                .willReturn(1L);

        // when
        service.purgeExpired(NOW);

        // then
        DataPurgeLog heartRate = savedLogs().get("heart_rate_event");
        assertThat(heartRate.isDryRun()).isFalse();
        assertThat(heartRate.getTargetRows()).isEqualTo(3L);
        assertThat(heartRate.getDeletedRows()).isEqualTo(3L);
        assertThat(heartRate.getCapped()).isFalse();
        assertThat(heartRate.getErrorType()).isNull();
        assertThat(remainingRows("heart_rate_event")).isZero();
        then(retentionPurgeRepository).should(atLeastOnce()).lockParticipants();
    }

    @Test
    @DisplayName("dry-run을 끄면 센서 묶음은 S3 원문을 먼저 지우고 지운 키의 행만 지운 뒤 실패한 원문 수를 남긴다")
    void dry_run을_끄면_센서_묶음은_S3_원문을_먼저_지우고_지운_키의_행만_지운다() {
        // given
        RetentionPurgeService service = service(false, 300_000);
        RetentionTarget target = RetentionTarget.SENSOR_BATCH;
        LocalDateTime cutoff = target.cutoff(NOW);
        given(retentionPurgeRepository.findBoundary(any(), any()))
                .willReturn(100L);
        given(retentionPurgeRepository.countTargets(any(), anyLong(), any(), any()))
                .willReturn(0L);
        given(retentionPurgeRepository.countTargets(eq(target), eq(100L), eq(cutoff), eq(NOW)))
                .willReturn(3L);
        given(retentionPurgeRepository.findTargetObjects(eq(target), eq(100L), eq(cutoff), eq(NOW), eq(0L), eq(1000)))
                .willReturn(List.of(new TargetObject(4L, "sensor/a"), new TargetObject(9L, "sensor/b"),
                        new TargetObject(12L, "sensor/c")));
        given(retentionPurgeRepository.findTargetObjects(eq(target), eq(100L), eq(cutoff), eq(NOW), eq(12L), eq(1000)))
                .willReturn(List.of());
        given(s3Service.deleteFilesByKeys(List.of("sensor/a", "sensor/b", "sensor/c")))
                .willReturn(List.of("sensor/b"));
        given(retentionPurgeRepository.deleteByIds(eq(target), eq(List.of(4L, 12L)), anyLong(), any(), any()))
                .willReturn(2L);

        // when
        service.purgeExpired(NOW);

        // then
        Map<String, DataPurgeLog> logs = savedLogs();
        DataPurgeLog sensorBatch = logs.get("sensor_batch");
        assertThat(sensorBatch.isDryRun()).isFalse();
        assertThat(sensorBatch.getTargetRows()).isEqualTo(3L);
        assertThat(sensorBatch.getDeletedRows()).isEqualTo(2L);
        assertThat(sensorBatch.getFailedObjects()).isEqualTo(1L);
        assertThat(sensorBatch.getErrorType()).isNull();
        assertThat(remainingRows("sensor_batch")).isEqualTo(1);
        assertThat(logs.get("heart_rate_event").getFailedObjects()).isNull();
        InOrder order = inOrder(s3Service, retentionPurgeRepository);
        order.verify(s3Service).deleteFilesByKeys(anyList());
        order.verify(retentionPurgeRepository).deleteByIds(eq(target), anyList(), anyLong(), any(), any());
        then(retentionPurgeRepository).should(never())
                .findTargetIds(eq(target), anyLong(), any(), any(), anyLong(), anyInt());
    }

    @Test
    @DisplayName("전용 객체가 없는 묶음의 빈 키는 S3에 보내지 않고 행만 지운다")
    void 전용_객체가_없는_묶음의_빈_키는_S3에_보내지_않고_행만_지운다() {
        // given
        RetentionPurgeService service = service(false, 300_000);
        RetentionTarget target = RetentionTarget.SENSOR_BATCH;
        given(retentionPurgeRepository.findBoundary(any(), any())).willReturn(100L);
        given(retentionPurgeRepository.countTargets(any(), anyLong(), any(), any())).willReturn(0L);
        given(retentionPurgeRepository.findTargetObjects(eq(target), anyLong(), any(), any(), eq(0L), anyInt()))
                .willReturn(List.of(new TargetObject(4L, ""), new TargetObject(9L, "sensor/b"), new TargetObject(12L, "")));
        given(retentionPurgeRepository.findTargetObjects(eq(target), anyLong(), any(), any(), eq(12L), anyInt()))
                .willReturn(List.of());
        given(s3Service.deleteFilesByKeys(List.of("sensor/b"))).willReturn(List.of("sensor/b"));
        given(retentionPurgeRepository.deleteByIds(eq(target), eq(List.of(4L, 12L)), anyLong(), any(), any()))
                .willReturn(2L);

        // when
        service.purgeExpired(NOW);

        // then
        assertThat(savedLogs().get("sensor_batch").getDeletedRows()).isEqualTo(2L);
        then(s3Service).should(times(1)).deleteFilesByKeys(anyList());
    }

    @Test
    @DisplayName("S3 묶음 삭제 호출이 예외로 끝나면 센서 묶음 행을 지우지 않고 예외 종류를 남긴다")
    void S3_묶음_삭제_호출이_예외로_끝나면_센서_묶음_행을_지우지_않고_예외_종류를_남긴다() {
        // given
        RetentionPurgeService service = service(false, 300_000);
        RetentionTarget target = RetentionTarget.SENSOR_BATCH;
        given(retentionPurgeRepository.findBoundary(any(), any()))
                .willReturn(100L);
        given(retentionPurgeRepository.countTargets(any(), anyLong(), any(), any()))
                .willReturn(0L);
        given(retentionPurgeRepository.findTargetObjects(eq(target), anyLong(), any(), any(), eq(0L), anyInt()))
                .willReturn(List.of(new TargetObject(4L, "sensor/a")));
        given(s3Service.deleteFilesByKeys(anyList()))
                .willThrow(SdkClientException.create("timeout"));

        // when
        service.purgeExpired(NOW);

        // then
        Map<String, DataPurgeLog> logs = savedLogs();
        assertThat(logs.get("sensor_batch").getErrorType()).isEqualTo("SdkClientException");
        assertThat(logs.get("sensor_batch").getDeletedRows()).isZero();
        assertThat(logs.get("sensor_batch").getFailedObjects()).isZero();
        assertThat(logs.get("location_access_log").getErrorType()).isNull();
        then(retentionPurgeRepository).should(never())
                .deleteByIds(eq(target), anyList(), anyLong(), any(), any());
    }

    @Test
    @DisplayName("테이블당 상한에 닿으면 남은 상한만큼만 고르고 멈춘 뒤 상한 도달을 남긴다")
    void 테이블당_상한에_닿으면_남은_상한만큼만_고르고_멈춘_뒤_상한_도달을_남긴다() {
        // given
        RetentionPurgeService service = service(false, 1_500);
        LocalDateTime cutoff = RetentionTarget.LOCATION_FIX.cutoff(NOW);
        List<Long> first = ids(1, 1000);
        List<Long> second = ids(1001, 500);
        given(retentionPurgeRepository.findBoundary(any(), any()))
                .willReturn(5_000L);
        given(retentionPurgeRepository.countTargets(any(), anyLong(), any(), any()))
                .willReturn(0L);
        given(retentionPurgeRepository.countTargets(eq(RetentionTarget.LOCATION_FIX), eq(5_000L), eq(cutoff), eq(NOW)))
                .willReturn(4_000L);
        given(retentionPurgeRepository.findTargetIds(
                eq(RetentionTarget.LOCATION_FIX), eq(5_000L), eq(cutoff), eq(NOW), eq(0L), eq(1000)))
                .willReturn(first);
        given(retentionPurgeRepository.findTargetIds(
                eq(RetentionTarget.LOCATION_FIX), eq(5_000L), eq(cutoff), eq(NOW), eq(1000L), eq(500)))
                .willReturn(second);
        given(retentionPurgeRepository.deleteByIds(
                eq(RetentionTarget.LOCATION_FIX), eq(first), anyLong(), any(), any()))
                .willReturn(1000L);
        given(retentionPurgeRepository.deleteByIds(
                eq(RetentionTarget.LOCATION_FIX), eq(second), anyLong(), any(), any()))
                .willReturn(500L);

        // when
        service.purgeExpired(NOW);

        // then
        DataPurgeLog locationFix = savedLogs().get("location_fix");
        assertThat(locationFix.getTargetRows()).isEqualTo(4_000L);
        assertThat(locationFix.getDeletedRows()).isEqualTo(1_500L);
        assertThat(locationFix.getCapped()).isTrue();
        assertThat(remainingRows("location_fix")).isEqualTo(2_500);
        then(retentionPurgeRepository).should(times(2))
                .findTargetIds(eq(RetentionTarget.LOCATION_FIX), anyLong(), any(), any(), anyLong(), anyInt());
    }

    @Test
    @DisplayName("묶음 삭제 도중 예외가 나면 그때까지 지운 건수와 예외 종류를 남기고 다음 테이블을 정리한다")
    void 묶음_삭제_도중_예외가_나면_그때까지_지운_건수와_예외_종류를_남기고_다음_테이블을_정리한다() {
        // given
        RetentionPurgeService service = service(false, 300_000);
        given(retentionPurgeRepository.findBoundary(any(), any()))
                .willReturn(100L);
        given(retentionPurgeRepository.countTargets(any(), anyLong(), any(), any()))
                .willReturn(0L);
        given(retentionPurgeRepository.countTargets(eq(RetentionTarget.FCM_OUTBOX), anyLong(), any(), any()))
                .willReturn(3L);
        given(retentionPurgeRepository.findTargetIds(
                eq(RetentionTarget.FCM_OUTBOX), anyLong(), any(), any(), eq(0L), anyInt()))
                .willReturn(List.of(1L, 2L));
        given(retentionPurgeRepository.findTargetIds(
                eq(RetentionTarget.FCM_OUTBOX), anyLong(), any(), any(), eq(2L), anyInt()))
                .willReturn(List.of(3L));
        given(retentionPurgeRepository.deleteByIds(
                eq(RetentionTarget.FCM_OUTBOX), eq(List.of(1L, 2L)), anyLong(), any(), any()))
                .willReturn(2L);
        given(retentionPurgeRepository.deleteByIds(
                eq(RetentionTarget.FCM_OUTBOX), eq(List.of(3L)), anyLong(), any(), any()))
                .willThrow(new CannotAcquireLockException("lock"));

        // when
        service.purgeExpired(NOW);

        // then
        Map<String, DataPurgeLog> logs = savedLogs();
        assertThat(logs.get("fcm_outbox").isDryRun()).isFalse();
        assertThat(remainingRows("fcm_outbox")).isEqualTo(1);
        assertThat(logs.get("fcm_outbox").getDeletedRows()).isEqualTo(2L);
        assertThat(logs.get("fcm_outbox").getErrorType()).isEqualTo("CannotAcquireLockException");
        assertThat(logs.get("fcm_outbox").getTargetRows()).isNull();
        assertThat(logs.get("location_access_log").getErrorType()).isNull();
        assertThat(logs.get("location_access_log").getDeletedRows()).isZero();
    }

    @Test
    @DisplayName("한 테이블에서 예외가 나도 다음 테이블을 세고 실패한 테이블에 예외 종류를 남긴다")
    void 한_테이블에서_예외가_나도_다음_테이블을_세고_실패한_테이블에_예외_종류를_남긴다() {
        // given
        RetentionPurgeService service = service(true, 300_000);
        given(retentionPurgeRepository.findBoundary(any(), any()))
                .willReturn(1L);
        given(retentionPurgeRepository.findBoundary(eq(RetentionTarget.SENSOR_BATCH), any()))
                .willThrow(new QueryTimeoutException("timeout"));
        given(retentionPurgeRepository.countTargets(any(), anyLong(), any(), any()))
                .willReturn(0L);

        // when
        service.purgeExpired(NOW);

        // then
        Map<String, DataPurgeLog> logs = savedLogs();
        assertThat(logs).hasSize(RetentionTarget.values().length);
        assertThat(logs.get("sensor_batch").getErrorType()).isEqualTo("QueryTimeoutException");
        assertThat(logs.get("sensor_batch").getTargetRows()).isNull();
        assertThat(logs.get("location_access_log").getErrorType()).isNull();
        assertThat(logs.get("location_access_log").getTargetRows()).isZero();
    }

    /** 등록되지 않았으면 null. */
    private Double remainingRows(String table) {
        Gauge gauge = meterRegistry.find("retention.purge.remaining.rows").tag("target", table).gauge();
        if (gauge == null) {
            return null;
        }
        return gauge.value();
    }

    private RetentionPurgeService service(boolean dryRun, long maxRowsPerTable) {
        return new RetentionPurgeService(retentionPurgeRepository, dataPurgeLogRepository,
                new RetentionPurgeProperties(dryRun, maxRowsPerTable), mock(PlatformTransactionManager.class),
                s3Service, meterRegistry);
    }

    private static List<Long> ids(long from, int size) {
        return LongStream.range(from, from + size).boxed().toList();
    }

    private Map<String, DataPurgeLog> savedLogs() {
        ArgumentCaptor<DataPurgeLog> captor = ArgumentCaptor.forClass(DataPurgeLog.class);
        then(dataPurgeLogRepository).should(times(RetentionTarget.values().length)).save(captor.capture());
        List<DataPurgeLog> logs = captor.getAllValues();
        assertThat(logs).extracting(DataPurgeLog::getRunId).containsOnly(logs.get(0).getRunId());
        return logs.stream().collect(Collectors.toMap(DataPurgeLog::getTarget, Function.identity()));
    }
}

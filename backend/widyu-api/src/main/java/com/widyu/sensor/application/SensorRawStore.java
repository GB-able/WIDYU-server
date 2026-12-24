package com.widyu.sensor.application;

import com.widyu.global.infrastructure.s3.S3Service;
import com.widyu.sensor.SensorBatch;
import com.widyu.sensor.repository.SensorBatchRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 받은 센서 원문과 인덱스 행의 저장(LLD-0228 5.1). IMU와 심박 묶음이 함께 쓴다.
 *
 * <p>심박은 원문을 올린 뒤 샘플 저장과 판정을 하고 나서 인덱스 행을 넣으므로(ADR-0031 결정 4) 두 단계로 나눈다.
 * 저장 구간 시간은 두 단계의 합이고 그 사이의 판정 시간은 들어가지 않는다.
 */
@Component
@RequiredArgsConstructor
public class SensorRawStore {

    /** 원문과 인덱스 행을 저장하는 데 걸린 시간. 태그 {@code mode}는 원문이 놓인 곳이다. */
    static final String STORE_METRIC = "sensor.raw.store";
    static final String MODE_OBJECT = "object";
    private static final String CONTENT_TYPE = "application/json";

    private final S3Service s3Service;
    private final SensorBatchRepository sensorBatchRepository;
    private final MeterRegistry meterRegistry;

    /** 인덱스 행에 적을 객체 키와 올리는 데 걸린 시간. */
    record Uploaded(String objectKey, long elapsedNanos) {}

    /** 원문을 받은 바이트 그대로 올린다. 실패하면 예외이고 인덱스 행을 만들지 않는다. */
    Uploaded upload(Long memberId, String deviceId, String stream, String batchId, String payloadSha256,
                    byte[] payload) {
        long startedAt = System.nanoTime();
        String objectKey = "sensor/%d/%s/%s/%s-%s.json".formatted(memberId, deviceId, stream, batchId, payloadSha256);
        s3Service.uploadBytes(objectKey, payload, CONTENT_TYPE);
        return new Uploaded(objectKey, System.nanoTime() - startedAt);
    }

    /** 인덱스 행을 저장한다. 무결성 예외는 호출자가 중복인지 가린다. */
    void save(SensorBatch batch, Uploaded uploaded) {
        long startedAt = System.nanoTime();
        sensorBatchRepository.save(batch);
        meterRegistry.timer(STORE_METRIC, "mode", MODE_OBJECT)
                .record(Duration.ofNanos(uploaded.elapsedNanos() + System.nanoTime() - startedAt));
    }
}

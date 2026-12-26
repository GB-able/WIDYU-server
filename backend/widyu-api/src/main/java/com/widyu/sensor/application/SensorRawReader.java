package com.widyu.sensor.application;

import com.widyu.global.infrastructure.s3.S3Service;
import com.widyu.sensor.SensorBatch;
import com.widyu.sensor.repository.SensorRawRepository;
import com.widyu.sensor.repository.SensorRawRepository.RawLocation;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.zip.GZIPInputStream;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 묶음의 원문을 받은 바이트 그대로 돌려준다(LLD-0228 5.3). 원문은 묶음 전용 객체, 임시 보관 표, 묶음 객체 중 한 곳에 있다.
 *
 * <p>임시 보관을 먼저 보고 없는 것만 묶음 객체의 위치를 찾는다. 묶음 올리기는 위치를 먼저 커밋하고 객체를 올린 뒤에야
 * 임시 보관 행을 지우므로, 읽는 도중 옮겨져도 둘 중 한 곳에서 찾는다. 위치는 읽어 둔 엔티티가 아니라 DB에서 다시 읽는다.
 * 위치와 길이는 압축을 푼 바이트 기준이다.
 */
@Component
@RequiredArgsConstructor
public class SensorRawReader {

    /** 한 번에 넘기기에 알맞은 묶음 수. 원문과 묶음 객체가 모두 메모리에 올라온다. */
    public static final int CHUNK_SIZE = 256;

    /** gzip으로 압축한 묶음 객체의 키 끝. 전용 객체({@code .json})는 압축하지 않는다. */
    static final String COMPRESSED_SUFFIX = ".gz";

    private final S3Service s3Service;
    private final SensorRawRepository sensorRawRepository;

    /**
     * 입력과 같은 순서로 원문을 돌려준다. 객체는 {@code downloads}에서 하나에 한 번만 받는다.
     * 원문을 하나라도 읽지 못하면 예외다.
     */
    public List<byte[]> read(List<SensorBatch> batches, Executor downloads) {
        List<Long> bundled = batches.stream()
                .filter(batch -> !hasOwnObject(batch))
                .map(SensorBatch::getId)
                .toList();
        Map<Long, byte[]> staged = sensorRawRepository.findStagedPayloads(bundled);
        Map<Long, RawLocation> locations = sensorRawRepository.findLocations(
                bundled.stream().filter(id -> !staged.containsKey(id)).toList());

        Map<String, CompletableFuture<byte[]>> objects = new HashMap<>();
        for (SensorBatch batch : batches) {
            if (hasOwnObject(batch)) {
                download(objects, batch.getS3Key(), downloads);
            }
        }
        locations.values().forEach(location -> download(objects, location.objectKey(), downloads));

        List<byte[]> payloads = new ArrayList<>(batches.size());
        for (SensorBatch batch : batches) {
            if (hasOwnObject(batch)) {
                payloads.add(join(objects.get(batch.getS3Key())));
                continue;
            }
            byte[] payload = staged.get(batch.getId());
            if (payload == null) {
                payload = slice(batch, locations.get(batch.getId()), objects);
            }
            payloads.add(payload);
        }
        return payloads;
    }

    private static boolean hasOwnObject(SensorBatch batch) {
        return !batch.getS3Key().isEmpty();
    }

    private void download(Map<String, CompletableFuture<byte[]>> objects, String objectKey, Executor downloads) {
        objects.computeIfAbsent(objectKey,
                key -> CompletableFuture.supplyAsync(() -> decode(key, s3Service.downloadBytes(key)), downloads));
    }

    /** 묶음 객체는 압축돼 있다. 압축 여부는 키로 안다. 깨진 압축은 끝의 검사값까지 읽어 예외로 드러난다. */
    private static byte[] decode(String objectKey, byte[] object) {
        if (!objectKey.endsWith(COMPRESSED_SUFFIX)) {
            return object;
        }
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(object))) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("sensor raw object is not readable", e);
        }
    }

    /** 잘라낸 구간이 받은 원문인지 해시로 확인한다. 위치가 어긋나면 다른 묶음의 바이트가 섞인다. */
    private byte[] slice(SensorBatch batch, RawLocation location, Map<String, CompletableFuture<byte[]>> objects) {
        if (location == null) {
            throw new IllegalStateException("sensor raw payload is missing: sensorBatchId=" + batch.getId());
        }
        byte[] object = join(objects.get(location.objectKey()));
        int end = location.offset() + batch.getByteSize();
        if (end > object.length) {
            throw new IllegalStateException("sensor raw payload is out of range: sensorBatchId=" + batch.getId());
        }
        byte[] payload = Arrays.copyOfRange(object, location.offset(), end);
        if (!SensorBatchService.sha256(payload).equals(batch.getPayloadSha256())) {
            throw new IllegalStateException("sensor raw payload hash mismatch: sensorBatchId=" + batch.getId());
        }
        return payload;
    }

    private static byte[] join(CompletableFuture<byte[]> download) {
        try {
            return download.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            throw e;
        }
    }
}

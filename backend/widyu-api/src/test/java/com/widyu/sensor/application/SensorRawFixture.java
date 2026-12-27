package com.widyu.sensor.application;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

import com.widyu.global.infrastructure.s3.S3Service;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.sensor.SensorBatch;
import com.widyu.sensor.repository.SensorRawRepository;
import com.widyu.sensor.repository.SensorRawRepository.RawLocation;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;
import org.springframework.test.util.ReflectionTestUtils;

/** 원문이 놓인 곳(묶음 전용 객체, 임시 보관, 묶음 객체)을 바꿔 가며 확인하는 테스트의 재료(LLD-0228). */
public final class SensorRawFixture {

    private SensorRawFixture() {
    }

    /** 메모리에 저장하는 S3. 없는 키를 읽으면 예외다. */
    public static S3Service memoryS3(Map<String, byte[]> objects) {
        S3Service s3Service = mock(S3Service.class);
        lenient().doAnswer(invocation -> objects.put(invocation.getArgument(0), invocation.getArgument(1)))
                .when(s3Service).uploadBytes(anyString(), any(), anyString());
        willAnswer(invocation -> {
            byte[] object = objects.get(invocation.<String>getArgument(0));
            if (object == null) {
                throw new IllegalStateException("no such key");
            }
            return object;
        }).given(s3Service).downloadBytes(anyString());
        return s3Service;
    }

    /** 원문을 모두 묶음 전용 객체에서 읽는 읽기. */
    public static SensorRawReader ownObjects(List<SensorBatch> batches, List<byte[]> payloads) {
        Map<String, byte[]> objects = new HashMap<>();
        for (int index = 0; index < batches.size(); index++) {
            place(batches.get(index), index, "own/" + index, payloads.get(index));
            objects.put("own/" + index, payloads.get(index));
        }
        return new SensorRawReader(memoryS3(objects), mock(SensorRawRepository.class));
    }

    /** 첫 묶음은 전용 객체, 둘째는 임시 보관, 나머지는 한 묶음 객체에 둔 읽기. */
    public static SensorRawReader mixedStates(List<SensorBatch> batches, List<byte[]> payloads) {
        Map<String, byte[]> objects = new HashMap<>();
        Map<Long, byte[]> staged = new HashMap<>();
        Map<Long, RawLocation> locations = new HashMap<>();
        ByteArrayOutputStream bundle = new ByteArrayOutputStream();
        for (int index = 0; index < batches.size(); index++) {
            byte[] payload = payloads.get(index);
            long id = place(batches.get(index), index, "", payload);
            if (index == 0) {
                ReflectionTestUtils.setField(batches.get(index), "s3Key", "own/0");
                objects.put("own/0", payload);
            } else if (index == 1) {
                staged.put(id, payload);
            } else {
                locations.put(id, new RawLocation("bundle.bin.gz", bundle.size()));
                bundle.writeBytes(payload);
            }
        }
        objects.put("bundle.bin.gz", gzip(bundle.toByteArray()));
        SensorRawRepository repository = mock(SensorRawRepository.class);
        willAnswer(invocation -> only(staged, invocation.getArgument(0)))
                .given(repository).findStagedPayloads(anyCollection());
        willAnswer(invocation -> only(locations, invocation.getArgument(0)))
                .given(repository).findLocations(anyCollection());
        return new SensorRawReader(memoryS3(objects), repository);
    }

    public static byte[] gzip(byte[] bytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(bytes);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    private static long place(SensorBatch batch, int index, String s3Key, byte[] payload) {
        long id = index + 1L;
        ReflectionTestUtils.setField(batch, "id", id);
        ReflectionTestUtils.setField(batch, "s3Key", s3Key);
        ReflectionTestUtils.setField(batch, "byteSize", payload.length);
        ReflectionTestUtils.setField(batch, "payloadSha256", SensorBatchService.sha256(payload));
        return id;
    }

    private static <V> Map<Long, V> only(Map<Long, V> source, Collection<Long> ids) {
        Map<Long, V> found = new HashMap<>(source);
        found.keySet().retainAll(ids);
        return found;
    }

    public static Member senior() {
        return Member.createMember(MemberType.SENIOR, "시니어", "01099990001");
    }

    /** 저장할 수 있는 묶음 한 건. 전용 객체가 없는 상태({@code s3_key}가 빈 문자열)로 만든다. */
    public static SensorBatch batch(Member member, String batchId, String stream, String runId, byte[] payload) {
        return SensorBatch.builder()
                .batchId(batchId).member(member).stream(stream).source("watch").deviceId("watch-1")
                .sessionId("s-1").seq(1L).runId(runId).bootId("b1").clockMappingId("cm-1")
                .anchorElapsedNs(1L).anchorEpochMs(1L).uncertaintyMs(2.0)
                .measuredAtStartMs(1_760_000_000_000L).measuredAtEndMs(1_760_000_001_000L)
                .serverReceivedAtMs(3L).acceptedAtMs(3L).persistedAtMs(3L).modelAvailableAtServerMs(3L)
                .onBody(true).qualityStatus("OK").gyroBackfill(false).isResend(false).configMismatch(false)
                .s3Key("").byteSize(payload.length).payloadSha256(SensorBatchService.sha256(payload))
                .build();
    }
}

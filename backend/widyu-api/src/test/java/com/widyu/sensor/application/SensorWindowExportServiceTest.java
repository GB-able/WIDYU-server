package com.widyu.sensor.application;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.widyu.device.DeviceEvent;
import com.widyu.device.repository.DeviceEventRepository;
import com.widyu.device.repository.DeviceHeartbeatRepository;
import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.global.infrastructure.s3.S3Service;
import com.widyu.location.raw.LocationFix;
import com.widyu.location.raw.repository.LocationFixRepository;
import com.widyu.member.repository.MemberRepository;
import com.widyu.sensor.SensorBatch;
import com.widyu.sensor.SensorBatchRejection;
import com.widyu.sensor.SensorDroppedRange;
import com.widyu.sensor.SensorIngestChannel;
import com.widyu.sensor.dto.response.SensorWindowExportFile;
import com.widyu.sensor.repository.SensorBatchRejectionRepository;
import com.widyu.sensor.repository.SensorBatchRepository;
import com.widyu.sensor.repository.SensorDroppedRangeRepository;
import com.widyu.sensor.repository.SensorRawRepository;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class SensorWindowExportServiceTest {

    // 2026-10-30 09:10 KST = 00:10Z
    private static final long FROM_MS = 1_793_319_000_000L;
    private static final LocalDateTime FROM = LocalDateTime.of(2026, 10, 30, 9, 10);
    private static final LocalDateTime TO = LocalDateTime.of(2026, 10, 30, 9, 28);

    @Mock private MemberRepository memberRepository;
    @Mock private LocationFixRepository locationFixRepository;
    @Mock private DeviceHeartbeatRepository deviceHeartbeatRepository;
    @Mock private DeviceEventRepository deviceEventRepository;
    @Mock private SensorBatchRepository sensorBatchRepository;
    @Mock private SensorDroppedRangeRepository sensorDroppedRangeRepository;
    @Mock private SensorBatchRejectionRepository sensorBatchRejectionRepository;
    @Mock private S3Service s3Service;
    private SensorRawReader sensorRawReader;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @DisplayName("시간대와 여유로 구간을 만들어 CSV 파일들을 zip으로 내려주고 손상 묶음은 요약에 남긴다")
    void 시간대_자료를_CSV_zip으로_내보낸다() throws Exception {
        // given
        long startMs = FROM_MS - 600_000;
        long endMs = FROM_MS + 18 * 60_000 + 600_000;
        given(memberRepository.existsById(28L)).willReturn(true);
        given(locationFixRepository.findByMemberIdAndTsMsBetweenOrderByTsMsAscSeqAsc(28L, startMs, endMs))
                .willReturn(List.of(LocationFix.builder().memberId(28L).deviceId("phone-1").sessionId("s")
                        .seq(1L).tsMs(FROM_MS - 60_000).lat(37.5).lon(127.0).accuracyM(8.0).speedMps(1.2)
                        .isMock(false).reason("move").build()));
        given(deviceHeartbeatRepository.findByMemberIdAndTsMsBetweenOrderByTsMsAsc(28L, startMs, endMs))
                .willReturn(List.of());
        SensorBatch heart = batch("h1", "hr", "sensor/h1.json");
        given(heart.getIngestChannel()).willReturn(SensorIngestChannel.WS);
        SensorBatch brokenImu = batch("i1", "imu_watch", "sensor/i1.json");
        given(sensorBatchRepository.findMemberWindowBatches(28L, startMs, endMs))
                .willReturn(List.of(heart, brokenImu));
        given(s3Service.downloadBytes("sensor/h1.json")).willReturn("""
                {"batch_id":"h1","stream":"hr","samples":[{"bpm":88,"ts_ms":%d,"accuracy":"HIGH"},
                  {"bpm":0,"ts_ms":%d,"accuracy":"NO_CONTACT"}],
                 "availability":[{"ts_ms":%d,"state":"UNAVAILABLE_DEVICE_OFF_BODY"}]}
                """.formatted(FROM_MS + 60_000, FROM_MS + 61_000, FROM_MS + 60_500).getBytes(UTF_8));
        given(s3Service.downloadBytes("sensor/i1.json")).willReturn("{not json".getBytes(UTF_8));
        given(sensorDroppedRangeRepository.findByMemberIdAndTsMsBetweenOrderByTsMsAsc(28L, startMs, endMs))
                .willReturn(List.of(SensorDroppedRange.builder().memberId(28L).sessionId("s-01").droppedStream("hr").fromSeq(10L)
                        .toSeq(15L).reason("queue_overflow").tsMs(FROM_MS + 120_000)
                        .serverReceivedAtMs(FROM_MS + 125_000).build()));
        given(sensorBatchRejectionRepository.findByMemberIdAndReceivedAtMsBetweenOrderByReceivedAtMsAsc(
                28L, startMs, endMs))
                .willReturn(List.of(SensorBatchRejection.builder().memberId(28L).deviceId("gw-1").stream("hr")
                        .batchId("01j8zk3v9x2q4m7n8p1r5s6t7u").sessionId("s-01").seq(12L).errorCode("SENSOR_4001")
                        .ingestChannel(SensorIngestChannel.REST).receivedAtMs(FROM_MS + 180_000).build()));

        // when
        SensorWindowExportFile file = service().export(28L, FROM, TO, 10);

        // then
        Map<String, String> entries = unzip(file.bytes());
        assertThat(file.fileName()).isEqualTo("sensor_member28_20261030T0900-20261030T0938.zip");
        assertThat(entries).containsOnlyKeys("location.csv", "sensor_batches.csv", "device_heartbeat.csv",
                "device_events.csv", "dropped_ranges.csv", "rejections.csv", "seq_gaps.csv", "seq_sessions.csv",
                "hr.csv", "hr_availability.csv", "imu.csv", "summary.csv");
        assertThat(entries.get("sensor_batches.csv").lines().findFirst().orElseThrow())
                .endsWith(",server_received_at_ms,ingest_channel,acc_dup_dropped,acc_reordered,acc_stale_dropped");
        assertThat(entries.get("sensor_batches.csv")).contains(",h1,").contains(",WS,");
        assertThat(entries.get("rejections.csv").lines()).containsExactly(
                "phase,ts_kst,ts_ms,stream,device_id,batch_id,session_id,seq,error_code,ingest_channel",
                "during,2026-10-30 09:13:00.000," + (FROM_MS + 180_000)
                        + ",hr,gw-1,01j8zk3v9x2q4m7n8p1r5s6t7u,s-01,12,SENSOR_4001,REST");
        assertThat(entries.get("dropped_ranges.csv").lines()).containsExactly(
                "phase,ts_kst,ts_ms,session_id,from_seq,to_seq,reason,server_received_at_ms,dropped_stream",
                "during,2026-10-30 09:12:00.000," + (FROM_MS + 120_000) + ",s-01,10,15,queue_overflow,"
                        + (FROM_MS + 125_000) + ",hr");
        assertThat(entries.get("location.csv")).contains("before,2026-10-30 09:09:00.000," + (FROM_MS - 60_000)
                + ",phone-1,s,1,37.5,127.0,8.0,1.2");
        assertThat(entries.get("hr.csv")).contains("during,2026-10-30 09:11:00.000").contains(",h1,88,HIGH")
                .contains(",h1,0,NO_CONTACT");
        assertThat(entries.get("hr_availability.csv").lines()).containsExactly(
                "phase,ts_kst,ts_ms,device_id,batch_id,state",
                "during,2026-10-30 09:11:00.500," + (FROM_MS + 60_500) + ",,h1,UNAVAILABLE_DEVICE_OFF_BODY");
        assertThat(entries.get("imu.csv").lines()).hasSize(1);
        assertThat(entries.get("summary.csv"))
                .contains("rows:location.csv,1")
                .contains("rows:hr.csv,2")
                .contains("rows:hr_availability.csv,1")
                .contains("rows:dropped_ranges.csv,1")
                .contains("rows:rejections.csv,1")
                .contains("skipped_batch,i1 원문 해석 불가");
    }

    @Test
    @DisplayName("구간에 버린 묶음과 거절 기록이 없으면 헤더만 있는 dropped_ranges.csv와 rejections.csv가 들어간다")
    void 버린_묶음_기록이_없으면_헤더만_있는_파일이_들어간다() throws Exception {
        // given
        given(memberRepository.existsById(28L)).willReturn(true);

        // when
        SensorWindowExportFile file = service().export(28L, FROM, TO, 10);

        // then
        Map<String, String> entries = unzip(file.bytes());
        assertThat(entries.get("dropped_ranges.csv").lines()).containsExactly(
                "phase,ts_kst,ts_ms,session_id,from_seq,to_seq,reason,server_received_at_ms,dropped_stream");
        assertThat(entries.get("summary.csv")).contains("rows:dropped_ranges.csv,0");
        assertThat(entries.get("rejections.csv").lines()).containsExactly(
                "phase,ts_kst,ts_ms,stream,device_id,batch_id,session_id,seq,error_code,ingest_channel");
        assertThat(entries.get("summary.csv")).contains("rows:rejections.csv,0");
    }

    @Test
    @DisplayName("구간 안 기기 상태 바뀜을 device_events.csv에 바뀐 시각 기준으로 넣고 종류별 값 JSON을 CSV 규칙대로 감싼다")
    void 기기_상태_바뀜을_device_events_CSV로_내보낸다() throws Exception {
        // given
        long startMs = FROM_MS - 600_000;
        long endMs = FROM_MS + 18 * 60_000 + 600_000;
        given(memberRepository.existsById(28L)).willReturn(true);
        given(deviceEventRepository.findByMemberIdAndOccurredAtMsBetweenOrderByOccurredAtMsAsc(28L, startMs, endMs))
                .willReturn(List.of(DeviceEvent.builder().memberId(28L).eventId("evt-1").deviceId("gw-1")
                        .source("watch").kind("WEAR_CHANGED").occurredAtMs(FROM_MS + 30_000).sessionId("s-01")
                        .attributes("{\"on_body\":false,\"sensor_raw\":0}")
                        .serverReceivedAtMs(FROM_MS + 90_000).build()));

        // when
        SensorWindowExportFile file = service().export(28L, FROM, TO, 10);

        // then
        Map<String, String> entries = unzip(file.bytes());
        assertThat(entries.get("device_events.csv").lines()).containsExactly(
                "phase,ts_kst,ts_ms,device_id,source,kind,attributes,session_id,server_received_at_ms",
                "during,2026-10-30 09:10:30.000," + (FROM_MS + 30_000)
                        + ",gw-1,watch,WEAR_CHANGED,\"{\"\"on_body\"\":false,\"\"sensor_raw\"\":0}\",s-01,"
                        + (FROM_MS + 90_000));
        assertThat(entries.get("summary.csv")).contains("rows:device_events.csv,1");
    }

    @Test
    @DisplayName("구간에 기기 상태 바뀜이 없으면 헤더만 있는 device_events.csv가 들어간다")
    void 기기_상태_바뀜이_없으면_헤더만_있는_파일이_들어간다() throws Exception {
        // given
        given(memberRepository.existsById(28L)).willReturn(true);

        // when
        SensorWindowExportFile file = service().export(28L, FROM, TO, 10);

        // then
        Map<String, String> entries = unzip(file.bytes());
        assertThat(entries.get("device_events.csv").lines()).containsExactly(
                "phase,ts_kst,ts_ms,device_id,source,kind,attributes,session_id,server_received_at_ms");
        assertThat(entries.get("summary.csv")).contains("rows:device_events.csv,0");
    }

    @Test
    @DisplayName("빠진 묶음 번호가 있으면 구간 밖 시각의 버림 기록도 세션으로 찾아 seq_gaps.csv와 seq_sessions.csv에 적는다")
    void 빠진_묶음_번호를_세션으로_대조해_적는다() throws Exception {
        // given: 1번과 4번만 있고, 2~3번을 버린 기록은 30분 뒤라 내보내는 구간 밖이다
        long startMs = FROM_MS - 600_000;
        long endMs = FROM_MS + 18 * 60_000 + 600_000;
        given(memberRepository.existsById(28L)).willReturn(true);
        SensorBatch first = gapBatch(1L, FROM_MS, SensorIngestChannel.WS);
        SensorBatch fourth = gapBatch(4L, FROM_MS + 3_000, SensorIngestChannel.REST);
        given(sensorBatchRepository.findMemberWindowBatches(28L, startMs, endMs)).willReturn(List.of(first, fourth));
        given(sensorDroppedRangeRepository.findByMemberIdAndSessionIdIn(28L, java.util.Set.of("s-01")))
                .willReturn(List.of(SensorDroppedRange.builder().memberId(28L).sessionId("s-01")
                        .droppedStream("hr").fromSeq(2L).toSeq(3L).reason("queue_overflow")
                        .tsMs(FROM_MS + 1_800_000).serverReceivedAtMs(FROM_MS + 1_801_000).build()));

        // when
        SensorWindowExportFile file = service().export(28L, FROM, TO, 10);

        // then
        Map<String, String> entries = unzip(file.bytes());
        assertThat(entries.get("dropped_ranges.csv").lines()).hasSize(1);
        assertThat(entries.get("seq_gaps.csv").lines()).containsExactly(
                SensorSeqGapReport.GAP_HEADER.strip(),
                "hr,gw-1,s-01,2,3,2," + (FROM_MS + 1_000) + ",2026-10-30 09:10:01.000," + (FROM_MS + 3_000)
                        + ",2026-10-30 09:10:03.000,2,queue_overflow,0,,,0,DEVICE_DROPPED");
        assertThat(entries.get("seq_sessions.csv").lines()).containsExactly(
                SensorSeqGapReport.SESSION_HEADER.strip(),
                "hr,gw-1,s-01,1,4,4,2,2,0.5,1,1,1");
        assertThat(entries.get("summary.csv")).contains("rows:seq_gaps.csv,1").contains("rows:seq_sessions.csv,1");
    }

    @Test
    @DisplayName("S3 원문을 받지 못하면 빠진 자료를 감추지 않고 내보내기 전체가 실패한다")
    void S3_다운로드가_실패하면_내보내기_전체가_실패한다() {
        // given
        long startMs = FROM_MS - 600_000;
        long endMs = FROM_MS + 18 * 60_000 + 600_000;
        given(memberRepository.existsById(28L)).willReturn(true);
        given(locationFixRepository.findByMemberIdAndTsMsBetweenOrderByTsMsAscSeqAsc(28L, startMs, endMs))
                .willReturn(List.of());
        given(deviceHeartbeatRepository.findByMemberIdAndTsMsBetweenOrderByTsMsAsc(28L, startMs, endMs))
                .willReturn(List.of());
        SensorBatch heart = mock(SensorBatch.class);
        given(heart.getStream()).willReturn("hr");
        given(heart.getSessionId()).willReturn("s-h1");
        given(heart.getSeq()).willReturn(1L);
        given(heart.getMeasuredAtEndMs()).willReturn(FROM_MS + 1_000);
        given(heart.getS3Key()).willReturn("sensor/h1.json");
        given(heart.getMeasuredAtStartMs()).willReturn(FROM_MS);
        given(sensorBatchRepository.findMemberWindowBatches(28L, startMs, endMs)).willReturn(List.of(heart));
        BusinessException failure = new BusinessException(ErrorCode.FILE_UPLOAD_FAILED);
        given(s3Service.downloadBytes("sensor/h1.json")).willThrow(failure);

        // when & then
        assertThatThrownBy(() -> service().export(28L, FROM, TO, 10)).isSameAs(failure);
    }

    @Test
    @DisplayName("시작 시각이 끝 시각보다 늦거나 같으면 시간대 오류가 발생한다")
    void 시작이_끝보다_늦으면_예외가_발생한다() {
        // when & then
        assertThatThrownBy(() -> service().export(28L, TO, FROM, 10))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.SENSOR_EXPORT_RANGE_INVALID);
        then(locationFixRepository).should(never())
                .findByMemberIdAndTsMsBetweenOrderByTsMsAscSeqAsc(anyLong(), anyLong(), anyLong());
    }

    @Test
    @DisplayName("앞뒤 여유를 포함한 구간이 90분을 넘으면 시간대 오류가 발생한다")
    void 구간이_90분을_넘으면_예외가_발생한다() {
        // when & then: 71분 + 앞뒤 10분 = 91분
        assertThatThrownBy(() -> service().export(28L, FROM, FROM.plusMinutes(71), 10))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.SENSOR_EXPORT_RANGE_INVALID);
    }

    @Test
    @DisplayName("없는 회원이면 회원 없음 예외가 발생한다")
    void 없는_회원이면_예외가_발생한다() {
        // given
        given(memberRepository.existsById(99L)).willReturn(false);

        // when & then
        assertThatThrownBy(() -> service().export(99L, FROM, TO, 10))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.MEMBER_NOT_FOUND);
    }

    private SensorWindowExportService service() {
        if (sensorRawReader == null) {
            sensorRawReader = new SensorRawReader(s3Service, mock(SensorRawRepository.class));
        }
        return new SensorWindowExportService(memberRepository, locationFixRepository, deviceHeartbeatRepository,
                deviceEventRepository, sensorBatchRepository,
                new SensorLossDiagnostics(sensorDroppedRangeRepository, sensorBatchRejectionRepository),
                sensorRawReader, objectMapper);
    }

    @Test
    @DisplayName("원문이 전용 객체, 임시 보관, 묶음 객체에 나뉘어 있어도 CSV가 모두 전용 객체일 때와 같다")
    void 원문이_나뉘어_있어도_CSV가_같다() throws Exception {
        // given
        given(memberRepository.existsById(28L)).willReturn(true);
        List<byte[]> payloads = new ArrayList<>();
        List<SensorBatch> batches = new ArrayList<>();
        for (int index = 0; index < 4; index++) {
            byte[] payload = "{\"batch_id\":\"h%d\",\"stream\":\"hr\",\"samples\":[{\"bpm\":%d,\"ts_ms\":%d,\"accuracy\":\"HIGH\"}]}"
                    .formatted(index, 70 + index, FROM_MS + index * 1_000L).getBytes(UTF_8);
            payloads.add(payload);
            batches.add(SensorRawFixture.batch(null, "h" + index, "hr", null, payload));
        }
        given(sensorBatchRepository.findMemberWindowBatches(28L, FROM_MS, FROM_MS + 18 * 60_000)).willReturn(batches);

        // when
        sensorRawReader = SensorRawFixture.ownObjects(batches, payloads);
        Map<String, String> own = unzip(service().export(28L, FROM, TO, 0).bytes());
        sensorRawReader = SensorRawFixture.mixedStates(batches, payloads);
        Map<String, String> mixed = unzip(service().export(28L, FROM, TO, 0).bytes());

        // then: 요약에는 만든 시각이 있어 뺀다
        own.remove("summary.csv");
        mixed.remove("summary.csv");
        assertThat(mixed).isEqualTo(own);
        assertThat(mixed.get("hr.csv").lines()).hasSize(5);
    }

    /** 대조에 쓰는 값만 채운 심박 묶음. 원문은 손상으로 두어 hr.csv 펼치기는 건너뛴다. */
    private SensorBatch gapBatch(long seq, long measuredStartMs, SensorIngestChannel channel) {
        SensorBatch batch = mock(SensorBatch.class);
        given(batch.getBatchId()).willReturn("h" + seq);
        given(batch.getStream()).willReturn("hr");
        given(batch.getDeviceId()).willReturn("gw-1");
        given(batch.getSessionId()).willReturn("s-01");
        given(batch.getSeq()).willReturn(seq);
        given(batch.getMeasuredAtStartMs()).willReturn(measuredStartMs);
        given(batch.getMeasuredAtEndMs()).willReturn(measuredStartMs + 1_000);
        given(batch.getIngestChannel()).willReturn(channel);
        given(batch.getS3Key()).willReturn("sensor/h" + seq + ".json");
        given(s3Service.downloadBytes("sensor/h" + seq + ".json")).willReturn("{not json".getBytes(UTF_8));
        return batch;
    }

    private SensorBatch batch(String batchId, String stream, String s3Key) {
        SensorBatch batch = mock(SensorBatch.class);
        given(batch.getBatchId()).willReturn(batchId);
        given(batch.getStream()).willReturn(stream);
        given(batch.getSessionId()).willReturn("s-" + batchId);
        given(batch.getSeq()).willReturn(1L);
        given(batch.getS3Key()).willReturn(s3Key);
        given(batch.getMeasuredAtStartMs()).willReturn(FROM_MS);
        given(batch.getMeasuredAtEndMs()).willReturn(FROM_MS + 1_000);
        return batch;
    }

    private Map<String, String> unzip(byte[] bytes) throws IOException {
        Map<String, String> entries = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                entries.put(entry.getName(), new String(zip.readAllBytes(), UTF_8));
            }
        }
        return entries;
    }
}

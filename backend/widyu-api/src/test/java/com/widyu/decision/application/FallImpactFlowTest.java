package com.widyu.decision.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.widyu.decision.DecisionRecord;
import com.widyu.decision.FallImpact;
import com.widyu.decision.repository.FallImpactRepository;
import com.widyu.device.repository.DeviceEventRepository;
import com.widyu.global.config.JpaAuditingConfig;
import com.widyu.global.infrastructure.s3.S3Service;
import com.widyu.global.properties.SensorProperties;
import com.widyu.heart.repository.HeartRateEventRepository;
import com.widyu.incident.IncidentKind;
import com.widyu.incident.application.IncidentService;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.member.repository.MemberRepository;
import com.widyu.sensor.SensorBatch;
import com.widyu.sensor.application.SensorRawReader;
import com.widyu.sensor.dto.request.SensorBatchRequest;
import com.widyu.sensor.repository.SensorBatchRepository;
import com.widyu.sensor.repository.SensorRawRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 실제 저장소(H2)로 충격 묶기와 대기 사건 폴링을 확인한다(LLD-0221 5.2, 5.3). 판정 서버, S3, 사건은 목이다.
 * 동시 수신의 잠금 순서는 H2로 보이지 않아 {@code FallImpactConcurrentDetectMySqlTest}가 따로 본다.
 */
@DataJpaTest
@ActiveProfiles("test")
@Import(JpaAuditingConfig.class)
@DisplayName("넘어짐 충격 사건 묶기와 폴링 저장소 테스트")
class FallImpactFlowTest {

    private static final long T0 = 1_765_500_000_000L;
    private static final long PEAK = T0 + 302_000L;
    private static final long SAMPLE_MS = 20L;

    @Autowired private FallImpactRepository fallImpactRepository;
    @Autowired private SensorBatchRepository sensorBatchRepository;
    @Autowired private MemberRepository memberRepository;
    @Autowired private PlatformTransactionManager transactionManager;

    @Test
    @DisplayName("앞 충격의 마지막 초에서 60초 안의 충격은 같은 사건이고 61초 뒤의 충격은 새 사건이다")
    void 육십초_안의_충격은_같은_사건이고_육십일초_뒤는_새_사건이다() {
        // given
        Member senior = senior();
        Mocks mocks = new Mocks();
        FallAssessmentService service = service(mocks, PEAK + 200_000L);

        // when
        detect(service, senior, "01j8zfall00000000000000001", PEAK, 2_500);
        detect(service, senior, "01j8zfall00000000000000002", PEAK + 60_000L, 2_000);
        detect(service, senior, "01j8zfall00000000000000003", PEAK + 121_000L, 3_000);

        // then
        List<FallImpact> impacts = fallImpactRepository.findAll();
        assertThat(impacts).hasSize(2);
        FallImpact first = impacts.get(0);
        assertThat(first.getFirstOverMs()).isEqualTo(PEAK);
        assertThat(first.getLastOverMs()).isEqualTo(PEAK + 60_000L);
        assertThat(first.getPeakMs()).isEqualTo(PEAK);
        assertThat(impacts.get(1).getFirstOverMs()).isEqualTo(PEAK + 121_000L);
    }

    @Test
    @DisplayName("새 batch_id로 다시 보낸 같은 묶음은 사건이 대기 중이든 이미 불렸든 새 사건을 만들지 않는다")
    void 재전송_계보_묶음은_새_사건을_만들지_않는다() {
        // given
        Member senior = senior();
        FallAssessmentService service = service(new Mocks(), PEAK + 1_000L);
        detect(service, senior, "01j8zfall00000000000000001", PEAK, 2_500);
        FallImpact opened = fallImpactRepository.findAll().get(0);

        // when
        detect(service, senior, "01j8zfall00000000000000011", PEAK, 2_500);
        fallImpactRepository.markCalled(opened.getId(), opened, PEAK + 15_000L, true, java.time.LocalDateTime.now());
        detect(service, senior, "01j8zfall00000000000000012", PEAK, 2_500);

        // then
        List<FallImpact> impacts = fallImpactRepository.findAll();
        assertThat(impacts).hasSize(1);
        assertThat(impacts.get(0).getStatus()).isEqualTo(FallImpact.Status.CALLED);
    }

    @Test
    @DisplayName("한 사건에 충격 묶음, 재전송, 60초 안 재충격이 모두 와도 판정 호출, 판정 기록, 사건 열기가 한 번이다")
    void 한_사건에_묶음이_여럿_와도_판정과_사건은_한_번이다() {
        // given
        Member senior = senior();
        Mocks mocks = new Mocks();
        detect(service(mocks, PEAK + 1_000L), senior, "01j8zfall00000000000000001", PEAK, 2_500);
        detect(service(mocks, PEAK + 2_000L), senior, "01j8zfall00000000000000011", PEAK, 2_500);
        detect(service(mocks, PEAK + 31_000L), senior, "01j8zfall00000000000000002", PEAK + 30_000L, 2_000);
        saveBatch(senior, "01j8zfall00000000000000009", PEAK + 11_000L, PEAK + 12_000L);
        given(mocks.client.assess(any())).willReturn(
                new FallAssessmentClient.Result("ALERT", "widyu-ai-fall", "emerg-v2", "band60", "emerg_layer"));

        // when: 15초 뒤 폴링, 그 뒤 재시작한 새 인스턴스의 폴링
        service(mocks, PEAK + 15_000L).pollDue();
        service(mocks, PEAK + 16_000L).pollDue();

        // then
        then(mocks.client).should(times(1)).assess(any());
        then(mocks.decisions).should(times(1)).save(any(DecisionRecord.class));
        then(mocks.incidents).should(times(1)).openForAlert(any(DecisionRecord.class), any(IncidentKind.class));
        FallImpact impact = fallImpactRepository.findAll().get(0);
        assertThat(impact.getStatus()).isEqualTo(FallImpact.Status.CALLED);
        assertThat(impact.getPostReady()).isTrue();
    }

    @Test
    @DisplayName("서버 재시작 전에 남은 대기 사건을 새 인스턴스의 폴링이 부른다")
    void 재시작_전에_남은_대기_사건을_새_인스턴스가_부른다() {
        // given
        Member senior = senior();
        SensorBatch trigger = saveBatch(senior, "01j8zfall00000000000000001", PEAK - 500L, PEAK + 500L);
        fallImpactRepository.save(FallImpact.open(senior.getId(), trigger.getBatchId(), PEAK, PEAK, PEAK, 2_500,
                FallImpact.Status.PENDING));
        Mocks mocks = new Mocks();
        given(mocks.client.assess(any())).willReturn(
                new FallAssessmentClient.Result("NO_ALERT", "widyu-ai-fall", "emerg-v2", "below", "emerg_layer"));

        // when: 충격 뒤 10초 가속이 없어 60초까지 기다린 뒤 부른다
        service(mocks, PEAK + 60_000L).pollDue();

        // then
        then(mocks.client).should(times(1)).assess(any());
        FallImpact impact = fallImpactRepository.findAll().get(0);
        assertThat(impact.getStatus()).isEqualTo(FallImpact.Status.CALLED);
        assertThat(impact.getPostReady()).isFalse();
        assertThat(impact.getCalledAtMs()).isEqualTo(PEAK + 60_000L);
    }

    @Test
    @DisplayName("크기가 같은 충격이 늦은 것부터 도착해도 가장 센 초는 이른 쪽이다")
    void 크기가_같은_충격이_역순으로_와도_가장_센_초는_이른_쪽이다() {
        // given
        Member senior = senior();
        FallAssessmentService service = service(new Mocks(), PEAK + 30_000L);

        // when
        detect(service, senior, "01j8zfall00000000000000021", PEAK + 20_000L, 2_500);
        detect(service, senior, "01j8zfall00000000000000022", PEAK, 2_500);

        // then
        FallImpact impact = fallImpactRepository.findAll().get(0);
        assertThat(impact.getPeakMs()).isEqualTo(PEAK);
        assertThat(impact.getFirstOverMs()).isEqualTo(PEAK);
    }

    @Test
    @DisplayName("폴링이 읽은 뒤 더 센 충격이 합쳐진 사건은 옛 값으로 부르기로 잡히지도 늦음이 되지도 않는다")
    void 읽은_뒤_가장_센_초가_바뀐_사건은_옛_값으로_잡히지_않는다() {
        // given
        Member senior = senior();
        FallAssessmentService service = service(new Mocks(), PEAK + 30_000L);
        detect(service, senior, "01j8zfall00000000000000031", PEAK, 2_500);
        FallImpact opened = fallImpactRepository.findAll().get(0);
        // 폴링이 읽어 둔 값. 영속 엔티티는 아래 합치기가 바꾸므로 따로 떠 둔다.
        FallImpact read = FallImpact.open(senior.getId(), opened.getTriggerBatchId(), opened.getFirstOverMs(),
                opened.getLastOverMs(), opened.getPeakMs(), opened.getPeakMg(), FallImpact.Status.PENDING);
        detect(service, senior, "01j8zfall00000000000000032", PEAK + 10_000L, 4_000);

        // when
        int called = fallImpactRepository.markCalled(opened.getId(), read, PEAK + 15_000L, true,
                java.time.LocalDateTime.now());
        int late = fallImpactRepository.markLate(opened.getId(), read.getPeakMs(), java.time.LocalDateTime.now());

        // then
        assertThat(called).isZero();
        assertThat(late).isZero();
        FallImpact impact = fallImpactRepository.findAll().get(0);
        assertThat(impact.getStatus()).isEqualTo(FallImpact.Status.PENDING);
        assertThat(impact.getPeakMs()).isEqualTo(PEAK + 10_000L);
    }

    @Test
    @DisplayName("폴링이 읽은 뒤 같은 초에 더 센 표본이 합쳐진 사건은 옛 크기로 부르기로 잡히지 않는다")
    void 읽은_뒤_가장_센_초의_크기가_바뀐_사건은_옛_값으로_잡히지_않는다() {
        // given
        Member senior = senior();
        FallAssessmentService service = service(new Mocks(), PEAK + 30_000L);
        detect(service, senior, "01j8zfall00000000000000051", PEAK, 2_500);
        FallImpact opened = fallImpactRepository.findAll().get(0);
        FallImpact read = FallImpact.open(senior.getId(), opened.getTriggerBatchId(), opened.getFirstOverMs(),
                opened.getLastOverMs(), opened.getPeakMs(), opened.getPeakMg(), FallImpact.Status.PENDING);
        detect(service, senior, "01j8zfall00000000000000052", PEAK, 3_000);

        // when
        int called = fallImpactRepository.markCalled(opened.getId(), read, PEAK + 15_000L, true,
                java.time.LocalDateTime.now());

        // then
        assertThat(called).isZero();
        FallImpact impact = fallImpactRepository.findAll().get(0);
        assertThat(impact.getStatus()).isEqualTo(FallImpact.Status.PENDING);
        assertThat(impact.getPeakMs()).isEqualTo(PEAK);
        assertThat(impact.getPeakMg()).isEqualTo(3_000);
    }

    @Test
    @DisplayName("가속 없이 자이로만 담은 묶음과 충격 뒤 구간을 건너뛰고 시작한 묶음은 충격 뒤 가속 도착으로 보지 않는다")
    void 가속_없는_묶음과_한참_뒤_시작한_묶음은_충격_뒤_가속_도착으로_보지_않는다() {
        // given
        Member senior = senior();
        sensorBatchRepository.save(batch(senior, "01j8zfall00000000000000041", PEAK - 1_000L, PEAK + 12_000L, 0));

        sensorBatchRepository.save(batch(senior, "01j8zfall00000000000000043", PEAK + 30_000L, PEAK + 35_000L, 3));

        // when
        boolean gyroOnly = sensorBatchRepository.existsFallPostAcc(
                senior.getId(), "imu_watch", PEAK - 20_000L, PEAK + 11_000L);
        sensorBatchRepository.save(batch(senior, "01j8zfall00000000000000042", PEAK - 1_000L, PEAK + 12_000L, 3));
        boolean withAcc = sensorBatchRepository.existsFallPostAcc(
                senior.getId(), "imu_watch", PEAK - 20_000L, PEAK + 11_000L);

        // then
        assertThat(gyroOnly).isFalse();
        assertThat(withAcc).isTrue();
    }

    private void detect(FallAssessmentService service, Member senior, String batchId, long impactMs, int impactMg) {
        SensorBatch batch = saveBatch(senior, batchId, impactMs - SAMPLE_MS, impactMs + SAMPLE_MS);
        SensorBatchRequest.Axis acc = new SensorBatchRequest.Axis(50.0, 3,
                String.valueOf((impactMs - SAMPLE_MS - T0) * 1_000_000L),
                List.of(SAMPLE_MS * 1_000_000L, SAMPLE_MS * 1_000_000L),
                List.of(List.of(0, 0, 1000), List.of(impactMg, 0, 0), List.of(0, 0, 1000)), null, null, null, null);
        service.detect(batch, new SensorBatchRequest.Clock("b1", "cm-1", "0", T0, 1.0), acc);
    }

    private SensorBatch saveBatch(Member senior, String batchId, long startMs, long endMs) {
        return sensorBatchRepository.save(batch(senior, batchId, startMs, endMs, 3));
    }

    private SensorBatch batch(Member senior, String batchId, long startMs, long endMs, int accN) {
        return SensorBatch.builder()
                .batchId(batchId)
                .member(senior)
                .stream("imu_watch")
                .source("watch")
                .deviceId("gw-3f2a")
                .sessionId("s-1")
                .seq(1L)
                .bootId("b1")
                .clockMappingId("cm-1")
                .anchorElapsedNs(0L)
                .anchorEpochMs(T0)
                .uncertaintyMs(1.0)
                .measuredAtStartMs(startMs)
                .measuredAtEndMs(endMs)
                .serverReceivedAtMs(endMs + 500L)
                .acceptedAtMs(endMs + 500L)
                .persistedAtMs(endMs + 500L)
                .modelAvailableAtServerMs(endMs + 500L)
                .onBody(true)
                .qualityStatus("OK")
                .accN(accN)
                .gyroBackfill(accN == 0)
                .isResend(false)
                .s3Key("sensor/" + batchId + ".json")
                .byteSize(10)
                .payloadSha256("a".repeat(64))
                .configMismatch(false)
                .build();
    }

    private Member senior() {
        return memberRepository.save(Member.createMember(MemberType.SENIOR, "시니어", "01012345678"));
    }

    private FallAssessmentService service(Mocks mocks, long nowMs) {
        SensorProperties.Config config = new SensorProperties.Config(
                "continuous", 50, 1, 1.8, 2, 10, 1, 5, 60, 60, 60, "product", true, 10);
        SensorProperties properties = new SensorProperties(32_768, config, null,
                new SensorProperties.FallAi(true, "", "/api/fall", 300, 15, 60, 300, "widyu-server", "abstain-v1"),
                null, null, null, null);
        return new FallAssessmentService(properties, sensorBatchRepository, mocks.heartRates, mocks.deviceEvents,
                fallImpactRepository, memberRepository, mocks.client, mocks.decisions, mocks.incidents,
                new SensorRawReader(mocks.s3, mock(SensorRawRepository.class)),
                new ObjectMapper(), transactionManager, mocks.meterRegistry,
                Clock.fixed(Instant.ofEpochMilli(nowMs), ZoneOffset.UTC));
    }

    /** 판정 서버, S3, 심박, 화면 기록, 판정 저장, 사건은 목이다. S3 원문은 가장 센 초 근처 가속 둘이다. */
    private static final class Mocks {
        private final FallAssessmentClient client = mock(FallAssessmentClient.class);
        private final DecisionRecordPersistenceService decisions = mock(DecisionRecordPersistenceService.class);
        private final IncidentService incidents = mock(IncidentService.class);
        private final HeartRateEventRepository heartRates = mock(HeartRateEventRepository.class);
        private final DeviceEventRepository deviceEvents = mock(DeviceEventRepository.class);
        private final S3Service s3 = mock(S3Service.class);
        private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

        private Mocks() {
            given(s3.downloadBytes(any())).willReturn(("{\"acc\":{\"fs_hz_requested\":50,\"n\":2,\"t0_elapsed_ns\":\""
                    + (PEAK - T0) * 1_000_000L + "\",\"dt_ns\":[20000000],\"mg\":[[2500,0,0],[0,0,1000]]}}")
                    .getBytes(StandardCharsets.UTF_8));
            given(heartRates.findByMemberIdAndMeasuredAtBetweenOrderByMeasuredAtAsc(anyLong(), any(), any()))
                    .willReturn(List.of());
            given(deviceEvents.findByMemberIdAndOccurredAtMsBetweenOrderByOccurredAtMsAsc(anyLong(), anyLong(),
                    anyLong())).willReturn(List.of());
        }
    }
}

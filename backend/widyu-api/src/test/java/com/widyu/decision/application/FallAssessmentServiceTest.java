package com.widyu.decision.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.widyu.decision.DecisionRecord;
import com.widyu.decision.FallImpact;
import com.widyu.decision.repository.FallImpactRepository;
import com.widyu.device.DeviceEvent;
import com.widyu.device.repository.DeviceEventRepository;
import com.widyu.global.infrastructure.s3.S3Service;
import com.widyu.global.properties.SensorProperties;
import com.widyu.heart.HeartRateEvent;
import com.widyu.heart.HeartRateStatus;
import com.widyu.heart.repository.HeartRateEventRepository;
import com.widyu.incident.IncidentKind;
import com.widyu.incident.application.IncidentService;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.member.repository.MemberRepository;
import com.widyu.sensor.SensorBatch;
import com.widyu.sensor.application.SensorRawFixture;
import com.widyu.sensor.application.SensorRawReader;
import com.widyu.sensor.dto.request.SensorBatchRequest;
import com.widyu.sensor.repository.SensorBatchRepository;
import com.widyu.sensor.repository.SensorRawRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.client.HttpClientErrorException;

@ExtendWith(MockitoExtension.class)
@DisplayName("FallAssessmentService 단위 테스트")
class FallAssessmentServiceTest {

    // 1초 경계에 맞춘 시각. 가장 센 초는 T0 + 302초다.
    private static final long T0 = 1_765_500_000_000L;
    private static final long PEAK = T0 + 302_000L;
    private static final long WINDOW_START = PEAK - 300_000L;
    private static final long WINDOW_END = PEAK + 15_000L;
    private static final Long MEMBER_ID = 1L;
    private static final Long IMPACT_ID = 7L;
    private static final String TRIGGER_ID = "01j8zimu000000000000000001";
    private static final long SAMPLE_MS = 20L;
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    @Mock private SensorBatchRepository sensorBatchRepository;
    @Mock private HeartRateEventRepository heartRateEventRepository;
    @Mock private DeviceEventRepository deviceEventRepository;
    @Mock private FallImpactRepository fallImpactRepository;
    @Mock private MemberRepository memberRepository;
    @Mock private FallAssessmentClient fallAssessmentClient;
    @Mock private DecisionRecordPersistenceService decisionRecordPersistenceService;
    @Mock private IncidentService incidentService;
    @Mock private S3Service s3Service;
    private SensorRawReader sensorRawReader;
    @Mock private PlatformTransactionManager transactionManager;
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

    // ---------------- 충격 찾기와 묶기 ----------------

    @Test
    @DisplayName("스위치가 꺼져 있으면 문턱을 넘는 워치 묶음도 사건을 만들지 않고 판정 스레드도 만들지 않는다")
    void 스위치가_꺼져_있으면_사건도_판정_스레드도_만들지_않는다() {
        // given
        FallAssessmentService service = service(false, PEAK + 1_000L);

        // when
        service.start();
        service.detect(batch("imu_watch", null), deviceClock(), acc(PEAK - T0, List.of(List.of(4000, 0, 0))));

        // then
        assertThat(service.running()).isFalse();
        then(memberRepository).should(never()).findByIdForUpdate(anyLong());
        then(fallImpactRepository).should(never()).save(any(FallImpact.class));
    }

    @Test
    @DisplayName("충격 표시 없는 워치 묶음의 1초 칸 최대 크기가 정확히 1.8g면 그 칸으로 대기 사건을 연다")
    void 충격_표시_없는_워치_묶음이_문턱과_같으면_대기_사건을_연다() {
        // given
        givenMemberLocked();
        given(fallImpactRepository.findOverlapping(MEMBER_ID, PEAK - 60_000L, PEAK + 60_000L)).willReturn(List.of());
        given(fallImpactRepository.save(any(FallImpact.class))).willAnswer(invocation -> invocation.getArgument(0));
        List<List<Integer>> rows = List.of(List.of(0, -1000, 0), List.of(1800, 0, 0), List.of(0, -1000, 0));

        // when
        service(true, PEAK + 1_000L).detect(batch("imu_watch", null), deviceClock(), acc(PEAK - T0 - SAMPLE_MS, rows));

        // then
        FallImpact saved = savedImpact();
        assertThat(saved.getStatus()).isEqualTo(FallImpact.Status.PENDING);
        assertThat(saved.getFirstOverMs()).isEqualTo(PEAK);
        assertThat(saved.getLastOverMs()).isEqualTo(PEAK);
        assertThat(saved.getPeakMs()).isEqualTo(PEAK);
        assertThat(saved.getPeakMg()).isEqualTo(1800);
        assertThat(saved.getTriggerBatchId()).isEqualTo(TRIGGER_ID);
        assertThat(saved.getMemberId()).isEqualTo(MEMBER_ID);
    }

    @Test
    @DisplayName("1초 칸 최대 크기가 1.8g 미만이면 사건을 만들지 않고 회원 행도 잠그지 않는다")
    void 문턱_미만이면_사건을_만들지_않는다() {
        // when
        service(true, PEAK + 1_000L).detect(batch("imu_watch", null), deviceClock(),
                acc(PEAK - T0, List.of(List.of(1799, 0, 0), List.of(0, 1799, 0))));

        // then
        then(memberRepository).should(never()).findByIdForUpdate(anyLong());
        then(fallImpactRepository).should(never()).save(any(FallImpact.class));
    }

    @Test
    @DisplayName("폰 IMU 묶음은 크기가 문턱을 넘어도 사건을 만들지 않는다")
    void 폰_묶음은_사건을_만들지_않는다() {
        // when
        service(true, PEAK + 1_000L).detect(batch("imu_phone", null), deviceClock(),
                acc(PEAK - T0, List.of(List.of(4000, 0, 0))));

        // then
        then(fallImpactRepository).should(never()).save(any(FallImpact.class));
    }

    @Test
    @DisplayName("옛 워치 앱의 충격 표시만 있고 가속이 문턱 미만이면 사건을 만들지 않는다")
    void 옛_앱_충격_표시만_있고_가속이_문턱_미만이면_사건을_만들지_않는다() {
        // when
        service(true, PEAK + 1_000L).detect(batch("imu_watch", "impact"), deviceClock(),
                acc(PEAK - T0, List.of(List.of(0, -1000, 0))));

        // then
        then(fallImpactRepository).should(never()).save(any(FallImpact.class));
    }

    @Test
    @DisplayName("겹치는 대기 사건이 있으면 새 사건 없이 범위를 넓히고 더 센 칸으로 가장 센 초를 옮긴다")
    void 겹치는_대기_사건이_있으면_범위와_가장_센_초를_넓힌다() {
        // given
        givenMemberLocked();
        FallImpact existing = impact(PEAK - 30_000L, PEAK - 30_000L, 1900, FallImpact.Status.PENDING);
        given(fallImpactRepository.findOverlapping(MEMBER_ID, PEAK - 60_000L, PEAK + 60_000L))
                .willReturn(List.of(existing));

        // when
        service(true, PEAK + 1_000L).detect(batch("imu_watch", null), deviceClock(),
                acc(PEAK - T0, List.of(List.of(2500, 0, 0))));

        // then
        assertThat(existing.getFirstOverMs()).isEqualTo(PEAK - 30_000L);
        assertThat(existing.getLastOverMs()).isEqualTo(PEAK);
        assertThat(existing.getPeakMs()).isEqualTo(PEAK);
        assertThat(existing.getPeakMg()).isEqualTo(2500);
        then(fallImpactRepository).should(never()).save(any(FallImpact.class));
    }

    @Test
    @DisplayName("이미 부른 사건에 다시 온 충격은 범위만 넓히고 가장 센 초는 판정 때 값 그대로 둔다")
    void 이미_부른_사건에_다시_온_충격은_범위만_넓힌다() {
        // given
        givenMemberLocked();
        FallImpact existing = impact(PEAK - 30_000L, PEAK - 30_000L, 1900, FallImpact.Status.CALLED);
        given(fallImpactRepository.findOverlapping(MEMBER_ID, PEAK - 60_000L, PEAK + 60_000L))
                .willReturn(List.of(existing));

        // when
        service(true, PEAK + 1_000L).detect(batch("imu_watch", null), deviceClock(),
                acc(PEAK - T0, List.of(List.of(2500, 0, 0))));

        // then
        assertThat(existing.getLastOverMs()).isEqualTo(PEAK);
        assertThat(existing.getPeakMs()).isEqualTo(PEAK - 30_000L);
        assertThat(existing.getPeakMg()).isEqualTo(1900);
        then(fallImpactRepository).should(never()).save(any(FallImpact.class));
    }

    @Test
    @DisplayName("가장 센 초에서 300초가 넘어 도착한 충격은 늦음 사건으로 열고 늦음 건수를 센다")
    void 가장_센_초에서_300초가_넘어_도착한_충격은_늦음으로_연다() {
        // given
        givenMemberLocked();
        given(fallImpactRepository.findOverlapping(MEMBER_ID, PEAK - 60_000L, PEAK + 60_000L)).willReturn(List.of());
        given(fallImpactRepository.save(any(FallImpact.class))).willAnswer(invocation -> invocation.getArgument(0));

        // when
        service(true, PEAK + 300_001L).detect(batch("imu_watch", null), deviceClock(),
                acc(PEAK - T0, List.of(List.of(2500, 0, 0))));

        // then
        assertThat(savedImpact().getStatus()).isEqualTo(FallImpact.Status.LATE);
        assertThat(counted("late")).isEqualTo(1.0);
    }

    // ---------------- 부르는 시점 ----------------

    @Test
    @DisplayName("폴링은 가장 센 초 + 15초가 지난 대기 사건만 고른다")
    void 폴링은_가장_센_초_15초가_지난_대기_사건만_고른다() {
        // given
        given(fallImpactRepository.findByStatusAndPeakMsLessThanEqualOrderByPeakMsAsc(
                FallImpact.Status.PENDING, PEAK - 1_000L)).willReturn(List.of());

        // when
        service(true, PEAK + 14_000L).pollDue();

        // then
        then(fallAssessmentClient).should(never()).assess(any());
    }

    @Test
    @DisplayName("충격 뒤 10초 가속이 저장돼 있으면 15초 뒤 바로 부르고 기다린 시간과 도착을 판정 기록에 남긴다")
    void 충격_뒤_10초_가속이_있으면_바로_부르고_기다린_시간을_남긴다() {
        // given
        long nowMs = PEAK + 15_000L;
        SensorBatch input = givenDueWithInput(nowMs, true, PEAK + 12_000L);
        given(fallAssessmentClient.assess(any()))
                .willReturn(new FallAssessmentClient.Result("NO_ALERT", "widyu-ai-fall", "emerg-v2", "below", "emerg_layer"));

        // when
        service(true, nowMs).pollDue();

        // then
        DecisionRecord saved = savedRecord();
        assertThat(saved.getDecisionOutput()).isEqualTo("NO_ALERT");
        assertThat(saved.getFallPeakMs()).isEqualTo(PEAK);
        assertThat(saved.getFallPostReady()).isTrue();
        assertThat(saved.getInputCutoffMs() - saved.getFallPeakMs()).isEqualTo(15_000L);
        assertThat(saved.getWindowStartMs()).isEqualTo(WINDOW_START);
        assertThat(saved.getWindowEndMs()).isEqualTo(WINDOW_END);
        assertThat(saved.getFeatureSupportEndMs()).isLessThanOrEqualTo(saved.getInputCutoffMs());
        assertThat(saved.getInputCutoffMs()).isLessThanOrEqualTo(saved.getDecisionAtMs());
        assertThat(saved.getModelAvailableAtServerMaxMs()).isLessThanOrEqualTo(saved.getDecisionAtMs());
        assertThat(saved.getTriggerBatchId()).isEqualTo(TRIGGER_ID);
        assertThat(saved.getStreamIdsUsed()).isEqualTo("[\"" + input.getBatchId() + "\"]");
        assertThat(saved.getRunId()).isNull();
        assertThat(counted("no_alert")).isEqualTo(1.0);
        then(incidentService).should(never()).openForAlert(any(DecisionRecord.class), any());
    }

    @Test
    @DisplayName("충격 뒤 10초 가속이 없으면 가장 센 초 + 60초 전에는 부르지 않는다")
    void 충격_뒤_10초_가속이_없으면_60초_전에는_부르지_않는다() {
        // given
        long nowMs = PEAK + 59_999L;
        given(fallImpactRepository.findByStatusAndPeakMsLessThanEqualOrderByPeakMsAsc(
                FallImpact.Status.PENDING, nowMs - 15_000L)).willReturn(List.of(pendingImpact()));
        givenPostReady(false);

        // when
        service(true, nowMs).pollDue();

        // then
        then(fallImpactRepository).should(never()).markCalled(anyLong(), any(), anyLong(), anyBoolean(), any());
        then(fallAssessmentClient).should(never()).assess(any());
    }

    @Test
    @DisplayName("기다리는 사이 충격 뒤 10초 가속이 저장되면 60초를 기다리지 않고 그 폴링에서 부른다")
    void 기다리는_사이_충격_뒤_10초_가속이_오면_60초_전에_부른다() {
        // given
        long nowMs = PEAK + 30_000L;
        givenDueWithInput(nowMs, true, PEAK + 25_000L);
        given(fallAssessmentClient.assess(any()))
                .willReturn(new FallAssessmentClient.Result("NO_ALERT", "widyu-ai-fall", "emerg-v2", "below", "emerg_layer"));

        // when
        service(true, nowMs).pollDue();

        // then
        DecisionRecord saved = savedRecord();
        assertThat(saved.getFallPostReady()).isTrue();
        assertThat(saved.getInputCutoffMs() - saved.getFallPeakMs()).isEqualTo(30_000L);
    }

    @Test
    @DisplayName("가장 센 초 + 60초가 지나면 충격 뒤 10초 가속 없이 있는 자료로 부르고 미도착으로 남긴다")
    void 가장_센_초_60초가_지나면_있는_자료로_부르고_미도착으로_남긴다() {
        // given
        long nowMs = PEAK + 60_000L;
        givenDueWithInput(nowMs, false, PEAK + 5_000L);
        given(fallAssessmentClient.assess(any()))
                .willReturn(new FallAssessmentClient.Result("NO_ALERT", "widyu-ai-fall", "emerg-v2", "below", "emerg_layer"));

        // when
        service(true, nowMs).pollDue();

        // then
        DecisionRecord saved = savedRecord();
        assertThat(saved.getFallPostReady()).isFalse();
        assertThat(saved.getInputCutoffMs() - saved.getFallPeakMs()).isEqualTo(60_000L);
        assertThat(saved.getWindowEndMs()).isEqualTo(WINDOW_END);
    }

    @Test
    @DisplayName("가장 센 초에서 300초가 넘은 대기 사건은 늦음으로 두고 부르지 않는다")
    void 가장_센_초에서_300초가_넘은_대기_사건은_늦음으로_둔다() {
        // given
        long nowMs = PEAK + 300_001L;
        given(fallImpactRepository.findByStatusAndPeakMsLessThanEqualOrderByPeakMsAsc(
                FallImpact.Status.PENDING, nowMs - 15_000L)).willReturn(List.of(pendingImpact()));
        given(fallImpactRepository.markLate(eq(IMPACT_ID), eq(PEAK), any(LocalDateTime.class))).willReturn(1);

        // when
        service(true, nowMs).pollDue();

        // then
        assertThat(counted("late")).isEqualTo(1.0);
        then(fallAssessmentClient).should(never()).assess(any());
    }

    @Test
    @DisplayName("다른 실행이 먼저 부르기로 잡은 사건은 부르지 않는다")
    void 다른_실행이_먼저_잡은_사건은_부르지_않는다() {
        // given
        long nowMs = PEAK + 15_000L;
        given(fallImpactRepository.findByStatusAndPeakMsLessThanEqualOrderByPeakMsAsc(
                FallImpact.Status.PENDING, nowMs - 15_000L)).willReturn(List.of(pendingImpact()));
        givenPostReady(true);
        given(fallImpactRepository.markCalled(eq(IMPACT_ID), any(FallImpact.class), eq(nowMs), eq(true), any(LocalDateTime.class)))
                .willReturn(0);

        // when
        service(true, nowMs).pollDue();

        // then
        then(fallAssessmentClient).should(never()).assess(any());
    }

    @Test
    @DisplayName("폴링 조회가 예외를 던져도 밖으로 내지 않아 다음 폴링이 돈다")
    void 폴링_조회가_예외를_던져도_밖으로_내지_않는다() {
        // given
        given(fallImpactRepository.findByStatusAndPeakMsLessThanEqualOrderByPeakMsAsc(any(), anyLong()))
                .willThrow(new IllegalStateException("db down"));

        // when & then
        assertThatCode(() -> service(true, PEAK + 15_000L).pollDue()).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("스위치가 켜져 있으면 공용 스케줄러가 아닌 전용 판정 스레드를 만들고 종료 때 멈춘다")
    void 스위치가_켜져_있으면_전용_판정_스레드를_만든다() {
        // given
        FallAssessmentService service = service(true, PEAK);

        // when
        service.start();
        boolean runningAfterStart = service.running();
        service.stop();

        // then
        assertThat(runningAfterStart).isTrue();
        assertThat(service.running()).isFalse();
    }

    @Test
    @DisplayName("판정 설정 순서가 window-after-sec <= wait-max-sec < late-sec가 아니면 설정을 만들 수 없다")
    void 판정_설정_순서가_어긋나면_설정을_만들_수_없다() {
        assertThatThrownBy(() -> new SensorProperties.FallAi(true, "", "/api/fall", 300, 61, 60, 300, "s", "v"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SensorProperties.FallAi(true, "", "/api/fall", 300, 15, 300, 300, "s", "v"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---------------- 요청 본문 ----------------

    @Test
    @DisplayName("창은 충격 첫 초 300초 앞부터 가장 센 초 15초 뒤까지이고 그 안의 워치 가속만 시각순으로 한 번씩 싣는다")
    @SuppressWarnings("unchecked")
    void 창_안의_워치_가속만_시각순으로_싣는다() {
        // given
        long nowMs = PEAK + 15_000L;
        SensorBatch before = watchBatch("01j8zimu000000000000000011", "sensor/before.json", PEAK);
        SensorBatch impact = watchBatch("01j8zimu000000000000000012", "sensor/impact.json", PEAK + 1_000L);
        SensorBatch resend = watchBatch("01j8zimu000000000000000013", "sensor/resend.json", PEAK + 2_000L);
        SensorBatch after = watchBatch("01j8zimu000000000000000014", "sensor/after.json", PEAK + 14_000L);
        givenDue(nowMs, true, impactBatch());
        given(sensorBatchRepository.findFallInputBatches(MEMBER_ID, List.of("imu_watch"),
                WINDOW_START - 20_000L, WINDOW_START, WINDOW_END, nowMs))
                .willReturn(List.of(before, impact, resend, after));
        given(s3Service.downloadBytes("sensor/before.json"))
                .willReturn(payload(WINDOW_START - 2 * SAMPLE_MS, rows(1, 3), null));
        given(s3Service.downloadBytes("sensor/impact.json"))
                .willReturn(payload(PEAK - SAMPLE_MS, rows(10, 3), null));
        given(s3Service.downloadBytes("sensor/resend.json"))
                .willReturn(payload(PEAK - SAMPLE_MS, rows(10, 3), null));
        given(s3Service.downloadBytes("sensor/after.json"))
                .willReturn(payload(WINDOW_END, rows(20, 2), null));
        HeartRateEvent heartRate = HeartRateEvent.of(member(), 71,
                LocalDateTime.ofInstant(Instant.ofEpochMilli(PEAK - 1_000L), SEOUL), HeartRateStatus.NORMAL, "HIGH",
                "01j8zhr0000000000000000001");
        given(heartRateEventRepository.findByMemberIdAndMeasuredAtBetweenOrderByMeasuredAtAsc(
                MEMBER_ID, seoul(WINDOW_START), seoul(WINDOW_END))).willReturn(List.of(heartRate));
        given(deviceEventRepository.findByMemberIdAndOccurredAtMsBetweenOrderByOccurredAtMsAsc(
                MEMBER_ID, WINDOW_START, WINDOW_END)).willReturn(List.of());
        given(fallAssessmentClient.assess(any()))
                .willReturn(new FallAssessmentClient.Result("NO_ALERT", "widyu-ai-fall", "emerg-v2", "below", "emerg_layer"));

        // when
        service(true, nowMs).pollDue();

        // then
        Map<String, Object> body = sentBody();
        Map<String, Object> acc = (Map<String, Object>) body.get("acc");
        assertThat(acc.get("t0_ms")).isEqualTo(WINDOW_START);
        assertThat((List<Long>) acc.get("dt_ms"))
                .containsExactly(PEAK - SAMPLE_MS - WINDOW_START, SAMPLE_MS, SAMPLE_MS, WINDOW_END - PEAK - SAMPLE_MS);
        assertThat(((List<JsonNode>) acc.get("mg")).stream().map(node -> node.get(0).asInt()).toList())
                .containsExactly(3, 10, 11, 12, 20);
        assertThat(acc.get("fs_hz_requested")).isEqualTo(50.0);
        assertThat(body).doesNotContainKeys("gyro", "baro", "screen");
        assertThat(body.get("window")).isEqualTo(Map.of("start_ms", WINDOW_START, "end_ms", WINDOW_END));
        assertThat(body.get("trigger")).isEqualTo(Map.of("kind", "SERVER_ACC", "ts_ms", PEAK, "smv_g", 2.77));
        assertThat(body.get("local_offset_s")).isEqualTo(32_400);
        assertThat(body.get("input_cutoff_ms")).isEqualTo(nowMs);
        assertThat(body.get("user_id")).isEqualTo("1");
        assertThat((List<Map<String, Object>>) body.get("hr")).containsExactly(
                Map.of("bpm", 71, "ts_ms", PEAK - 1_000L, "accuracy", "HIGH"));
        then(s3Service).should(times(1)).downloadBytes("sensor/impact.json");
        then(s3Service).should(times(1)).downloadBytes("sensor/resend.json");
    }

    @Test
    @DisplayName("원문이 전용 객체, 임시 보관, 묶음 객체에 나뉘어 있어도 판정 요청이 모두 전용 객체일 때와 같다")
    void 원문이_나뉘어_있어도_판정_요청이_같다() {
        // given
        long nowMs = PEAK + 15_000L;
        List<SensorBatch> inputs = List.of(
                watchBatch("01j8zimu000000000000000011", "", PEAK), watchBatch("01j8zimu000000000000000012", "", PEAK),
                watchBatch("01j8zimu000000000000000013", "", PEAK), watchBatch("01j8zimu000000000000000014", "", PEAK));
        List<byte[]> payloads = List.of(
                payload(PEAK - 40 * SAMPLE_MS, rows(1, 3), null), payload(PEAK - 30 * SAMPLE_MS, rows(4, 3), null),
                payload(PEAK - 20 * SAMPLE_MS, rows(7, 3), null), payload(PEAK - 10 * SAMPLE_MS, rows(10, 3), null));
        givenDue(nowMs, true, impactBatch());
        given(sensorBatchRepository.findFallInputBatches(MEMBER_ID, List.of("imu_watch"),
                WINDOW_START - 20_000L, WINDOW_START, WINDOW_END, nowMs)).willReturn(inputs);
        given(fallAssessmentClient.assess(any()))
                .willReturn(new FallAssessmentClient.Result("NO_ALERT", "widyu-ai-fall", "emerg-v2", "below", "emerg_layer"));

        // when
        sensorRawReader = SensorRawFixture.ownObjects(inputs, payloads);
        service(true, nowMs).pollDue();
        sensorRawReader = SensorRawFixture.mixedStates(inputs, payloads);
        service(true, nowMs).pollDue();

        // then
        org.mockito.ArgumentCaptor<Map<String, Object>> bodies = org.mockito.ArgumentCaptor.captor();
        then(fallAssessmentClient).should(times(2)).assess(bodies.capture());
        assertThat(bodies.getAllValues().get(1)).isEqualTo(bodies.getAllValues().get(0));
        assertThat((List<?>) ((Map<?, ?>) bodies.getValue().get("acc")).get("mg")).hasSize(12);
    }

    @Test
    @DisplayName("사건 첫 초가 가장 센 초보다 60초 넘게 이르면 창은 가장 센 초 360초 앞부터다")
    void 긴_사건은_가장_센_초_360초_앞부터_창을_연다() {
        // given
        long nowMs = PEAK + 15_000L;
        FallImpact longImpact = impact(PEAK - 90_000L, PEAK, 2770, FallImpact.Status.PENDING);
        given(fallImpactRepository.findByStatusAndPeakMsLessThanEqualOrderByPeakMsAsc(
                FallImpact.Status.PENDING, nowMs - 15_000L)).willReturn(List.of(longImpact));
        givenPostReady(true);
        given(fallImpactRepository.markCalled(eq(IMPACT_ID), any(FallImpact.class), eq(nowMs), eq(true), any(LocalDateTime.class)))
                .willReturn(1);
        given(sensorBatchRepository.findByBatchId(TRIGGER_ID)).willReturn(Optional.of(impactBatch()));
        given(sensorBatchRepository.findFallInputBatches(MEMBER_ID, List.of("imu_watch"),
                PEAK - 380_000L, PEAK - 360_000L, WINDOW_END, nowMs)).willReturn(List.of());

        // when
        service(true, nowMs).pollDue();

        // then
        DecisionRecord saved = savedRecord();
        assertThat(saved.getWindowStartMs()).isEqualTo(PEAK - 360_000L);
    }

    @Test
    @DisplayName("창 안에 가속이 없으면 판정 서버를 부르지 않고 ABSTAIN을 기다린 시간과 함께 기록한다")
    void 창_안에_가속이_없으면_부르지_않고_ABSTAIN을_기록한다() {
        // given
        long nowMs = PEAK + 15_000L;
        givenDue(nowMs, true, impactBatch());
        given(sensorBatchRepository.findFallInputBatches(MEMBER_ID, List.of("imu_watch"),
                WINDOW_START - 20_000L, WINDOW_START, WINDOW_END, nowMs)).willReturn(List.of());

        // when
        service(true, nowMs).pollDue();

        // then
        DecisionRecord saved = savedRecord();
        assertThat(saved.getDecisionOutput()).isEqualTo("ABSTAIN_INSUFFICIENT_INPUT");
        assertThat(saved.getDeciderId()).isEqualTo("server");
        assertThat(saved.getFallPeakMs()).isEqualTo(PEAK);
        assertThat(saved.getFallPostReady()).isTrue();
        then(fallAssessmentClient).should(never()).assess(any());
    }

    @Test
    @DisplayName("기압이 있는 묶음이면 창 안 기압을 t0_ms, dt_ms, hpa로 싣는다")
    @SuppressWarnings("unchecked")
    void 기압이_있으면_창_안_기압을_싣는다() {
        // given
        long nowMs = PEAK + 15_000L;
        SensorBatch input = givenDueWithInputPayload(nowMs,
                payload(PEAK - SAMPLE_MS, rows(10, 3), "\"baro\":{\"fs_hz_requested\":10,\"n\":3,"
                        + "\"t0_elapsed_ns\":\"" + (PEAK - T0) * 1_000_000L + "\","
                        + "\"dt_ns\":[100000000,100000000],\"hpa\":[1013.25,1013.26,1013.31]}"));
        given(deviceEventRepository.findByMemberIdAndOccurredAtMsBetweenOrderByOccurredAtMsAsc(
                MEMBER_ID, WINDOW_START, WINDOW_END)).willReturn(List.of());
        given(fallAssessmentClient.assess(any()))
                .willReturn(new FallAssessmentClient.Result("NO_ALERT", "widyu-ai-fall", "emerg-v2", "below", "emerg_layer"));

        // when
        service(true, nowMs).pollDue();

        // then
        Map<String, Object> baro = (Map<String, Object>) sentBody().get("baro");
        assertThat(baro.get("t0_ms")).isEqualTo(PEAK);
        assertThat((List<Long>) baro.get("dt_ms")).containsExactly(100L, 100L);
        assertThat(((List<JsonNode>) baro.get("hpa")).stream().map(JsonNode::asDouble).toList())
                .containsExactly(1013.25, 1013.26, 1013.31);
        assertThat(input.getBatchId()).isEqualTo(TRIGGER_ID);
    }

    @Test
    @DisplayName("창 안의 워치 화면 켜짐과 꺼짐만 screen으로 싣고 폰 화면과 다른 종류 기록은 뺀다")
    @SuppressWarnings("unchecked")
    void 워치_화면_기록만_screen으로_싣는다() {
        // given
        long nowMs = PEAK + 15_000L;
        givenDueWithInputPayload(nowMs, payload(PEAK - SAMPLE_MS, rows(10, 3), null));
        given(deviceEventRepository.findByMemberIdAndOccurredAtMsBetweenOrderByOccurredAtMsAsc(
                MEMBER_ID, WINDOW_START, WINDOW_END)).willReturn(List.of(
                deviceEvent("watch", "SCREEN_OFF", PEAK - 5_000L),
                deviceEvent("phone", "SCREEN_ON", PEAK + 2_000L),
                deviceEvent("watch", "CHARGING_STARTED", PEAK + 2_500L),
                deviceEvent("watch", "SCREEN_ON", PEAK + 3_000L)));
        given(fallAssessmentClient.assess(any()))
                .willReturn(new FallAssessmentClient.Result("NO_ALERT", "widyu-ai-fall", "emerg-v2", "below", "emerg_layer"));

        // when
        service(true, nowMs).pollDue();

        // then
        assertThat((List<Map<String, Object>>) sentBody().get("screen")).containsExactly(
                Map.of("ts_ms", PEAK - 5_000L, "on", false),
                Map.of("ts_ms", PEAK + 3_000L, "on", true));
    }

    // ---------------- 결과와 실패 ----------------

    @Test
    @DisplayName("판정 서버가 404로 실패하면 판정 기록 없이 사건을 부른 상태로 두고 실패 건수를 센다")
    void 판정_서버가_404로_실패하면_판정_기록_없이_실패를_센다() {
        // given
        long nowMs = PEAK + 15_000L;
        givenDueWithInput(nowMs, true, PEAK + 12_000L);
        willThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", null, null, null))
                .given(fallAssessmentClient).assess(any());

        // when
        service(true, nowMs).pollDue();

        // then
        assertThat(counted("failed")).isEqualTo(1.0);
        then(decisionRecordPersistenceService).should(never()).save(any(DecisionRecord.class));
        then(incidentService).should(never()).openForAlert(any(DecisionRecord.class), any());
    }

    @Test
    @DisplayName("판정 서버 응답이 세 값 밖의 결정이면 판정 기록을 남기지 않는다")
    void 세_값_밖의_결정이면_판정_기록을_남기지_않는다() {
        // given
        long nowMs = PEAK + 15_000L;
        givenDueWithInput(nowMs, true, PEAK + 12_000L);
        given(fallAssessmentClient.assess(any()))
                .willReturn(new FallAssessmentClient.Result("MAYBE", "widyu-ai-fall", "emerg-v2", null, null));

        // when
        service(true, nowMs).pollDue();

        // then
        assertThat(counted("failed")).isEqualTo(1.0);
        then(decisionRecordPersistenceService).should(never()).save(any(DecisionRecord.class));
    }

    @Test
    @DisplayName("판정 서버가 위급으로 판정하면 그 판정으로 넘어짐 본인확인 사건이 열린다")
    void 위급_판정이면_넘어짐_사건이_열린다() {
        // given
        long nowMs = PEAK + 15_000L;
        givenDueWithInput(nowMs, true, PEAK + 12_000L);
        given(fallAssessmentClient.assess(any()))
                .willReturn(new FallAssessmentClient.Result("ALERT", "widyu-ai-fall", "emerg-v2", "band60", "emerg_layer"));

        // when
        service(true, nowMs).pollDue();

        // then
        DecisionRecord saved = savedRecord();
        assertThat(saved.getDecisionOutput()).isEqualTo("ALERT");
        assertThat(saved.getSeverity()).isEqualTo("band60");
        then(incidentService).should().openForAlert(saved, IncidentKind.FALL_SUSPECTED);
    }

    // ---------------- 고정값 ----------------

    private FallAssessmentService service(boolean enabled, long nowMs) {
        if (sensorRawReader == null) {
            sensorRawReader = new SensorRawReader(s3Service, mock(SensorRawRepository.class));
        }
        return new FallAssessmentService(
                properties(enabled), sensorBatchRepository, heartRateEventRepository, deviceEventRepository,
                fallImpactRepository, memberRepository, fallAssessmentClient, decisionRecordPersistenceService,
                incidentService, sensorRawReader, new ObjectMapper(), transactionManager, meterRegistry,
                Clock.fixed(Instant.ofEpochMilli(nowMs), ZoneOffset.UTC));
    }

    private SensorProperties properties(boolean enabled) {
        SensorProperties.Export export = new SensorProperties.Export(
                5000L, 900_000L, 15, "test-build", java.util.Map.of(), java.util.Map.of(),
                new SensorProperties.Export.Clock("DEVICE_MONOTONIC", "UTC_EPOCH_MS", "ANCHOR_PAIR", "TEST"),
                "NO_DEVICE", "NO_DATA");
        SensorProperties.Config config = new SensorProperties.Config(
                "continuous", 50, 1, 1.8, 2, 10, 1, 5, 60, 60, 60, "product", true, 10);
        return new SensorProperties(
                32768, config, export, new SensorProperties.FallAi(enabled, "", "/api/fall", 300, 15, 60, 300, "server", "v1"),
                new SensorProperties.HeartAi("widyu-ai-hr", "ver7", false, false),
                new SensorProperties.Incident(60, 5000L, false, 5, 90),
                new SensorProperties.Followup(false, false, false),
                null);
    }

    private void givenMemberLocked() {
        given(memberRepository.findByIdForUpdate(MEMBER_ID)).willReturn(Optional.of(member()));
    }

    private void givenPostReady(boolean ready) {
        given(sensorBatchRepository
                .existsFallPostAcc(MEMBER_ID, "imu_watch", PEAK - 20_000L, PEAK + 11_000L)).willReturn(ready);
    }

    /** 폴링이 고르는 대기 사건 하나와 부르기로 잡기까지. */
    private void givenDue(long nowMs, boolean ready, SensorBatch trigger) {
        given(fallImpactRepository.findByStatusAndPeakMsLessThanEqualOrderByPeakMsAsc(
                FallImpact.Status.PENDING, nowMs - 15_000L)).willReturn(List.of(pendingImpact()));
        givenPostReady(ready);
        given(fallImpactRepository.markCalled(eq(IMPACT_ID), any(FallImpact.class), eq(nowMs), eq(ready), any(LocalDateTime.class)))
                .willReturn(1);
        given(sensorBatchRepository.findByBatchId(TRIGGER_ID)).willReturn(Optional.of(trigger));
    }

    /** 충격 묶음 하나가 창의 유일한 입력이고 심박, 화면 기록은 없다. */
    private SensorBatch givenDueWithInput(long nowMs, boolean ready, long modelAvailableMs) {
        SensorBatch input = watchBatch(TRIGGER_ID, "sensor/impact.json", modelAvailableMs);
        givenDue(nowMs, ready, input);
        given(sensorBatchRepository.findFallInputBatches(MEMBER_ID, List.of("imu_watch"),
                WINDOW_START - 20_000L, WINDOW_START, WINDOW_END, nowMs)).willReturn(List.of(input));
        given(s3Service.downloadBytes("sensor/impact.json")).willReturn(payload(PEAK - SAMPLE_MS, rows(10, 3), null));
        given(heartRateEventRepository.findByMemberIdAndMeasuredAtBetweenOrderByMeasuredAtAsc(anyLong(), any(), any()))
                .willReturn(List.of());
        given(deviceEventRepository.findByMemberIdAndOccurredAtMsBetweenOrderByOccurredAtMsAsc(
                anyLong(), anyLong(), anyLong())).willReturn(List.of());
        return input;
    }

    private SensorBatch givenDueWithInputPayload(long nowMs, byte[] payload) {
        SensorBatch input = watchBatch(TRIGGER_ID, "sensor/impact.json", PEAK + 12_000L);
        givenDue(nowMs, true, input);
        given(sensorBatchRepository.findFallInputBatches(MEMBER_ID, List.of("imu_watch"),
                WINDOW_START - 20_000L, WINDOW_START, WINDOW_END, nowMs)).willReturn(List.of(input));
        given(s3Service.downloadBytes("sensor/impact.json")).willReturn(payload);
        given(heartRateEventRepository.findByMemberIdAndMeasuredAtBetweenOrderByMeasuredAtAsc(anyLong(), any(), any()))
                .willReturn(List.of());
        return input;
    }

    private FallImpact pendingImpact() {
        return impact(PEAK, PEAK, 2770, FallImpact.Status.PENDING);
    }

    private FallImpact impact(long firstMs, long peakMs, int peakMg, FallImpact.Status status) {
        FallImpact impact = FallImpact.open(MEMBER_ID, TRIGGER_ID, firstMs, peakMs, peakMs, peakMg, status);
        ReflectionTestUtils.setField(impact, "id", IMPACT_ID);
        return impact;
    }

    private Member member() {
        Member member = Member.createMember(MemberType.SENIOR, "시니어", "01012345678");
        ReflectionTestUtils.setField(member, "id", MEMBER_ID);
        return member;
    }

    private SensorBatch impactBatch() {
        return watchBatch(TRIGGER_ID, "sensor/impact.json", PEAK + 12_000L);
    }

    private SensorBatch batch(String stream, String triggerKind) {
        SensorBatch batch = watchBatch(TRIGGER_ID, "sensor/impact.json", PEAK + 1_000L);
        ReflectionTestUtils.setField(batch, "stream", stream);
        ReflectionTestUtils.setField(batch, "triggerKind", triggerKind);
        return batch;
    }

    private SensorBatch watchBatch(String batchId, String s3Key, long modelAvailableMs) {
        return SensorBatch.builder()
                .batchId(batchId)
                .member(member())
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
                .measuredAtStartMs(PEAK - 1_000L)
                .measuredAtEndMs(PEAK)
                .serverReceivedAtMs(modelAvailableMs)
                .acceptedAtMs(modelAvailableMs)
                .persistedAtMs(modelAvailableMs)
                .modelAvailableAtServerMs(modelAvailableMs)
                .onBody(true)
                .qualityStatus("OK")
                .accN(3)
                .gyroBackfill(false)
                .isResend(false)
                .s3Key(s3Key)
                .byteSize(10)
                .payloadSha256("a".repeat(64))
                .configMismatch(false)
                .build();
    }

    private SensorBatchRequest.Clock deviceClock() {
        return new SensorBatchRequest.Clock("b1", "cm-1", "0", T0, 1.0);
    }

    private SensorBatchRequest.Axis acc(long firstOffsetMs, List<List<Integer>> rows) {
        List<Long> dtNs = new ArrayList<>();
        for (int i = 1; i < rows.size(); i++) {
            dtNs.add(SAMPLE_MS * 1_000_000L);
        }
        return new SensorBatchRequest.Axis(50.0, rows.size(), String.valueOf(firstOffsetMs * 1_000_000L), dtNs,
                rows, null, null, null, null);
    }

    /** 값 [first, 0, 1000]부터 하나씩 늘린 행 n개. */
    private List<List<Integer>> rows(int first, int n) {
        List<List<Integer>> rows = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            rows.add(List.of(first + i, 0, 1000));
        }
        return rows;
    }

    /** 20ms 간격 가속 원문. {@code extra}가 있으면 같은 본문에 덧붙인다(기압 축). */
    private byte[] payload(long firstMs, List<List<Integer>> rows, String extra) {
        StringBuilder dt = new StringBuilder();
        StringBuilder mg = new StringBuilder();
        for (int i = 0; i < rows.size(); i++) {
            if (i > 1) {
                dt.append(',');
            }
            if (i > 0) {
                dt.append(SAMPLE_MS * 1_000_000L);
                mg.append(',');
            }
            mg.append(rows.get(i));
        }
        String body = "{\"acc\":{\"fs_hz_requested\":50,\"n\":" + rows.size() + ",\"t0_elapsed_ns\":\""
                + (firstMs - T0) * 1_000_000L + "\",\"dt_ns\":[" + dt + "],\"mg\":[" + mg.toString().replace(" ", "")
                + "]},\"gyro\":null";
        if (extra != null) {
            body = body + "," + extra;
        }
        return (body + "}").getBytes(StandardCharsets.UTF_8);
    }

    private DeviceEvent deviceEvent(String source, String kind, long occurredAtMs) {
        return DeviceEvent.builder()
                .memberId(MEMBER_ID).eventId("evt-" + occurredAtMs).deviceId("gw-3f2a").source(source).kind(kind)
                .occurredAtMs(occurredAtMs).serverReceivedAtMs(occurredAtMs).payload("{}").payloadSha256("a".repeat(64))
                .build();
    }

    private LocalDateTime seoul(long epochMs) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), SEOUL);
    }

    private FallImpact savedImpact() {
        ArgumentCaptor<FallImpact> captor = ArgumentCaptor.forClass(FallImpact.class);
        then(fallImpactRepository).should().save(captor.capture());
        return captor.getValue();
    }

    private DecisionRecord savedRecord() {
        ArgumentCaptor<DecisionRecord> captor = ArgumentCaptor.forClass(DecisionRecord.class);
        then(decisionRecordPersistenceService).should().save(captor.capture());
        return captor.getValue();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> sentBody() {
        ArgumentCaptor<Map<String, Object>> captor =
                (ArgumentCaptor<Map<String, Object>>) (ArgumentCaptor<?>) ArgumentCaptor.forClass(Map.class);
        then(fallAssessmentClient).should().assess(captor.capture());
        return captor.getValue();
    }

    private double counted(String result) {
        return meterRegistry.counter(FallAssessmentService.ASSESS_METRIC, "result", result).count();
    }
}

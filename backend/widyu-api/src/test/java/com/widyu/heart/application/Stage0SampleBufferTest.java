package com.widyu.heart.application;

import static com.widyu.heart.application.Stage0Fixture.MEMBER_ID;
import static com.widyu.heart.application.Stage0Fixture.NOW_MS;
import static com.widyu.heart.application.Stage0Fixture.URL;
import static com.widyu.heart.application.Stage0Fixture.acc;
import static com.widyu.heart.application.Stage0Fixture.deviceClock;
import static com.widyu.heart.application.Stage0Fixture.hr;
import static com.widyu.heart.application.Stage0Fixture.micros;
import static com.widyu.heart.application.Stage0Fixture.properties;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.widyu.heart.application.Stage0Fixture.MutableClock;
import com.widyu.heart.application.Stage0SampleBuffer.Snapshot;
import com.widyu.heart.application.Stage0SampleBuffer.Stream;
import com.widyu.sensor.dto.request.HeartRateBatchRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Stage0SampleBuffer 단위 테스트(LLD-0220)")
class Stage0SampleBufferTest {

    /** 기준 시각보다 충분히 늦은 cutoff. 넣은 표본을 모두 스냅숏에 담는다. */
    private static final long CUTOFF_ALL = micros(NOW_MS + 300_000L);

    @Test
    @DisplayName("ver3 주소가 비어 있으면 세 자리 모두 회원 항목을 만들지 않는다")
    void ver3_주소가_비어_있으면_회원_항목을_만들지_않는다() {
        // given
        Stage0SampleBuffer buffer = new Stage0SampleBuffer(properties(""), new SimpleMeterRegistry(),
                new MutableClock(NOW_MS));

        // when
        buffer.addWatchImu(MEMBER_ID, deviceClock(NOW_MS), acc("1000000000", List.of(), List.of(List.of(0, 0, 1000))),
                NOW_MS, true);
        buffer.addHeartRate(MEMBER_ID, List.of(hr(72, NOW_MS, "HIGH")), true);
        buffer.addLocation(MEMBER_ID, NOW_MS, 1.0, 5.0);

        // then
        assertThat(buffer.memberIds()).isEmpty();
    }

    @Test
    @DisplayName("워치 가속을 넣으면 mg를 g로, 경과 나노초를 UTC 초로 바꾸고 착용 한 행을 더한다")
    void 워치_가속을_넣으면_g와_UTC_초로_바꾸고_착용_한_행을_더한다() {
        // given
        Stage0SampleBuffer buffer = buffer(new MutableClock(NOW_MS));
        long anchorEpochMs = NOW_MS - 20_000L;
        // 기준점(경과 1,000,000,000ns)에서 1.5ms 뒤가 첫 표본, 20ms 간격
        long batchStartMs = anchorEpochMs + 1L;

        // when
        buffer.addWatchImu(MEMBER_ID, deviceClock(anchorEpochMs),
                acc("1001500000", List.of(20_000_000L), List.of(List.of(0, 0, 1000), List.of(12, -998, 31))),
                batchStartMs, true);

        // then
        Snapshot snapshot = buffer.snapshot(MEMBER_ID, CUTOFF_ALL);
        double firstT = (micros(anchorEpochMs) + 1_500L) / 1_000_000.0;
        double secondT = (micros(anchorEpochMs) + 21_500L) / 1_000_000.0;
        assertThat(snapshot.rows(Stream.ACC)).containsExactly(
                Arrays.asList(firstT, 0.0, 0.0, 1.0),
                Arrays.asList(secondT, 0.012, -0.998, 0.031));
        assertThat(snapshot.rows(Stream.WORN)).containsExactly(Arrays.asList(micros(batchStartMs) / 1_000_000.0, 1));
    }

    @Test
    @DisplayName("심박을 넣으면 NO_CONTACT만 contact 0이고 UNRELIABLE은 bpm을 비운다")
    void 심박을_넣으면_NO_CONTACT만_contact_0이고_UNRELIABLE은_bpm을_비운다() {
        // given
        Stage0SampleBuffer buffer = buffer(new MutableClock(NOW_MS));
        List<HeartRateBatchRequest.Sample> samples = List.of(
                hr(72, NOW_MS, "HIGH"),
                hr(0, NOW_MS + 1_000L, "NO_CONTACT"),
                hr(0, NOW_MS + 2_000L, "UNRELIABLE"),
                hr(65, NOW_MS + 3_000L, "UNKNOWN"));

        // when
        buffer.addHeartRate(MEMBER_ID, samples, false);

        // then
        Snapshot snapshot = buffer.snapshot(MEMBER_ID, CUTOFF_ALL);
        double t0 = NOW_MS / 1_000.0;
        assertThat(snapshot.rows(Stream.HR)).containsExactly(
                Arrays.asList(t0, 72, 1, "HIGH"),
                Arrays.asList(t0 + 1, 0, 0, "NO_CONTACT"),
                Arrays.asList(t0 + 2, null, 1, "UNRELIABLE"),
                Arrays.asList(t0 + 3, 65, 1, "UNKNOWN"));
        assertThat(snapshot.rows(Stream.WORN)).containsExactly(Arrays.asList(t0, 0));
    }

    @Test
    @DisplayName("위치 속도나 정확도가 무한대면 null로 넣고 시각이 없는 위치는 넣지 않는다")
    void 위치_속도나_정확도가_무한대면_null로_넣는다() {
        // given
        Stage0SampleBuffer buffer = buffer(new MutableClock(NOW_MS));

        // when
        buffer.addLocation(MEMBER_ID, NOW_MS, Double.POSITIVE_INFINITY, 8.0);
        buffer.addLocation(MEMBER_ID, NOW_MS + 1_000L, 1.2, null);
        buffer.addLocation(MEMBER_ID, null, 1.2, 8.0);

        // then
        double t0 = NOW_MS / 1_000.0;
        assertThat(buffer.snapshot(MEMBER_ID, CUTOFF_ALL).rows(Stream.GPS)).containsExactly(
                Arrays.asList(t0, null, 8.0),
                Arrays.asList(t0 + 1, 1.2, null));
    }

    @Test
    @DisplayName("형식이 어긋난 가속을 넣어도 예외가 나지 않는다")
    void 형식이_어긋난_가속을_넣어도_예외가_나지_않는다() {
        // given: dt_ns가 표본 수보다 짧다
        Stage0SampleBuffer buffer = buffer(new MutableClock(NOW_MS));

        // when & then
        assertThatCode(() -> buffer.addWatchImu(MEMBER_ID, deviceClock(NOW_MS),
                acc("1000000000", List.of(), List.of(List.of(0, 0, 1000), List.of(0, 0, 1000))), NOW_MS, true))
                .doesNotThrowAnyException();
        assertThatCode(() -> buffer.addHeartRate(MEMBER_ID, null, true)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("2020년 이전이거나 지금 + 600초 뒤인 표본은 out_of_range로 버린다")
    void 범위_밖_시각의_표본은_out_of_range로_버린다() {
        // given
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Stage0SampleBuffer buffer = new Stage0SampleBuffer(properties(URL), registry, new MutableClock(NOW_MS));

        // when
        buffer.addHeartRate(MEMBER_ID, List.of(
                hr(70, 1_500_000_000_000L, "HIGH"),
                hr(71, NOW_MS, "HIGH"),
                hr(72, NOW_MS + 601_000L, "HIGH")), true);

        // then
        assertThat(buffer.snapshot(MEMBER_ID, micros(NOW_MS + 700_000L)).rows(Stream.HR))
                .containsExactly(Arrays.asList(NOW_MS / 1_000.0, 71, 1, "HIGH"));
        assertThat(count(registry, "hr", "out_of_range")).isEqualTo(2.0);
    }

    @Test
    @DisplayName("cutoff보다 이른 표본만 스냅숏에 담고 나머지는 버퍼에 남긴다")
    void cutoff보다_이른_표본만_스냅숏에_담고_나머지는_남긴다() {
        // given
        Stage0SampleBuffer buffer = buffer(new MutableClock(NOW_MS));
        buffer.addLocation(MEMBER_ID, NOW_MS - 20_000L, 1.0, 5.0);
        buffer.addLocation(MEMBER_ID, NOW_MS - 5_000L, 2.0, 5.0);

        // when
        Snapshot first = buffer.snapshot(MEMBER_ID, micros(NOW_MS - 15_000L));
        buffer.acknowledge(MEMBER_ID, first);
        Snapshot second = buffer.snapshot(MEMBER_ID, CUTOFF_ALL);

        // then
        assertThat(first.until()).isEqualTo((NOW_MS - 15_000L) / 1_000.0);
        assertThat(first.rows(Stream.GPS)).containsExactly(Arrays.asList((NOW_MS - 20_000L) / 1_000.0, 1.0, 5.0));
        assertThat(second.rows(Stream.GPS)).containsExactly(Arrays.asList((NOW_MS - 5_000L) / 1_000.0, 2.0, 5.0));
    }

    @Test
    @DisplayName("보낸 until보다 이른 표본은 넣을 때 late로 버린다")
    void 보낸_until보다_이른_표본은_넣을_때_late로_버린다() {
        // given
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Stage0SampleBuffer buffer = new Stage0SampleBuffer(properties(URL), registry, new MutableClock(NOW_MS));
        buffer.addLocation(MEMBER_ID, NOW_MS - 20_000L, 1.0, 5.0);
        buffer.acknowledge(MEMBER_ID, buffer.snapshot(MEMBER_ID, micros(NOW_MS - 15_000L)));

        // when
        buffer.addHeartRate(MEMBER_ID, List.of(hr(70, NOW_MS - 16_000L, "HIGH")), true);

        // then
        assertThat(buffer.snapshot(MEMBER_ID, CUTOFF_ALL).rows(Stream.HR)).isEmpty();
        assertThat(count(registry, "hr", "late")).isEqualTo(1.0);
        assertThat(count(registry, "gps", "sent")).isEqualTo(1.0);
    }

    @Test
    @DisplayName("보내는 동안 들어온 cutoff 앞 표본은 성공 뒤 late로 세고 지운다")
    void 보내는_동안_들어온_cutoff_앞_표본은_late로_세고_지운다() {
        // given
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Stage0SampleBuffer buffer = new Stage0SampleBuffer(properties(URL), registry, new MutableClock(NOW_MS));
        buffer.addLocation(MEMBER_ID, NOW_MS - 20_000L, 1.0, 5.0);
        Snapshot inFlight = buffer.snapshot(MEMBER_ID, micros(NOW_MS - 15_000L));
        buffer.addLocation(MEMBER_ID, NOW_MS - 18_000L, 1.5, 5.0);

        // when
        buffer.acknowledge(MEMBER_ID, inFlight);

        // then
        assertThat(buffer.snapshot(MEMBER_ID, CUTOFF_ALL).rows(Stream.GPS)).isEmpty();
        assertThat(count(registry, "gps", "sent")).isEqualTo(1.0);
        assertThat(count(registry, "gps", "late")).isEqualTo(1.0);
    }

    @Test
    @DisplayName("보낸 뒤 더 이른 cutoff로 스냅숏을 떠도 until은 내려가지 않는다")
    void 보낸_뒤_더_이른_cutoff로_스냅숏을_떠도_until은_내려가지_않는다() {
        // given: 서버 시계가 뒤로 간 경우
        Stage0SampleBuffer buffer = buffer(new MutableClock(NOW_MS));
        buffer.addLocation(MEMBER_ID, NOW_MS - 20_000L, 1.0, 5.0);
        buffer.acknowledge(MEMBER_ID, buffer.snapshot(MEMBER_ID, micros(NOW_MS - 15_000L)));

        // when
        Snapshot next = buffer.snapshot(MEMBER_ID, micros(NOW_MS - 60_000L));

        // then
        assertThat(next.cutoffMicros()).isEqualTo(micros(NOW_MS - 15_000L));
    }

    @Test
    @DisplayName("거절되면 보낸 표본을 지우고 rejected로 센다")
    void 거절되면_보낸_표본을_지우고_rejected로_센다() {
        // given
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Stage0SampleBuffer buffer = new Stage0SampleBuffer(properties(URL), registry, new MutableClock(NOW_MS));
        buffer.addHeartRate(MEMBER_ID, List.of(hr(70, NOW_MS - 20_000L, "HIGH")), true);

        // when
        buffer.reject(MEMBER_ID, buffer.snapshot(MEMBER_ID, micros(NOW_MS - 15_000L)));

        // then
        assertThat(buffer.snapshot(MEMBER_ID, CUTOFF_ALL).rows(Stream.HR)).isEmpty();
        assertThat(count(registry, "hr", "rejected")).isEqualTo(1.0);
        assertThat(count(registry, "worn", "rejected")).isEqualTo(1.0);
    }

    @Test
    @DisplayName("스트림 표본이 상한을 넘으면 가장 오래된 표본부터 overflow로 지운다")
    void 스트림_표본이_상한을_넘으면_오래된_표본부터_overflow로_지운다() {
        // given
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Stage0SampleBuffer buffer = new Stage0SampleBuffer(properties(URL), registry, new MutableClock(NOW_MS));
        List<HeartRateBatchRequest.Sample> samples = new ArrayList<>();
        long start = NOW_MS - 200_000L;
        for (int i = 0; i <= Stage0SampleBuffer.MAX_PER_STREAM; i++) {
            samples.add(hr(70, start + i, "HIGH"));
        }

        // when
        buffer.addHeartRate(MEMBER_ID, samples, true);

        // then
        List<List<Object>> rows = buffer.snapshot(MEMBER_ID, CUTOFF_ALL).rows(Stream.HR);
        assertThat(rows).hasSize(Stage0SampleBuffer.MAX_PER_STREAM);
        assertThat(rows.get(0).get(0)).isEqualTo((start + 1) / 1_000.0);
        assertThat(count(registry, "hr", "overflow")).isEqualTo(1.0);
    }

    @Test
    @DisplayName("같은 시각 표본을 다시 넣으면 하나만 남는다")
    void 같은_시각_표본을_다시_넣으면_하나만_남는다() {
        // given
        Stage0SampleBuffer buffer = buffer(new MutableClock(NOW_MS));

        // when
        buffer.addHeartRate(MEMBER_ID, List.of(hr(70, NOW_MS, "HIGH")), true);
        buffer.addHeartRate(MEMBER_ID, List.of(hr(70, NOW_MS, "HIGH")), true);

        // then
        assertThat(buffer.snapshot(MEMBER_ID, CUTOFF_ALL).rows(Stream.HR)).hasSize(1);
    }

    @Test
    @DisplayName("버퍼가 비고 10분 동안 표본이 없는 회원 항목만 지운다")
    void 버퍼가_비고_10분_동안_표본이_없는_회원_항목만_지운다() {
        // given
        MutableClock clock = new MutableClock(NOW_MS);
        Stage0SampleBuffer buffer = buffer(clock);
        buffer.addLocation(MEMBER_ID, NOW_MS - 20_000L, 1.0, 5.0);
        buffer.addLocation(8L, NOW_MS - 20_000L, 1.0, 5.0);
        buffer.acknowledge(MEMBER_ID, buffer.snapshot(MEMBER_ID, micros(NOW_MS - 15_000L)));

        // when
        clock.set(NOW_MS + Stage0SampleBuffer.IDLE_MS - 1L);
        buffer.evictIfIdle(MEMBER_ID);
        List<Long> beforeIdle = buffer.memberIds();
        clock.set(NOW_MS + Stage0SampleBuffer.IDLE_MS);
        buffer.evictIfIdle(MEMBER_ID);
        buffer.evictIfIdle(8L);

        // then
        assertThat(beforeIdle).contains(MEMBER_ID);
        // 회원 8은 아직 보내지 않은 표본이 있어 남는다.
        assertThat(buffer.memberIds()).containsExactly(8L);
    }

    private static Stage0SampleBuffer buffer(MutableClock clock) {
        return new Stage0SampleBuffer(properties(URL), new SimpleMeterRegistry(), clock);
    }

    private static double count(SimpleMeterRegistry registry, String stream, String result) {
        return registry.counter(Stage0SampleBuffer.SAMPLES_METRIC, "stream", stream, "result", result).count();
    }
}

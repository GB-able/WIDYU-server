package com.widyu.heart.application;

import com.widyu.global.properties.Stage0Properties;
import com.widyu.sensor.dto.request.HeartRateBatchRequest;
import com.widyu.sensor.dto.request.SensorBatchRequest;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * ver3(0단계)로 보낼 워치와 폰 원값을 회원별로 모은다(LLD-0220 4.1, 5.1).
 *
 * <p>저장 경로의 스레드(WS 센서 실행기, REST 요청 스레드, STOMP 수신 스레드)가 부른다. 넣는 메서드는 DB, Redis, HTTP를
 * 부르지 않고 <b>예외를 던지지 않는다</b>. 묶음 저장과 ACK, ver2 판정, 위치 처리를 막지 않기 위해서다.
 * ver3 주소가 비어 있으면 아무것도 넣지 않는다.
 *
 * <p>스트림마다 시각(UTC 마이크로초) 키의 {@link TreeMap}이라 정렬, 같은 시각 중복 제거, 기준 시각 앞자르기를 자료형이 한다.
 * 회원 한 명의 변경은 모두 {@link ConcurrentHashMap#compute} 안에서 해 송신 스레드와 겹치지 않는다.
 * 심박, 가속, 속도 값은 어떤 로그에도 남기지 않는다(정책 1.6.7).
 *
 * <p>ponytail: 버퍼와 {@code sentUntil}이 프로세스 메모리에 있다. 인스턴스가 둘이 되면 회원별 송신 담당을 한 곳으로 모으거나
 * Redis로 옮긴다. 회원 수 상한이 없다(회원당 최대 약 1MB 추정). 전송 대상 회원이 수백을 넘으면 전체 상한을 둔다.
 */
@Slf4j
@Component
public class Stage0SampleBuffer {

    public static final String SAMPLES_METRIC = "heart.stage0.samples";
    /** 스트림당 표본 상한. 50Hz 가속 3분이다. 정상이면 wait + interval(약 20초) 치만 쌓인다. */
    static final int MAX_PER_STREAM = 9_000;
    /** 버퍼가 비고 이만큼 표본이 없으면 회원 항목을 지운다. */
    static final long IDLE_MS = Duration.ofMinutes(10).toMillis();
    /** ver3 STAGE0_MIN_T 기본값(2020-01-01 UTC). */
    static final long MIN_MICROS = 1_577_836_800_000_000L;
    /** ver3 STAGE0_MAX_FUTURE_S 기본값. */
    static final long MAX_FUTURE_MS = 600_000L;
    private static final String NO_CONTACT = "NO_CONTACT";
    private static final String UNRELIABLE = "UNRELIABLE";
    private static final double MG_PER_G = 1000.0;
    private static final double MICROS_PER_SECOND = 1_000_000.0;
    private static final long NANOS_PER_MICRO = 1_000L;
    private static final long MICROS_PER_MILLI = 1_000L;

    /** 요청 JSON의 스트림 이름이자 지표 태그 값. */
    public enum Stream {
        ACC("acc"), HR("hr"), WORN("worn"), GPS("gps");

        private final String key;

        Stream(String key) {
            this.key = key;
        }

        public String key() {
            return key;
        }
    }

    private final boolean configured;
    private final MeterRegistry meterRegistry;
    private final Clock clock;
    private final ConcurrentHashMap<Long, MemberBuffer> members = new ConcurrentHashMap<>();

    @Autowired
    public Stage0SampleBuffer(Stage0Properties properties, MeterRegistry meterRegistry) {
        this(properties, meterRegistry, Clock.systemUTC());
    }

    Stage0SampleBuffer(Stage0Properties properties, MeterRegistry meterRegistry, Clock clock) {
        this.configured = properties.configured();
        this.meterRegistry = meterRegistry;
        this.clock = clock;
    }

    /**
     * 저장된 {@code imu_watch} 묶음의 가속과 착용 한 행. 가속은 mg를 g로, 경과 나노초를 LLD-0041 4.3 식의 UTC로 바꾼다.
     *
     * @param batchStartMs 저장에 쓴 묶음 측정 시작 시각. 착용 행의 시각이다
     */
    public void addWatchImu(Long memberId, SensorBatchRequest.Clock deviceClock, SensorBatchRequest.Axis acc,
                            long batchStartMs, Boolean onBody) {
        if (!configured) {
            return;
        }
        try {
            if (acc != null) {
                add(memberId, Stream.ACC, accSamples(deviceClock, acc));
            }
            add(memberId, Stream.WORN, wornSamples(batchStartMs, onBody));
        } catch (Exception e) {
            warn(memberId, e);
        }
    }

    /** 저장된 심박 묶음의 모든 표본({@code NO_CONTACT} 포함)과 착용 한 행(LLD-0220 4.3, 4.4). */
    public void addHeartRate(Long memberId, List<HeartRateBatchRequest.Sample> samples, Boolean onBody) {
        if (!configured) {
            return;
        }
        try {
            List<Sample> rows = new ArrayList<>(samples.size());
            for (HeartRateBatchRequest.Sample sample : samples) {
                long micros = sample.tsMs() * MICROS_PER_MILLI;
                rows.add(new Sample(micros, Arrays.asList(seconds(micros), bpmOf(sample), contactOf(sample),
                        sample.accuracy())));
            }
            add(memberId, Stream.HR, rows);
            if (!samples.isEmpty()) {
                add(memberId, Stream.WORN, wornSamples(samples.get(0).tsMs(), onBody));
            }
        } catch (Exception e) {
            warn(memberId, e);
        }
    }

    /** v2 위치의 시각, 속도, 정확도. 좌표는 받지 않는다(ADR-0045). 무한대는 null로 바꾼다(LLD-0220 4.5). */
    public void addLocation(Long memberId, Long tsMs, Double speedMps, Double accuracyM) {
        if (!configured || tsMs == null) {
            return;
        }
        try {
            long micros = tsMs * MICROS_PER_MILLI;
            add(memberId, Stream.GPS, List.of(new Sample(micros,
                    Arrays.asList(seconds(micros), finiteOrNull(speedMps), finiteOrNull(accuracyM)))));
        } catch (Exception e) {
            warn(memberId, e);
        }
    }

    /** 송신 스레드가 돌 회원 목록. */
    List<Long> memberIds() {
        return List.copyOf(members.keySet());
    }

    /**
     * {@code max(보낸 until, cutoffCandidateMicros)}보다 이른 표본을 복사한다. 표본은 버퍼에 남는다.
     * 회원 항목이 없으면 null이다.
     */
    Snapshot snapshot(Long memberId, long cutoffCandidateMicros) {
        Snapshot[] taken = new Snapshot[1];
        members.computeIfPresent(memberId, (id, buffer) -> {
            long cutoff = cutoffCandidateMicros;
            if (buffer.sentUntilMicros != null && buffer.sentUntilMicros > cutoff) {
                cutoff = buffer.sentUntilMicros;
            }
            Map<Stream, List<List<Object>>> rows = new EnumMap<>(Stream.class);
            for (Stream stream : Stream.values()) {
                rows.put(stream, new ArrayList<>(buffer.rows.get(stream).headMap(cutoff).values()));
            }
            taken[0] = new Snapshot(cutoff, rows);
            return buffer;
        });
        return taken[0];
    }

    /** ver3가 200으로 받았다. 보낸 표본을 지우고 until을 올린다. */
    void acknowledge(Long memberId, Snapshot snapshot) {
        settle(memberId, snapshot, "sent");
    }

    /** ver3가 400으로 거절했다. 다시 보내도 같으므로 보낸 표본을 버리고 until을 올린다. */
    void reject(Long memberId, Snapshot snapshot) {
        settle(memberId, snapshot, "rejected");
    }

    /** 버퍼가 비었고 오래 조용한 회원 항목을 지운다. 그 사이 표본이 들어왔으면 남긴다. */
    void evictIfIdle(Long memberId) {
        long now = clock.millis();
        members.computeIfPresent(memberId, (id, buffer) -> {
            if (buffer.isEmpty() && now - buffer.lastAddedAtMs >= IDLE_MS) {
                return null;
            }
            return buffer;
        });
    }

    /**
     * 보낸 구간(cutoff 앞)을 지운다. 보낸 수보다 많이 지워진 표본은 보내는 동안 들어온 cutoff 앞 표본이라 늦은 표본으로 센다.
     */
    private void settle(Long memberId, Snapshot snapshot, String result) {
        Map<Stream, int[]> counts = new EnumMap<>(Stream.class);
        members.computeIfPresent(memberId, (id, buffer) -> {
            for (Stream stream : Stream.values()) {
                Map<Long, List<Object>> head = buffer.rows.get(stream).headMap(snapshot.cutoffMicros());
                int removed = head.size();
                head.clear();
                int sent = snapshot.rows(stream).size();
                counts.put(stream, new int[]{sent, Math.max(0, removed - sent)});
            }
            if (buffer.sentUntilMicros == null || buffer.sentUntilMicros < snapshot.cutoffMicros()) {
                buffer.sentUntilMicros = snapshot.cutoffMicros();
            }
            return buffer;
        });
        counts.forEach((stream, count) -> {
            count(stream, result, count[0]);
            count(stream, "late", count[1]);
        });
    }

    /** 범위 밖 표본은 넣기 전에 거르고, 늦은 표본과 상한 초과는 회원 잠금 안에서 거른다(LLD-0220 5.1). */
    private void add(Long memberId, Stream stream, List<Sample> samples) {
        long now = clock.millis();
        long maxMicros = (now + MAX_FUTURE_MS) * MICROS_PER_MILLI;
        List<Sample> inRange = new ArrayList<>(samples.size());
        for (Sample sample : samples) {
            if (sample.micros() >= MIN_MICROS && sample.micros() <= maxMicros) {
                inRange.add(sample);
            }
        }
        count(stream, "out_of_range", samples.size() - inRange.size());
        if (inRange.isEmpty()) {
            return;
        }
        int[] dropped = new int[2];
        members.compute(memberId, (id, buffer) -> {
            MemberBuffer target = buffer;
            if (target == null) {
                target = new MemberBuffer();
            }
            TreeMap<Long, List<Object>> rows = target.rows.get(stream);
            for (Sample sample : inRange) {
                if (target.sentUntilMicros != null && sample.micros() < target.sentUntilMicros) {
                    dropped[0]++;
                    continue;
                }
                rows.put(sample.micros(), sample.row());
            }
            while (rows.size() > MAX_PER_STREAM) {
                rows.pollFirstEntry();
                dropped[1]++;
            }
            target.lastAddedAtMs = now;
            return target;
        });
        count(stream, "late", dropped[0]);
        count(stream, "overflow", dropped[1]);
    }

    private List<Sample> accSamples(SensorBatchRequest.Clock deviceClock, SensorBatchRequest.Axis acc) {
        long anchorElapsedNs = Long.parseLong(deviceClock.anchorElapsedNs());
        long anchorMicros = deviceClock.anchorEpochMs() * MICROS_PER_MILLI;
        long elapsedNs = Long.parseLong(acc.t0ElapsedNs());
        List<Sample> rows = new ArrayList<>(acc.n());
        for (int i = 0; i < acc.n(); i++) {
            if (i > 0) {
                elapsedNs += acc.dtNs().get(i - 1);
            }
            long micros = anchorMicros + Math.floorDiv(elapsedNs - anchorElapsedNs, NANOS_PER_MICRO);
            List<Integer> mg = acc.mg().get(i);
            rows.add(new Sample(micros, Arrays.asList(seconds(micros),
                    mg.get(0) / MG_PER_G, mg.get(1) / MG_PER_G, mg.get(2) / MG_PER_G)));
        }
        return rows;
    }

    /** 제안: 착용은 묶음의 {@code on_body}만 본다. {@code wear_state}는 AI 담당 답이 오면 반영한다(LLD-0220 9절 1번). */
    private static List<Sample> wornSamples(long batchStartMs, Boolean onBody) {
        if (onBody == null) {
            return List.of();
        }
        long micros = batchStartMs * MICROS_PER_MILLI;
        int worn = 0;
        if (onBody) {
            worn = 1;
        }
        return List.of(new Sample(micros, Arrays.asList(seconds(micros), worn)));
    }

    /** 제안: {@code UNRELIABLE}은 ver2처럼 유효 심박으로 보지 않게 bpm을 비운다(LLD-0220 9절 3번). */
    private static Integer bpmOf(HeartRateBatchRequest.Sample sample) {
        if (UNRELIABLE.equals(sample.accuracy())) {
            return null;
        }
        return sample.bpm();
    }

    private static int contactOf(HeartRateBatchRequest.Sample sample) {
        if (NO_CONTACT.equals(sample.accuracy())) {
            return 0;
        }
        return 1;
    }

    private static Double finiteOrNull(Double value) {
        if (value == null || !Double.isFinite(value)) {
            return null;
        }
        return value;
    }

    private static double seconds(long micros) {
        return micros / MICROS_PER_SECOND;
    }

    private void count(Stream stream, String result, int amount) {
        if (amount <= 0) {
            return;
        }
        meterRegistry.counter(SAMPLES_METRIC, "stream", stream.key(), "result", result).increment(amount);
    }

    private static void warn(Long memberId, Exception e) {
        log.warn("ver3 표본 넣기 실패: memberId={}, errorType={}", memberId, e.getClass().getSimpleName());
    }

    /** 표본 하나. {@code row}는 요청 JSON 행 그대로다(첫 칸이 UTC 초). */
    private record Sample(long micros, List<Object> row) {
    }

    /** 한 번 보낼 구간. {@code cutoffMicros}가 요청의 until이다. */
    record Snapshot(long cutoffMicros, Map<Stream, List<List<Object>>> rowsByStream) {

        List<List<Object>> rows(Stream stream) {
            return rowsByStream.get(stream);
        }

        double until() {
            return seconds(cutoffMicros);
        }
    }

    private static final class MemberBuffer {

        private final Map<Stream, TreeMap<Long, List<Object>>> rows = new EnumMap<>(Stream.class);
        private Long sentUntilMicros;
        private long lastAddedAtMs;

        private MemberBuffer() {
            for (Stream stream : Stream.values()) {
                rows.put(stream, new TreeMap<>());
            }
        }

        private boolean isEmpty() {
            for (TreeMap<Long, List<Object>> streamRows : rows.values()) {
                if (!streamRows.isEmpty()) {
                    return false;
                }
            }
            return true;
        }
    }
}

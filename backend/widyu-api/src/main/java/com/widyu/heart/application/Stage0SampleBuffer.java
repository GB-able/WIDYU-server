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
 * <p>저장 경로의 스레드(WS 센서 실행기, REST 요청 스레드, 위치 실행기)가 부른다. 넣는 메서드는 DB, Redis, HTTP를
 * 부르지 않고 <b>예외를 던지지 않는다</b>. 묶음 저장과 ACK, ver2 판정, 위치 처리를 막지 않기 위해서다.
 * ver3 주소가 비어 있으면 아무것도 넣지 않는다.
 *
 * <p>스트림마다 시각(UTC 마이크로초) 키의 {@link TreeMap}이라 정렬, 같은 시각 중복 제거, 기준 시각 앞자르기를 자료형이 한다.
 * 회원 한 명의 변경은 모두 {@link ConcurrentHashMap#compute} 안에서 해 송신 스레드와 겹치지 않는다. 한 묶음의 측정 행과
 * 착용 행도 한 번의 {@code compute}로 넣어, 그 사이에 뜬 스냅숏이 묶음의 일부만 보내지 않게 한다.
 * 심박, 가속, 속도 값은 어떤 로그에도 남기지 않는다(정책 1.6.7).
 *
 * <p>ponytail: 버퍼와 {@code sentUntil}이 프로세스 메모리에 있다. 인스턴스가 둘이 되면 회원별 송신 담당을 한 곳으로 모으거나
 * Redis로 옮긴다. 회원 수 상한이 없다(회원당 최대 약 1MB 추정). 전송 대상 회원이 수백을 넘으면 전체 상한을 둔다.
 */
@Slf4j
@Component
public class Stage0SampleBuffer {

    public static final String SAMPLES_METRIC = "heart.stage0.samples";
    /** 스트림당 표본 상한. 50Hz 가속 3분이다. 정상이면 wait + interval(약 65초) 치만 쌓인다. */
    static final int MAX_PER_STREAM = 9_000;
    /** 버퍼가 비고 이만큼 표본이 없으면 회원 항목을 지운다. */
    static final long IDLE_MS = Duration.ofMinutes(10).toMillis();
    /** ver3 STAGE0_MIN_T 기본값(2020-01-01 UTC). */
    static final long MIN_MS = 1_577_836_800_000L;
    /** ver3 STAGE0_MAX_FUTURE_S 기본값. */
    static final long MAX_FUTURE_MS = 600_000L;
    /** 한 요청이 싣는 구간 상한(AI 담당 답: 요청당 60초 이하). ver3가 멈췄다 돌아오면 밀린 표본을 60초씩 따라잡는다. */
    static final long MAX_REQUEST_SPAN_MICROS = 60_000_000L;
    private static final String NO_CONTACT = "NO_CONTACT";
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
                            long batchStartMs, Boolean onBody, String wearState) {
        if (!configured) {
            return;
        }
        try {
            Pending pending = new Pending(clock.millis());
            if (acc != null) {
                addAcc(pending, deviceClock, acc);
            }
            addWorn(pending, batchStartMs, onBody, wearState);
            apply(memberId, pending);
        } catch (Exception e) {
            warn(memberId, e);
        }
    }

    /** 저장된 심박 묶음의 모든 표본({@code NO_CONTACT} 포함)과 착용 한 행(LLD-0220 4.3, 4.4). */
    public void addHeartRate(Long memberId, List<HeartRateBatchRequest.Sample> samples, Boolean onBody,
                             String wearState) {
        if (!configured) {
            return;
        }
        try {
            Pending pending = new Pending(clock.millis());
            for (HeartRateBatchRequest.Sample sample : samples) {
                pending.addMillis(Stream.HR, sample.tsMs(), sample.bpm(), contactOf(sample), sample.accuracy());
            }
            if (!samples.isEmpty()) {
                addWorn(pending, samples.get(0).tsMs(), onBody, wearState);
            }
            apply(memberId, pending);
        } catch (Exception e) {
            warn(memberId, e);
        }
    }

    /**
     * 시니어로 확인된 v2 위치의 시각, 속도, 정확도. 좌표는 받지 않는다(ADR-0045). 무한대는 null로 바꾼다(LLD-0220 4.5).
     */
    public void addLocation(Long memberId, Long tsMs, Double speedMps, Double accuracyM) {
        if (!configured || tsMs == null) {
            return;
        }
        try {
            Pending pending = new Pending(clock.millis());
            pending.addMillis(Stream.GPS, tsMs, finiteOrNull(speedMps), finiteOrNull(accuracyM));
            apply(memberId, pending);
        } catch (Exception e) {
            warn(memberId, e);
        }
    }

    /** 송신 스레드가 돌 회원 목록. */
    List<Long> memberIds() {
        return List.copyOf(members.keySet());
    }

    /**
     * cutoff보다 이른 표본을 복사한다. 표본은 버퍼에 남는다. 회원 항목이 없으면 null이다.
     * cutoff는 {@code cutoffCandidateMicros}(지금 − wait)이되, 한 요청이 60초를 넘지 않게 「버퍼에서 가장 이른 표본 + 60초」로
     * 줄이고, 보낸 until보다 내려가지 않게 한다.
     */
    Snapshot snapshot(Long memberId, long cutoffCandidateMicros) {
        Snapshot[] taken = new Snapshot[1];
        members.computeIfPresent(memberId, (id, buffer) -> {
            long cutoff = cutoffCandidateMicros;
            Long earliest = buffer.earliestMicros();
            if (earliest != null && earliest + MAX_REQUEST_SPAN_MICROS < cutoff) {
                cutoff = earliest + MAX_REQUEST_SPAN_MICROS;
            }
            if (buffer.sentUntilMicros != null && buffer.sentUntilMicros > cutoff) {
                cutoff = buffer.sentUntilMicros;
            }
            Map<Stream, TreeMap<Long, List<Object>>> rows = new EnumMap<>(Stream.class);
            for (Stream stream : Stream.values()) {
                rows.put(stream, new TreeMap<>(buffer.rows.get(stream).headMap(cutoff)));
            }
            taken[0] = new Snapshot(cutoff, rows);
            return buffer;
        });
        return taken[0];
    }

    /** ver3가 200으로 받았다. 보낸 표본을 지우고 until을 올린다. */
    void acknowledge(Long memberId, Snapshot snapshot) {
        settle(memberId, snapshot);
    }

    /**
     * ver3가 400으로 거절했다. 다시 보내도 같으므로 거절된 스냅숏의 행만 지운다. 응답을 기다리는 동안 들어온 cutoff 앞 표본은
     * 요청에 실린 적이 없어 남겨 다음 주기에 보낸다. ver3는 400이면 until도 스트림별 마지막 시각도 옮기지 않으므로 until을
     * 올리지 않는다. 올리면 남긴 표본이 늦은 표본이 되어 보낼 수 없다.
     */
    void reject(Long memberId, Snapshot snapshot) {
        members.computeIfPresent(memberId, (id, buffer) -> {
            for (Stream stream : Stream.values()) {
                TreeMap<Long, List<Object>> rows = buffer.rows.get(stream);
                // 같은 키에 그 사이 다른 값이 들어왔으면 새 값이라 남긴다.
                snapshot.sentKeys(stream).forEach(rows::remove);
            }
            return buffer;
        });
        for (Stream stream : Stream.values()) {
            count(stream, "rejected", snapshot.rows(stream).size());
        }
    }

    /** 탈퇴 30일 삭제 때 그 회원 항목을 표본째 지운다(LLD-0225). 보내지 못한 표본이 남아 ver3 삭제 뒤에 다시 가지 않게 한다. */
    void remove(Long memberId) {
        members.remove(memberId);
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
     * 보낸 구간(cutoff 앞)을 지운다. 스냅숏에 없던 키는 보내는 동안 들어온 cutoff 앞 표본이라 늦은 표본으로 센다.
     * 상한으로 밀려난 표본은 넣을 때 따로 셌으므로 여기 섞이지 않는다.
     */
    private void settle(Long memberId, Snapshot snapshot) {
        Map<Stream, Integer> late = new EnumMap<>(Stream.class);
        members.computeIfPresent(memberId, (id, buffer) -> {
            for (Stream stream : Stream.values()) {
                Map<Long, List<Object>> head = buffer.rows.get(stream).headMap(snapshot.cutoffMicros());
                int arrivedInFlight = 0;
                for (Long key : head.keySet()) {
                    if (!snapshot.sentKeys(stream).containsKey(key)) {
                        arrivedInFlight++;
                    }
                }
                head.clear();
                late.put(stream, arrivedInFlight);
            }
            if (buffer.sentUntilMicros == null || buffer.sentUntilMicros < snapshot.cutoffMicros()) {
                buffer.sentUntilMicros = snapshot.cutoffMicros();
            }
            return buffer;
        });
        for (Stream stream : Stream.values()) {
            count(stream, "sent", snapshot.rows(stream).size());
            count(stream, "late", late.getOrDefault(stream, 0));
        }
    }

    /**
     * 한 묶음의 표본을 회원 잠금 한 번으로 넣는다. 범위 밖 표본은 {@link Pending}이 이미 걸렀다.
     * 보낸 until보다 이른 표본은 늦은 표본, 상한을 넘으면 오래된 표본부터 넘침으로 센다(LLD-0220 5.1).
     */
    private void apply(Long memberId, Pending pending) {
        Map<Stream, int[]> dropped = new EnumMap<>(Stream.class);
        if (!pending.rows.isEmpty()) {
            members.compute(memberId, (id, buffer) -> {
                MemberBuffer target = buffer;
                if (target == null) {
                    target = new MemberBuffer();
                }
                for (Map.Entry<Stream, List<Sample>> entry : pending.rows.entrySet()) {
                    TreeMap<Long, List<Object>> rows = target.rows.get(entry.getKey());
                    int[] count = new int[2];
                    for (Sample sample : entry.getValue()) {
                        if (target.sentUntilMicros != null && sample.micros() < target.sentUntilMicros) {
                            count[0]++;
                            continue;
                        }
                        rows.put(sample.micros(), sample.row());
                    }
                    while (rows.size() > MAX_PER_STREAM) {
                        rows.pollFirstEntry();
                        count[1]++;
                    }
                    dropped.put(entry.getKey(), count);
                }
                target.lastAddedAtMs = pending.nowMs;
                return target;
            });
        }
        pending.outOfRange.forEach((stream, amount) -> count(stream, "out_of_range", amount));
        dropped.forEach((stream, count) -> {
            count(stream, "late", count[0]);
            count(stream, "overflow", count[1]);
        });
    }

    /**
     * 경과 나노초 축을 UTC 마이크로초로 바꾼다. 산술은 넘침을 검사하고, 넘치면 그 묶음의 가속을 모두 범위 밖으로 센다.
     * 넘친 값이 정상 범위로 돌아와 전송되지 않게 한다.
     */
    private static void addAcc(Pending pending, SensorBatchRequest.Clock deviceClock, SensorBatchRequest.Axis acc) {
        List<long[]> times = new ArrayList<>(acc.n());
        try {
            long anchorElapsedNs = Long.parseLong(deviceClock.anchorElapsedNs());
            long anchorMicros = Math.multiplyExact(deviceClock.anchorEpochMs(), MICROS_PER_MILLI);
            long elapsedNs = Long.parseLong(acc.t0ElapsedNs());
            for (int i = 0; i < acc.n(); i++) {
                if (i > 0) {
                    elapsedNs = Math.addExact(elapsedNs, acc.dtNs().get(i - 1));
                }
                long deltaMicros = Math.floorDiv(Math.subtractExact(elapsedNs, anchorElapsedNs), NANOS_PER_MICRO);
                times.add(new long[]{i, Math.addExact(anchorMicros, deltaMicros)});
            }
        } catch (ArithmeticException e) {
            pending.outOfRange.merge(Stream.ACC, acc.n(), Integer::sum);
            return;
        }
        for (long[] time : times) {
            List<Integer> mg = acc.mg().get((int) time[0]);
            pending.addMicros(Stream.ACC, time[1], mg.get(0) / MG_PER_G, mg.get(1) / MG_PER_G, mg.get(2) / MG_PER_G);
        }
    }

    /** 묶음마다 착용 한 행. 값이 정해지지 않으면(UNKNOWN 등) 행을 넣지 않는다(LLD-0220 4.4). */
    private static void addWorn(Pending pending, long batchStartMs, Boolean onBody, String wearState) {
        Integer worn = wornOf(onBody, wearState);
        if (worn == null) {
            return;
        }
        pending.addMillis(Stream.WORN, batchStartMs, worn);
    }

    /**
     * AI 담당 답(2026-12-12): {@code wear_state}가 있으면 WORN_VALID, WORN_INVALID는 1, ACTUAL_NOT_WORN, PLANNED_NOT_WORN은 0,
     * UNKNOWN은 행을 보내지 않는다. 없으면 {@code on_body} 그대로다. 검증기는 이 다섯 값과 null만 받지만, 그 밖의 값이 오면
     * 추측해 0이나 1로 보내지 않고 행을 뺀다. 착용 행이 없으면 ver3는 착용으로 보아 판정을 끄지 않는다.
     */
    static Integer wornOf(Boolean onBody, String wearState) {
        if (wearState == null) {
            if (onBody == null) {
                return null;
            }
            if (onBody) {
                return 1;
            }
            return 0;
        }
        return switch (wearState) {
            case "WORN_VALID", "WORN_INVALID" -> 1;
            case "ACTUAL_NOT_WORN", "PLANNED_NOT_WORN" -> 0;
            default -> null;
        };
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

    /**
     * 한 묶음에서 넣을 표본을 스트림별로 모은다. 시각 범위(2020-01-01 이후, 지금 + 600초 이전)는 여기서 본다.
     * 밀리초 시각은 곱하기 전에 밀리초로 검사해 큰 값이 넘쳐 범위 안으로 돌아오지 않게 한다.
     */
    private static final class Pending {

        private final long nowMs;
        private final Map<Stream, List<Sample>> rows = new EnumMap<>(Stream.class);
        private final Map<Stream, Integer> outOfRange = new EnumMap<>(Stream.class);

        private Pending(long nowMs) {
            this.nowMs = nowMs;
        }

        private void addMillis(Stream stream, Long epochMs, Object... values) {
            if (epochMs == null || epochMs < MIN_MS || epochMs > nowMs + MAX_FUTURE_MS) {
                outOfRange.merge(stream, 1, Integer::sum);
                return;
            }
            put(stream, epochMs * MICROS_PER_MILLI, values);
        }

        private void addMicros(Stream stream, long epochMicros, Object... values) {
            if (epochMicros < MIN_MS * MICROS_PER_MILLI || epochMicros > (nowMs + MAX_FUTURE_MS) * MICROS_PER_MILLI) {
                outOfRange.merge(stream, 1, Integer::sum);
                return;
            }
            put(stream, epochMicros, values);
        }

        private void put(Stream stream, long micros, Object[] values) {
            List<Object> row = new ArrayList<>(values.length + 1);
            row.add(seconds(micros));
            row.addAll(Arrays.asList(values));
            rows.computeIfAbsent(stream, key -> new ArrayList<>()).add(new Sample(micros, row));
        }
    }

    /** 한 번 보낼 구간. {@code cutoffMicros}가 요청의 until이고 스트림별로 보낸 키와 행을 함께 든다. */
    record Snapshot(long cutoffMicros, Map<Stream, TreeMap<Long, List<Object>>> rowsByStream) {

        List<List<Object>> rows(Stream stream) {
            return new ArrayList<>(rowsByStream.get(stream).values());
        }

        Map<Long, List<Object>> sentKeys(Stream stream) {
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

        private Long earliestMicros() {
            Long earliest = null;
            for (TreeMap<Long, List<Object>> streamRows : rows.values()) {
                if (!streamRows.isEmpty() && (earliest == null || streamRows.firstKey() < earliest)) {
                    earliest = streamRows.firstKey();
                }
            }
            return earliest;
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

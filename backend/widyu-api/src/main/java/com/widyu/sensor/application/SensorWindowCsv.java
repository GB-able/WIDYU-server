package com.widyu.sensor.application;

import com.widyu.device.DeviceEvent;
import com.widyu.device.DeviceHeartbeat;
import com.widyu.location.raw.LocationFix;
import com.widyu.sensor.SensorBatch;
import com.widyu.sensor.SensorBatchRejection;
import com.widyu.sensor.SensorDroppedRange;
import com.widyu.sensor.dto.request.HeartRateBatchRequest;
import com.widyu.sensor.dto.request.SensorBatchRequest;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 시간대 내보내기의 CSV 행 규칙(LLD-0108 3절). 상태가 없어 시각 환산·구간 경계·phase를 단위 테스트로 검증한다.
 * 원문이 손상되면 {@link IllegalArgumentException}을 던지고, 묶음 하나의 행은 다 검증한 뒤에만 돌려준다.
 */
final class SensorWindowCsv {

    static final ZoneId KST = ZoneId.of("Asia/Seoul");

    static final String LOCATION_HEADER = line("phase", "ts_kst", "ts_ms", "device_id", "session_id", "seq",
            "lat", "lon", "accuracy_m", "speed_mps", "speed_accuracy_mps", "heading_deg", "altitude_m",
            "provider", "is_mock", "reason", "run_id", "server_received_at_ms");
    static final String HR_HEADER = line("phase", "ts_kst", "ts_ms", "device_id", "batch_id", "bpm", "accuracy");
    static final String HR_AVAILABILITY_HEADER = line("phase", "ts_kst", "ts_ms", "device_id", "batch_id", "state");
    static final String IMU_HEADER = line("phase", "ts_kst", "ts_ms", "device_id", "stream", "batch_id",
            "sensor", "x", "y", "z", "unit");
    static final String BATCH_HEADER = line("phase", "ts_kst", "ts_ms", "stream", "device_id", "batch_id",
            "session_id", "seq", "measured_start_ms", "measured_end_ms", "acc_n", "gyro_n", "sample_count",
            "on_body", "wear_state", "missing_reason", "watch_battery_pct", "quality_status", "collection_mode",
            "gyro_mode", "trigger_kind", "server_received_at_ms", "ingest_channel",
            "acc_dup_dropped", "acc_reordered", "acc_stale_dropped");
    static final String DROPPED_HEADER = line("phase", "ts_kst", "ts_ms", "session_id", "from_seq", "to_seq",
            "reason", "server_received_at_ms", "dropped_stream");
    static final String REJECTION_HEADER = line("phase", "ts_kst", "ts_ms", "stream", "device_id", "batch_id",
            "session_id", "seq", "error_code", "ingest_channel");
    static final String HEARTBEAT_HEADER = line("phase", "ts_kst", "ts_ms", "device_id", "watch_device_id",
            "watch_connected", "watch_on_body", "watch_battery_pct", "phone_battery_pct", "phone_charging",
            "socket_connected", "last_hr_ts_ms", "last_imu_ts_ms", "location_permission", "background_restricted",
            "phone_queue_depth", "watch_queue_depth", "phone_app_ver", "watch_app_ver", "phone_os",
            "phone_app_build", "watch_app_build");
    static final String DEVICE_EVENT_HEADER = line("phase", "ts_kst", "ts_ms", "device_id", "source", "kind",
            "attributes", "session_id", "server_received_at_ms");

    private static final DateTimeFormatter KST_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(KST);
    private static final long NANOS_PER_MILLI = 1_000_000L;

    private SensorWindowCsv() {
    }

    /** 요청 시각(from·to)과 여유를 붙인 구간(start·end). 모두 UTC epoch ms이며 양 끝을 포함한다. */
    record Window(long fromMs, long toMs, long startMs, long endMs) {

        boolean contains(long tsMs) {
            return tsMs >= startMs && tsMs <= endMs;
        }

        String phase(long tsMs) {
            if (tsMs < fromMs) {
                return "before";
            }
            if (tsMs > toMs) {
                return "after";
            }
            return "during";
        }
    }

    static String kst(long epochMs) {
        return KST_FORMAT.format(Instant.ofEpochMilli(epochMs));
    }

    static String location(LocationFix fix, Window window) {
        long ts = fix.getTsMs();
        return line(window.phase(ts), kst(ts), ts, fix.getDeviceId(), fix.getSessionId(), fix.getSeq(),
                fix.getLat(), fix.getLon(), fix.getAccuracyM(), fix.getSpeedMps(), fix.getSpeedAccuracyMps(),
                fix.getHeadingDeg(), fix.getAltitudeM(), fix.getProvider(), fix.getIsMock(), fix.getReason(),
                fix.getRunId(), fix.getServerReceivedAtMs());
    }

    static String heartbeat(DeviceHeartbeat heartbeat, Window window) {
        long ts = heartbeat.getTsMs();
        return line(window.phase(ts), kst(ts), ts, heartbeat.getDeviceId(), heartbeat.getWatchDeviceId(),
                heartbeat.getWatchConnected(), heartbeat.getWatchOnBody(), heartbeat.getWatchBatteryPct(),
                heartbeat.getPhoneBatteryPct(), heartbeat.getPhoneCharging(), heartbeat.getSocketConnected(),
                heartbeat.getLastHrTsMs(), heartbeat.getLastImuTsMs(), heartbeat.getLocationPermission(),
                heartbeat.getBackgroundRestricted(), heartbeat.getPhoneQueueDepth(), heartbeat.getWatchQueueDepth(),
                heartbeat.getPhoneAppVer(), heartbeat.getWatchAppVer(), heartbeat.getPhoneOs(),
                heartbeat.getPhoneAppBuild(), heartbeat.getWatchAppBuild());
    }

    /** 기기 상태 바뀜 한 건. phase·시각은 바뀐 시각 기준이고 attributes는 JSON 문자열 그대로다(LLD-0129). */
    static String deviceEvent(DeviceEvent event, Window window) {
        long ts = event.getOccurredAtMs();
        return line(window.phase(ts), kst(ts), ts, event.getDeviceId(), event.getSource(), event.getKind(),
                event.getAttributes(), event.getSessionId(), event.getServerReceivedAtMs());
    }

    /**
     * 기기가 버린 묶음 번호 구간(양 끝 포함). phase·시각은 버린 시각 기준이다(LLD-0124).
     * 데이터 종류는 기존 열 순서를 지키려고 끝에 붙인다(LLD-0166).
     */
    static String dropped(SensorDroppedRange range, Window window) {
        long ts = range.getTsMs();
        return line(window.phase(ts), kst(ts), ts, range.getSessionId(), range.getFromSeq(), range.getToSeq(),
                range.getReason(), range.getServerReceivedAtMs(), range.getDroppedStream());
    }

    /**
     * 묶음의 phase·시각은 측정 시작 기준이다. 구간과 겹치는 묶음만 들어오므로 시작이 구간 앞일 수 있다.
     * 앱이 버린 표본 수 세 칸은 기존 열 순서를 지키려고 끝에 붙인다(LLD-0205).
     */
    static String batch(SensorBatch batch, Window window) {
        long ts = batch.getMeasuredAtStartMs();
        return line(window.phase(ts), kst(ts), ts, batch.getStream(), batch.getDeviceId(), batch.getBatchId(),
                batch.getSessionId(), batch.getSeq(), batch.getMeasuredAtStartMs(), batch.getMeasuredAtEndMs(),
                batch.getAccN(), batch.getGyroN(), batch.getSampleCount(), batch.getOnBody(), batch.getWearState(),
                batch.getMissingReason(), batch.getWatchBatteryPct(), batch.getQualityStatus(),
                batch.getCollectionMode(), batch.getGyroMode(), batch.getTriggerKind(),
                batch.getServerReceivedAtMs(), batch.getIngestChannel(),
                batch.getAccDupDropped(), batch.getAccReordered(), batch.getAccStaleDropped());
    }

    /** 서버가 거절한 묶음 한 건. 거절된 본문의 측정 시각은 믿을 수 없어 phase·시각은 서버 수신 시각 기준이다(LLD-0128). */
    static String rejection(SensorBatchRejection rejection, Window window) {
        long ts = rejection.getReceivedAtMs();
        return line(window.phase(ts), kst(ts), ts, rejection.getStream(), rejection.getDeviceId(),
                rejection.getBatchId(), rejection.getSessionId(), rejection.getSeq(), rejection.getErrorCode(),
                rejection.getIngestChannel());
    }

    static List<String> heartRows(SensorBatch batch, HeartRateBatchRequest request, Window window) {
        if (request.samples() == null || !batch.getBatchId().equals(request.batchId())) {
            throw new IllegalArgumentException("심박 원문과 묶음 목록이 다름");
        }
        List<String> rows = new ArrayList<>();
        for (HeartRateBatchRequest.Sample sample : request.samples()) {
            if (sample == null || sample.tsMs() == null || sample.bpm() == null) {
                throw new IllegalArgumentException("심박 표본 손상");
            }
            long ts = sample.tsMs();
            if (!window.contains(ts)) {
                continue;
            }
            rows.add(line(window.phase(ts), kst(ts), ts, batch.getDeviceId(), batch.getBatchId(),
                    sample.bpm(), sample.accuracy()));
        }
        return rows;
    }

    /** 심박 원문에 실린 측정 가능 상태 변화. phase·시각은 상태가 바뀐 시각 기준이다(LLD-0200). */
    static List<String> heartAvailabilityRows(SensorBatch batch, HeartRateBatchRequest request, Window window) {
        if (request.availability() == null) {
            return List.of();
        }
        List<String> rows = new ArrayList<>();
        for (HeartRateBatchRequest.Availability change : request.availability()) {
            if (change == null || change.tsMs() == null || change.state() == null) {
                throw new IllegalArgumentException("심박 측정 가능 상태 손상");
            }
            long ts = change.tsMs();
            if (!window.contains(ts)) {
                continue;
            }
            rows.add(line(window.phase(ts), kst(ts), ts, batch.getDeviceId(), batch.getBatchId(), change.state()));
        }
        return rows;
    }

    static List<String> imuRows(SensorBatch batch, SensorBatchRequest request, Window window) {
        if (request.clock() == null || !batch.getBatchId().equals(request.batchId())) {
            throw new IllegalArgumentException("IMU 원문과 묶음 목록이 다름");
        }
        List<String> rows = new ArrayList<>();
        addAxis(rows, batch, request, request.acc(), "acc", window);
        addAxis(rows, batch, request, request.gyro(), "gyro", window);
        addBaro(rows, batch, request, window);
        return rows;
    }

    /**
     * 기압 표본은 같은 열에 sensor=baro, x=hPa, y·z 빈칸으로 싣는다(LLD-0212). 시각 환산은 축과 같다.
     * 값은 숫자 그대로 넘긴다. 문자열로 바꾸면 음수에 수식 방지 따옴표가 붙고, toPlainString은 1E999999999를 펼치다 힙을 다 쓴다.
     */
    private static void addBaro(List<String> rows, SensorBatch batch, SensorBatchRequest request, Window window) {
        SensorBatchRequest.Baro baro = request.baro();
        if (baro == null) {
            return;
        }
        if (baro.n() == null || baro.n() < 1 || baro.hpa() == null || baro.hpa().size() != baro.n()
                || baro.dtNs() == null || baro.dtNs().size() != baro.n() - 1 || baro.t0ElapsedNs() == null) {
            throw new IllegalArgumentException("기압 구조 손상");
        }
        try {
            long elapsedNs = Long.parseLong(baro.t0ElapsedNs());
            long anchorElapsedNs = Long.parseLong(request.clock().anchorElapsedNs());
            long anchorEpochMs = request.clock().anchorEpochMs();
            for (int index = 0; index < baro.n(); index++) {
                if (index > 0) {
                    elapsedNs = Math.addExact(elapsedNs, baro.dtNs().get(index - 1));
                }
                long ts = Math.addExact(anchorEpochMs,
                        Math.floorDiv(Math.subtractExact(elapsedNs, anchorElapsedNs), NANOS_PER_MILLI));
                if (!window.contains(ts)) {
                    continue;
                }
                BigDecimal hpa = baro.hpa().get(index);
                if (hpa == null) {
                    throw new IllegalArgumentException("기압 표본 손상");
                }
                rows.add(line(window.phase(ts), kst(ts), ts, batch.getDeviceId(), batch.getStream(),
                        batch.getBatchId(), "baro", hpa, null, null, "hPa"));
            }
        } catch (ArithmeticException | NumberFormatException | NullPointerException e) {
            throw new IllegalArgumentException("기압 시각 환산 불가");
        }
    }

    /** 표본 시각 = anchor_epoch_ms + floor((t0 + 누적 dt - anchor_elapsed) / 1e6). 닫은 PR #880과 같은 식이다. */
    private static void addAxis(List<String> rows, SensorBatch batch, SensorBatchRequest request,
                                SensorBatchRequest.Axis axis, String sensor, Window window) {
        if (axis == null) {
            return;
        }
        List<List<Integer>> values = axis.mrads();
        String unit = "mrad_s";
        if ("acc".equals(sensor)) {
            values = axis.mg();
            unit = "mg";
        }
        if (axis.n() == null || axis.n() < 1 || values == null || values.size() != axis.n()
                || axis.dtNs() == null || axis.dtNs().size() != axis.n() - 1 || axis.t0ElapsedNs() == null) {
            throw new IllegalArgumentException("IMU 축 구조 손상");
        }
        try {
            long elapsedNs = Long.parseLong(axis.t0ElapsedNs());
            long anchorElapsedNs = Long.parseLong(request.clock().anchorElapsedNs());
            long anchorEpochMs = request.clock().anchorEpochMs();
            for (int index = 0; index < axis.n(); index++) {
                if (index > 0) {
                    elapsedNs = Math.addExact(elapsedNs, axis.dtNs().get(index - 1));
                }
                long ts = Math.addExact(anchorEpochMs,
                        Math.floorDiv(Math.subtractExact(elapsedNs, anchorElapsedNs), NANOS_PER_MILLI));
                if (!window.contains(ts)) {
                    continue;
                }
                List<Integer> sample = values.get(index);
                if (sample == null || sample.size() != 3 || sample.contains(null)) {
                    throw new IllegalArgumentException("IMU 표본 손상");
                }
                rows.add(line(window.phase(ts), kst(ts), ts, batch.getDeviceId(), batch.getStream(),
                        batch.getBatchId(), sensor, sample.get(0), sample.get(1), sample.get(2), unit));
            }
        } catch (ArithmeticException | NumberFormatException | NullPointerException e) {
            throw new IllegalArgumentException("IMU 시각 환산 불가");
        }
    }

    static String line(Object... values) {
        StringBuilder line = new StringBuilder();
        for (int index = 0; index < values.length; index++) {
            if (index > 0) {
                line.append(',');
            }
            line.append(escape(values[index]));
        }
        return line.append('\n').toString();
    }

    /** 스프레드시트가 수식으로 읽는 문자로 시작하는 문자열은 앞에 작은따옴표를 붙인다. 숫자(음수 좌표 등)는 그대로 둔다. */
    private static String escape(Object value) {
        if (value == null) {
            return "";
        }
        String text = value.toString();
        if (value instanceof CharSequence && startsLikeFormula(text)) {
            text = "'" + text;
        }
        if (text.indexOf(',') < 0 && text.indexOf('"') < 0 && text.indexOf('\n') < 0 && text.indexOf('\r') < 0) {
            return text;
        }
        return '"' + text.replace("\"", "\"\"") + '"';
    }

    private static boolean startsLikeFormula(String text) {
        if (text.isEmpty()) {
            return false;
        }
        char first = text.charAt(0);
        return first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r';
    }
}

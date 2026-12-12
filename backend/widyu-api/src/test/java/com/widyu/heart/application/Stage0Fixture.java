package com.widyu.heart.application;

import com.widyu.global.properties.SensorProperties;
import com.widyu.global.properties.Stage0Properties;
import com.widyu.sensor.dto.request.HeartRateBatchRequest;
import com.widyu.sensor.dto.request.SensorBatchRequest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

/** ver3 전송(LLD-0220) 테스트의 설정, 시계, 표본. */
final class Stage0Fixture {

    /** 테스트 기준 서버 시각(2026-11-29 UTC 근처). 범위 검사(2020년 이후, 지금 + 600초 이전) 안이다. */
    static final long NOW_MS = 1_796_000_000_000L;
    static final Long MEMBER_ID = 7L;
    static final String URL = "http://ver3:5000/";

    private Stage0Fixture() {
    }

    static Stage0Properties properties(String url) {
        return new Stage0Properties(url, Duration.ofSeconds(15), Duration.ofSeconds(5));
    }

    static SensorProperties sensorProperties() {
        SensorProperties.Config config = new SensorProperties.Config(
                "continuous", 50, 1, 1.8, 0, 0, 0, 0, 0, 0, 0, "product", false, 0);
        return new SensorProperties(32_768, config, null, null, null, null, null, null);
    }

    /** 기기 시계. 기준점 경과 1초가 벽시계 {@code anchorEpochMs}다. */
    static SensorBatchRequest.Clock deviceClock(long anchorEpochMs) {
        return SensorBatchRequest.Clock.of("boot-1", "cm-1", "1000000000", anchorEpochMs, 2.0);
    }

    static SensorBatchRequest.Axis acc(String t0ElapsedNs, List<Long> dtNs, List<List<Integer>> mg) {
        return new SensorBatchRequest.Axis(50.0, mg.size(), t0ElapsedNs, dtNs, mg, null, null, null, null);
    }

    static HeartRateBatchRequest.Sample hr(int bpm, long tsMs, String accuracy) {
        return HeartRateBatchRequest.Sample.of(bpm, tsMs, accuracy);
    }

    static long micros(long epochMs) {
        return epochMs * 1_000L;
    }

    /** 테스트가 시각을 옮길 수 있는 시계. */
    static final class MutableClock extends Clock {

        private long millis;

        MutableClock(long millis) {
            this.millis = millis;
        }

        void set(long millis) {
            this.millis = millis;
        }

        @Override
        public long millis() {
            return millis;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}

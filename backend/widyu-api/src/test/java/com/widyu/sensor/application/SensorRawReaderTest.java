package com.widyu.sensor.application;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.times;

import com.widyu.global.config.JpaAuditingConfig;
import com.widyu.global.infrastructure.s3.S3Service;
import com.widyu.member.Member;
import com.widyu.sensor.SensorBatch;
import com.widyu.sensor.repository.SensorRawRepository;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@DataJpaTest
@ActiveProfiles("test")
@Import({JpaAuditingConfig.class, SensorRawRepository.class})
@DisplayName("센서 원문 읽기 테스트")
class SensorRawReaderTest {

    /** 재직렬화하면 달라지는 원문들. 공백, 필드 순서, 한글, 모르는 필드, 깨진 UTF-8 바이트를 섞는다. */
    private static final byte[] SPACED = "{ \"b\" : 1.0,\n  \"a\":\"가나다\" }\n".getBytes(UTF_8);
    private static final byte[] UNKNOWN_FIELD = "{\"unknown\":[1,2,3],\"seq\":7}".getBytes(UTF_8);
    private static final byte[] RAW_BYTES = {0, 13, 10, (byte) 0xff, (byte) 0xc3, 0};
    private static final byte[] LAST = "{\"z\":0}".getBytes(UTF_8);

    @Autowired private SensorRawRepository sensorRawRepository;
    @Autowired private TestEntityManager entityManager;
    @Autowired private JdbcTemplate jdbc;

    private final Map<String, byte[]> objects = new HashMap<>();
    private final S3Service s3Service = SensorRawFixture.memoryS3(objects);

    @Test
    @DisplayName("전용 객체, 임시 보관, 묶음 객체가 섞여도 보낸 바이트를 입력 순서대로 돌려주고 묶음 객체는 한 번만 받는다")
    void 세_곳이_섞여도_보낸_바이트를_입력_순서대로_돌려준다() {
        // given
        Member member = entityManager.persist(SensorRawFixture.senior());
        SensorBatch own = persist(member, "01KBBBBBBBBBBBBBBBBBBBBBB1", SPACED);
        jdbc.update("UPDATE sensor_batch SET s3_key = 'sensor/own.json' WHERE sensor_batch_id = ?", own.getId());
        entityManager.refresh(own);
        objects.put("sensor/own.json", SPACED);
        SensorBatch staged = persist(member, "01KBBBBBBBBBBBBBBBBBBBBBB2", UNKNOWN_FIELD);
        stage(staged, UNKNOWN_FIELD);
        SensorBatch first = persist(member, "01KBBBBBBBBBBBBBBBBBBBBBB3", RAW_BYTES);
        SensorBatch second = persist(member, "01KBBBBBBBBBBBBBBBBBBBBBB4", LAST);
        bundle("sensor/bundle.bin.gz", first, second);
        objects.put("sensor/bundle.bin.gz", SensorRawFixture.gzip(concat(RAW_BYTES, LAST)));

        // when
        List<byte[]> payloads = reader().read(List.of(second, staged, own, first), Runnable::run);

        // then
        assertThat(payloads).containsExactly(LAST, UNKNOWN_FIELD, SPACED, RAW_BYTES);
        then(s3Service).should(times(1)).downloadBytes("sensor/bundle.bin.gz");
    }

    @Test
    @DisplayName("묶음을 읽어 둔 뒤 원문이 묶음 객체로 옮겨져도 새 위치에서 읽는다")
    void 묶음을_읽어_둔_뒤_원문이_옮겨져도_읽는다() {
        // given: 엔티티는 배정 전에 읽은 값이라 객체 번호가 비어 있다
        Member member = entityManager.persist(SensorRawFixture.senior());
        SensorBatch batch = persist(member, "01KBBBBBBBBBBBBBBBBBBBBBB1", SPACED);
        stage(batch, SPACED);
        bundle("sensor/bundle.bin.gz", batch);
        objects.put("sensor/bundle.bin.gz", SensorRawFixture.gzip(SPACED));
        jdbc.update("DELETE FROM sensor_batch_raw");

        // when
        List<byte[]> payloads = reader().read(List.of(batch), Runnable::run);

        // then
        assertThat(batch.getSensorObjectId()).isNull();
        assertThat(payloads).containsExactly(SPACED);
    }

    @Test
    @DisplayName("객체에 배정됐지만 아직 올리지 않은 묶음은 임시 보관에서 읽고 S3를 부르지 않는다")
    void 배정됐지만_올리지_않은_묶음은_임시_보관에서_읽는다() {
        // given
        Member member = entityManager.persist(SensorRawFixture.senior());
        SensorBatch batch = persist(member, "01KBBBBBBBBBBBBBBBBBBBBBB1", SPACED);
        stage(batch, SPACED);
        bundle("sensor/bundle.bin.gz", batch);

        // when
        List<byte[]> payloads = reader().read(List.of(batch), Runnable::run);

        // then
        assertThat(payloads).containsExactly(SPACED);
        then(s3Service).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("잘라낸 바이트의 해시가 다르거나 원문이 어디에도 없으면 다른 바이트를 돌려주지 않고 예외를 낸다")
    void 해시가_다르거나_원문이_없으면_예외를_낸다() {
        // given
        Member member = entityManager.persist(SensorRawFixture.senior());
        SensorBatch corrupted = persist(member, "01KBBBBBBBBBBBBBBBBBBBBBB1", SPACED);
        bundle("sensor/bundle.bin.gz", corrupted);
        objects.put("sensor/bundle.bin.gz", SensorRawFixture.gzip(new byte[SPACED.length]));
        SensorBatch missing = persist(member, "01KBBBBBBBBBBBBBBBBBBBBBB2", LAST);

        // when & then
        assertThatThrownBy(() -> reader().read(List.of(corrupted), Runnable::run))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("hash mismatch");
        assertThatThrownBy(() -> reader().read(List.of(missing), Runnable::run))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("missing");
    }

    @Test
    @DisplayName("압축이 깨진 객체를 읽으면 예외이고, 그 객체와 상관없는 묶음은 그대로 읽힌다")
    void 압축이_깨진_객체를_읽으면_예외이고_다른_묶음은_읽힌다() {
        // given: 하나는 압축 본문이 바뀌었고 하나는 뒤가 잘렸다
        Member member = entityManager.persist(SensorRawFixture.senior());
        SensorBatch flipped = persist(member, "01KBBBBBBBBBBBBBBBBBBBBBB1", SPACED);
        bundle("sensor/flipped.bin.gz", flipped);
        byte[] broken = SensorRawFixture.gzip(SPACED);
        broken[broken.length / 2] ^= 0x55;
        objects.put("sensor/flipped.bin.gz", broken);
        SensorBatch truncated = persist(member, "01KBBBBBBBBBBBBBBBBBBBBBB2", UNKNOWN_FIELD);
        bundle("sensor/truncated.bin.gz", truncated);
        byte[] whole = SensorRawFixture.gzip(UNKNOWN_FIELD);
        objects.put("sensor/truncated.bin.gz", java.util.Arrays.copyOf(whole, whole.length - 6));
        SensorBatch healthy = persist(member, "01KBBBBBBBBBBBBBBBBBBBBBB3", LAST);
        bundle("sensor/healthy.bin.gz", healthy);
        objects.put("sensor/healthy.bin.gz", SensorRawFixture.gzip(LAST));

        // when & then
        assertThatThrownBy(() -> reader().read(List.of(healthy, flipped), Runnable::run))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> reader().read(List.of(truncated), Runnable::run))
                .isInstanceOf(IllegalStateException.class);
        assertThat(reader().read(List.of(healthy), Runnable::run)).containsExactly(LAST);
    }

    private SensorRawReader reader() {
        return new SensorRawReader(s3Service, sensorRawRepository);
    }

    private SensorBatch persist(Member member, String batchId, byte[] payload) {
        return entityManager.persistAndFlush(SensorRawFixture.batch(member, batchId, "imu_watch", null, payload));
    }

    private void stage(SensorBatch batch, byte[] payload) {
        jdbc.update("INSERT INTO sensor_batch_raw (sensor_batch_id, payload) VALUES (?, ?)", batch.getId(), payload);
    }

    private void bundle(String objectKey, SensorBatch... batches) {
        jdbc.update("INSERT INTO sensor_object (created_at, updated_at, member_id, object_key)"
                + " VALUES (CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, ?, ?)", batches[0].getMember().getId(), objectKey);
        Long objectId = jdbc.queryForObject("SELECT MAX(sensor_object_id) FROM sensor_object", Long.class);
        int offset = 0;
        for (SensorBatch batch : batches) {
            jdbc.update("UPDATE sensor_batch SET sensor_object_id = ?, object_offset = ? WHERE sensor_batch_id = ?",
                    objectId, offset, batch.getId());
            offset += batch.getByteSize();
        }
    }

    private static byte[] concat(byte[] left, byte[] right) {
        byte[] joined = java.util.Arrays.copyOf(left, left.length + right.length);
        System.arraycopy(right, 0, joined, left.length, right.length);
        return joined;
    }
}

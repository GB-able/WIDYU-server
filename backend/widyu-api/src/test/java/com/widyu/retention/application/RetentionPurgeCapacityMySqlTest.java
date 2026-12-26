package com.widyu.retention.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

import com.widyu.global.config.JpaAuditingConfig;
import com.widyu.global.infrastructure.s3.S3Service;
import com.widyu.global.properties.RetentionPurgeProperties;
import com.widyu.retention.repository.DataPurgeLogRepository;
import com.widyu.retention.repository.RetentionPurgeRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 워치 30명의 하루치(심박 2,592,000행, 센서 묶음 1,382,400행)를 하룻밤 실행 한 번에 지우는지, 지우는 동안 수신 저장과
 * 참가 기록 변경이 기다리는지 실제 MySQL 8에서 확인한다(LLD-0229 7절). S3 삭제는 가짜라 그 시간은 재지 않는다.
 *
 * <p>실행: {@code RETENTION_MYSQL_URL=jdbc:mysql://127.0.0.1:<port>/retention_<name> DB_USERNAME=root DB_PASSWORD=
 * ./gradlew :backend:widyu-api:test --tests 'com.widyu.retention.application.RetentionPurgeCapacityMySqlTest'}.
 * {@code ddl-auto=create}라 일회용 DB만 지정한다. 자료를 넣는 데만 몇 분 걸리고 디스크를 약 5GB 쓴다.
 */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.MySQLDialect",
        "spring.jpa.hibernate.ddl-auto=create"
})
@Import({JpaAuditingConfig.class, RetentionPurgeRepository.class})
@EnableConfigurationProperties(RetentionPurgeProperties.class)
@EnabledIfEnvironmentVariable(named = "RETENTION_MYSQL_URL", matches = ".+")
@Tag("retention-mysql")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DisplayName("워치 30명 하루치 삭제 MySQL 확인")
class RetentionPurgeCapacityMySqlTest {

    private static final Logger log = LoggerFactory.getLogger(RetentionPurgeCapacityMySqlTest.class);

    /** 지울 회원 30명과 실증 참가자 1명. 행은 이 순서로 번갈아 들어간다. */
    private static final int WATCHES = 30;
    private static final int MEMBERS = WATCHES + 1;
    private static final int SEED_CHUNK = 100_000;
    private static final long OLD_CAP = 300_000;
    private static final long DAILY_HEART = WATCHES * 86_400L;
    private static final long DAILY_SENSOR = WATCHES * 46_080L;
    /** 하루치에, 옛 상한으로 한 번 지울 30만 행을 더한다. 그래야 두 번째 실행이 정확히 하루치를 지운다. */
    private static final long HEART_EXPIRED_PER_MEMBER = (DAILY_HEART + OLD_CAP) / WATCHES;
    private static final long SENSOR_EXPIRED_PER_MEMBER = (DAILY_SENSOR + OLD_CAP) / WATCHES;
    private static final long HEART_ROWS = 3_100_000;
    private static final long SENSOR_ROWS = 1_860_000;
    /** 워치 30명은 초당 약 16번 저장한다(심박 3초, 움직임 5초마다). */
    private static final long INGEST_PERIOD_NANOS = TimeUnit.MILLISECONDS.toNanos(62);
    /** 잠금을 조각 사이에 쥐면 참가 기록 변경은 삭제가 끝날 때까지(수십 초 이상) 기다린다. */
    private static final double MAX_WAIT_MS = 5_000;

    @Autowired private RetentionPurgeRepository retentionPurgeRepository;
    @Autowired private DataPurgeLogRepository dataPurgeLogRepository;
    @Autowired private RetentionPurgeProperties defaults;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;

    private final List<Double> chunkMillis = new ArrayList<>();
    private MeterRegistry meterRegistry;
    /** 지표는 서비스가 든 값을 약하게 참조한다. 지역 변수로 두면 검증 전에 수거되어 지표가 NaN이 될 수 있다. */
    private RetentionPurgeService purgeService;
    private List<Long> memberIds;
    private long participationId;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = System.getenv("RETENTION_MYSQL_URL");
        if (url == null || !url.matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/retention_[a-zA-Z0-9_]+(\\?.*)?")) {
            throw new IllegalArgumentException("루프백의 일회용 retention_ 데이터베이스만 허용합니다.");
        }
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> System.getenv().getOrDefault("DB_USERNAME", "root"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("DB_PASSWORD", ""));
    }

    @Test
    @DisplayName("옛 상한으로 지우면 하루치가 남고, 기본 상한으로 지우면 수신과 참가 기록 변경을 막지 않고 한 번에 모두 삭제한다")
    void 기본_상한은_워치_30명의_하루치를_한_번에_지운다() throws Exception {
        // given
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        seed(now);
        try (Load idle = new Load("삭제 전")) {
            TimeUnit.SECONDS.sleep(30);
        }

        // when: 옛 상한
        purge(OLD_CAP, now, "옛 상한");

        // then: 하루치가 그대로 남고 기록과 지표로 보인다
        assertThat(lastLog("heart_rate_event")).containsEntry("deleted_rows", OLD_CAP).containsEntry("capped", true);
        assertThat(remainingRows("heart_rate_event")).isEqualTo(DAILY_HEART);
        assertThat(remainingRows("sensor_batch")).isEqualTo(DAILY_SENSOR);

        // when: 기본 상한, 수신과 참가 기록 변경을 함께 돌린다
        Load busy = new Load("삭제 중");
        try (busy) {
            purge(defaults.maxRowsPerTable(), now, "기본 상한");
        }

        // then: 하루치를 모두 지우고 참가자와 기간 안의 행은 남는다
        assertThat(lastLog("heart_rate_event"))
                .containsEntry("deleted_rows", DAILY_HEART).containsEntry("capped", false);
        assertThat(lastLog("sensor_batch"))
                .containsEntry("deleted_rows", DAILY_SENSOR).containsEntry("capped", false);
        assertThat(remainingRows("heart_rate_event")).isZero();
        assertThat(remainingRows("sensor_batch")).isZero();
        assertThat(expiredRowsByParticipant("heart_rate_event", now))
                .containsExactly(Map.entry(true, HEART_EXPIRED_PER_MEMBER));
        assertThat(expiredRowsByParticipant("sensor_batch", now))
                .containsExactly(Map.entry(true, SENSOR_EXPIRED_PER_MEMBER));
        assertThat(rowsBetween("heart_rate_event", now.minusDays(30), now.minusDays(29)))
                .isEqualTo(HEART_ROWS - MEMBERS * HEART_EXPIRED_PER_MEMBER);
        assertThat(rowsBetween("sensor_batch", now.minusDays(30), now.minusDays(29)))
                .isEqualTo(SENSOR_ROWS - MEMBERS * SENSOR_EXPIRED_PER_MEMBER);
        assertThat(max(busy.ingestMillis)).isLessThan(MAX_WAIT_MS);
        assertThat(max(busy.participationMillis)).isLessThan(MAX_WAIT_MS);
    }

    private void purge(long maxRows, LocalDateTime now, String label) {
        S3Service s3 = mock(S3Service.class, withSettings().stubOnly());
        given(s3.deleteFilesByKeys(anyList())).willReturn(List.of());
        // 같은 이름과 태그의 지표는 처음 등록한 값만 보므로 서비스마다 저장소를 따로 둔다. 실제 서비스는 하나뿐이다.
        meterRegistry = new SimpleMeterRegistry();
        purgeService = new RetentionPurgeService(retentionPurgeRepository, dataPurgeLogRepository,
                new RetentionPurgeProperties(false, maxRows), new TimedTransactions(), s3, meterRegistry);
        chunkMillis.clear();
        purgeService.purgeExpired(now);
        // 앞의 빈 표 둘이 확인 조각을 하나씩 남기고, 상한에 닿지 않은 표는 끝에 빈 확인 조각을 하나 더 남긴다.
        int from = 2;
        for (String table : List.of("heart_rate_event", "sensor_batch")) {
            Map<String, Object> row = lastLog(table);
            log.info("[CAPACITY] {} table={} targetRows={} deletedRows={} capped={} elapsedMs={}", label, table,
                    row.get("target_rows"), row.get("deleted_rows"), row.get("capped"), row.get("elapsed_ms"));
            int to = from + (int) Math.ceilDiv((long) row.get("deleted_rows"), RetentionPurgeService.CHUNK_SIZE);
            logPercentiles(label + " 조각 " + table, chunkMillis.subList(from, to));
            from = to;
            if (Boolean.FALSE.equals(row.get("capped"))) {
                from++;
            }
        }
    }

    private Map<String, Object> lastLog(String table) {
        return jdbc.queryForMap("SELECT target_rows, deleted_rows, capped,"
                + " TIMESTAMPDIFF(MICROSECOND, started_at, finished_at) DIV 1000 AS elapsed_ms FROM data_purge_log"
                + " WHERE target = ? ORDER BY data_purge_log_id DESC LIMIT 1", table);
    }

    private double remainingRows(String table) {
        return meterRegistry.get("retention.purge.remaining.rows").tag("target", table).gauge().value();
    }

    /** 기간이 지났는데 남은 행 수를 참가자인지로 나눈다. */
    private Map<Boolean, Long> expiredRowsByParticipant(String table, LocalDateTime now) {
        Map<Boolean, Long> rows = new HashMap<>();
        jdbc.query("SELECT member_id = ? AS participant, COUNT(*) FROM " + table
                        + " WHERE created_at < ? GROUP BY participant",
                rs -> {
                    rows.put(rs.getBoolean(1), rs.getLong(2));
                }, participantId(), now.minusDays(30));
        return rows;
    }

    private long rowsBetween(String table, LocalDateTime from, LocalDateTime to) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE created_at >= ? AND created_at < ?",
                Long.class, from, to);
    }

    private long participantId() {
        return memberIds.get(WATCHES);
    }

    private void seed(LocalDateTime now) {
        for (int i = 0; i < MEMBERS; i++) {
            jdbc.update("INSERT INTO member (created_at, updated_at, type, status, role, name, phone_number,"
                    + " medication_alarm_revision, notification_policy_revision)"
                    + " VALUES (NOW(6), NOW(6), 'SENIOR', 'ACTIVE', 'USER', '홍길동', ?, 0, 0)",
                    String.format("0106000%04d", i));
        }
        memberIds = jdbc.queryForList("SELECT id FROM member ORDER BY id", Long.class);
        jdbc.update("INSERT INTO study_participation (created_at, updated_at, active_key, consent_version,"
                + " consented_at, participation_id, status, study_id, member_id)"
                + " VALUES (NOW(6), NOW(6), '1', 'v1', CURDATE(), 'part-capacity', 'ACTIVE', 'study-1', ?)",
                participantId());
        participationId = jdbc.queryForObject("SELECT study_participation_id FROM study_participation", Long.class);
        jdbc.execute("CREATE TABLE capacity_seq (n INT PRIMARY KEY)");
        jdbc.execute("INSERT INTO capacity_seq SELECT a.n + b.n * 10 + c.n * 100 + d.n * 1000 + e.n * 10000 FROM "
                + String.join(", ", List.of(digits("a"), digits("b"), digits("c"), digits("d"), digits("e"))));

        LocalDateTime cutoff = now.minusDays(30);
        // 1명이 1초에 1행
        Timestamp heartStart = Timestamp.valueOf(cutoff.minusSeconds(HEART_EXPIRED_PER_MEMBER));
        for (long offset = 0; offset < HEART_ROWS; offset += SEED_CHUNK) {
            jdbc.update("INSERT INTO heart_rate_event (created_at, updated_at, member_id, heart_rate, measured_at,"
                    + " status, accuracy, batch_id) SELECT t, t, ? + k % ?, 72, t, 'NORMAL', 'HIGH', LPAD(k, 26, '0')"
                    + " FROM (SELECT n + ? AS k, CAST(? AS DATETIME(6)) + INTERVAL ((n + ?) DIV ?) SECOND AS t"
                    + " FROM capacity_seq) s"
                    + " ORDER BY k", memberIds.get(0), MEMBERS, offset, heartStart, offset, MEMBERS);
        }
        // 1명이 1.875초에 1행(하루 46,080행)
        Timestamp sensorStart = Timestamp.valueOf(
                cutoff.minus(SENSOR_EXPIRED_PER_MEMBER * 1_875, ChronoUnit.MILLIS));
        for (long offset = 0; offset < SENSOR_ROWS; offset += SEED_CHUNK) {
            jdbc.update(SENSOR_INSERT + " SELECT t, t, LPAD(k, 26, '0'), ? + k % ?, IF(k % 8 < 5, 'hr', 'acc_gyro'),"
                            + SENSOR_VALUES + " FROM (SELECT n + ? AS k,"
                            + " CAST(? AS DATETIME(6)) + INTERVAL ((n + ?) DIV ?) * 1875000 MICROSECOND AS t"
                            + " FROM capacity_seq"
                            + " WHERE n + ? < ?) s ORDER BY k",
                    memberIds.get(0), MEMBERS, offset, sensorStart, offset, MEMBERS, offset, SENSOR_ROWS);
        }
        jdbc.execute("DROP TABLE capacity_seq");
        jdbc.queryForList("ANALYZE TABLE heart_rate_event, sensor_batch, study_participation, member");
        jdbc.queryForList("SELECT table_name AS t, table_rows AS r, data_length AS d, index_length AS i"
                        + " FROM information_schema.tables WHERE table_schema = DATABASE()"
                        + " AND table_name IN ('heart_rate_event', 'sensor_batch')")
                .forEach(row -> log.info("[CAPACITY] seeded {}", row));
    }

    private static String digits(String alias) {
        return "(SELECT 0 n UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4"
                + " UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) "
                + alias;
    }

    private static final String SENSOR_INSERT = "INSERT INTO sensor_batch (created_at, updated_at, batch_id, member_id,"
            + " stream, source, device_id, session_id, seq, boot_id, clock_mapping_id, anchor_elapsed_ns,"
            + " anchor_epoch_ms, uncertainty_ms, measured_at_start_ms, measured_at_end_ms, server_received_at_ms,"
            + " accepted_at_ms, persisted_at_ms, model_available_at_server_ms, on_body, wear_state, quality_status,"
            + " gyro_backfill, is_resend, config_mismatch, byte_size, payload_sha256, s3_key)";
    /** 앞의 다섯 칸(시각 둘, 묶음 번호, 회원, 스트림) 뒤 값. 행 번호는 {@code k}, 시각은 {@code t}다. */
    private static final String SENSOR_VALUES = " 'watch', CONCAT('watch-', LPAD(k % 31, 30, '0')),"
            + " CONCAT('session-', LPAD(k % 31, 28, '0')), k, LPAD('boot', 36, '0'),"
            + " LPAD('mapping', 36, '0'), k, k, 2.0,"
            + " UNIX_TIMESTAMP(t) * 1000, UNIX_TIMESTAMP(t) * 1000 + 3000, 1, 1, 1, 1, TRUE, 'WORN_VALID', 'OK', FALSE,"
            + " FALSE, FALSE, 771, SHA2(k, 256), CONCAT('sensor/', k % 31, '/watch-', LPAD(k % 31, 30, '0'), '/hr/',"
            + " LPAD(k, 26, '0'), '-', SHA2(k, 256), '.json')";

    private static double max(List<Double> values) {
        return values.stream().mapToDouble(Double::doubleValue).max().orElseThrow();
    }

    private static void logPercentiles(String label, List<Double> values) {
        List<Double> sorted = values.stream().sorted().toList();
        log.info("[CAPACITY] {} n={} avgMs={} p50={} p95={} p99={} max={}", label, sorted.size(),
                round(sorted.stream().mapToDouble(Double::doubleValue).average().orElse(0)),
                round(at(sorted, 0.50)), round(at(sorted, 0.95)), round(at(sorted, 0.99)), round(at(sorted, 1.0)));
    }

    private static double at(List<Double> sorted, double quantile) {
        return sorted.get((int) Math.max(0, Math.ceil(sorted.size() * quantile) - 1));
    }

    private static String round(double millis) {
        return String.format("%.1f", millis);
    }

    private static double millisSince(long nanos) {
        return (System.nanoTime() - nanos) / 1e6;
    }

    /** 수신 저장(센서 묶음 1행과 심박 3행)을 초당 약 16번, 참가 기록 잠금을 0.5초마다 한다. 밀리면 원래 시작했어야 할 때부터 잰다. */
    private final class Load implements AutoCloseable {

        private final String label;
        private final List<Double> ingestMillis = new ArrayList<>();
        private final List<Double> participationMillis = new ArrayList<>();
        private final AtomicBoolean running = new AtomicBoolean(true);
        private final TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        private final CompletableFuture<Void> ingest =
                CompletableFuture.runAsync(() -> repeat(INGEST_PERIOD_NANOS, ingestMillis, this::ingestOnce));
        private final CompletableFuture<Void> participation = CompletableFuture.runAsync(
                () -> repeat(TimeUnit.MILLISECONDS.toNanos(500), participationMillis, this::lockParticipationOnce));

        private Load(String label) {
            this.label = label;
        }

        private void repeat(long periodNanos, List<Double> latencies, Runnable work) {
            long due = System.nanoTime();
            while (running.get()) {
                long wait = due - System.nanoTime();
                if (wait > 0) {
                    LockSupport.parkNanos(wait);
                    continue;
                }
                work.run();
                latencies.add(millisSince(due));
                due += periodNanos;
            }
        }

        private void ingestOnce() {
            long k = System.nanoTime();
            long memberId = memberIds.get((int) (k % WATCHES));
            transaction.executeWithoutResult(status -> {
                jdbc.update(SENSOR_INSERT + " SELECT t, t, CONCAT('L', LPAD(k, 25, '0')), ?, 'hr',"
                        + SENSOR_VALUES + " FROM (SELECT ? AS k, NOW(6) AS t) s", memberId, k);
                for (int i = 0; i < 3; i++) {
                    jdbc.update("INSERT INTO heart_rate_event (created_at, updated_at, member_id, heart_rate,"
                            + " measured_at, status) VALUES (NOW(6), NOW(6), ?, 72, NOW(6), 'NORMAL')", memberId);
                }
            });
        }

        /** 참가 기록을 고치는 관리자 API처럼 한 행을 쓰기 잠금한다. 새 등록(INSERT)은 교착이 날 수 있어 재지 않는다(LLD-0229 8절). */
        private void lockParticipationOnce() {
            transaction.executeWithoutResult(status -> jdbc.queryForList(
                    "SELECT study_participation_id FROM study_participation"
                            + " WHERE study_participation_id = ? FOR UPDATE",
                    Long.class, participationId));
        }

        /** 저장이 한 번이라도 실패했으면 여기서 예외가 난다. */
        @Override
        public void close() throws Exception {
            running.set(false);
            ingest.get(1, TimeUnit.MINUTES);
            participation.get(1, TimeUnit.MINUTES);
            logPercentiles(label + " 수신 저장", ingestMillis);
            logPercentiles(label + " 참가 기록 잠금", participationMillis);
        }
    }

    /** 조각 트랜잭션마다 시작부터 커밋까지 시간을 잰다. */
    private final class TimedTransactions implements PlatformTransactionManager {

        private long startedAt;

        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            startedAt = System.nanoTime();
            return transactionManager.getTransaction(definition);
        }

        @Override
        public void commit(TransactionStatus status) {
            transactionManager.commit(status);
            chunkMillis.add(millisSince(startedAt));
        }

        @Override
        public void rollback(TransactionStatus status) {
            transactionManager.rollback(status);
        }
    }
}

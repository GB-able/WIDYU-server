package com.widyu.decision.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.widyu.decision.application.DecisionRecordPersistenceService;
import com.widyu.decision.application.FallAssessmentClient;
import com.widyu.decision.application.FallAssessmentService;
import com.widyu.decision.repository.FallImpactRepository;
import com.widyu.device.repository.DeviceEventRepository;
import com.widyu.fcm.application.FcmTransport;
import com.widyu.global.infrastructure.s3.S3Service;
import com.widyu.global.properties.SensorProperties;
import com.widyu.heart.repository.HeartRateEventRepository;
import com.widyu.incident.application.IncidentService;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.member.repository.MemberRepository;
import com.widyu.sensor.SensorBatch;
import com.widyu.sensor.application.SensorRawReader;
import com.widyu.sensor.dto.request.SensorBatchRequest;
import com.widyu.sensor.repository.SensorBatchRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * 같은 충격을 담은 서로 다른 {@code batch_id} 묶음(WS와 REST 동시 재전송, 재전송 계보)이 동시에 저장될 때 넘어짐 충격 사건이 하나만
 * 생기고 교착이 없는지 실제 MySQL에서 확인한다(LLD-0221 5.2). 회원 행 잠금으로 줄 세우는지는 H2로 보이지 않는다.
 *
 * <p>실행: {@code FALL_MYSQL_URL=jdbc:mysql://127.0.0.1:<port>/fall_race_<name> DB_USERNAME=root DB_PASSWORD=
 * ./gradlew :backend:widyu-api:test --tests 'com.widyu.decision.integration.FallImpactConcurrentDetectMySqlTest'}
 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.MySQLDialect",
        "spring.jpa.hibernate.ddl-auto=create",
        "logging.level.org.hibernate.SQL=warn",
        "logging.level.org.hibernate.type=warn",
        "logging.level.org.hibernate.orm.jdbc.bind=warn",
        "firebase.config-path=/dev/null",
        "s3.credentials.access-key=test",
        "s3.credentials.secret-key=test",
        "s3.region.statics=ap-northeast-2",
        "s3.bucket-name=test-bucket",
        "coolsms.api-key=test",
        "coolsms.api-secret=test",
        "coolsms.api-url=https://api.coolsms.co.kr",
        "coolsms.from-phone-number=01000000000",
        "coolsms.verification-code-length=6",
        "coolsms.verification-code-ttl=300",
        "coolsms.message-template=인증번호: {code}"
})
@EnabledIfEnvironmentVariable(named = "FALL_MYSQL_URL", matches = ".+")
@Tag("fall-mysql")
@DisplayName("넘어짐 충격 사건 동시 묶기 MySQL 재현")
class FallImpactConcurrentDetectMySqlTest {

    private static final long T0 = 1_765_500_000_000L;
    private static final long SAMPLE_MS = 20L;
    private static final int THREADS = 4;
    private static final int ROUNDS = 30;

    @MockBean private FcmTransport transport;
    @MockBean private S3Service s3Service;
    @MockBean private S3Client s3Client;
    @MockBean private net.bramp.ffmpeg.FFmpeg ffmpeg;
    @MockBean private net.bramp.ffmpeg.FFprobe ffprobe;

    @Autowired private FallImpactRepository fallImpactRepository;
    @Autowired private SensorBatchRepository sensorBatchRepository;
    @Autowired private MemberRepository memberRepository;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = System.getenv("FALL_MYSQL_URL");
        if (url == null || !url.matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/fall_race_[a-zA-Z0-9_]+")) {
            throw new IllegalArgumentException("루프백의 일회용 fall_race_ 데이터베이스만 허용합니다.");
        }
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> envOr("DB_USERNAME", "root"));
        registry.add("spring.datasource.password", () -> envOr("DB_PASSWORD", ""));
    }

    @Test
    @DisplayName("같은 충격을 담은 서로 다른 batch_id 묶음 4개가 동시에 오면 회차마다 사건이 하나이고 교착이 없다")
    void 같은_충격의_묶음_4개가_동시에_오면_사건이_하나다() throws Exception {
        // given
        Long memberId = new TransactionTemplate(transactionManager).execute(status -> memberRepository.save(
                Member.createMember(MemberType.SENIOR, "시니어", "01012641264")).getId());
        Member member = memberRepository.findById(memberId).orElseThrow();
        FallAssessmentService service = service();
        long deadlocksBefore = deadlocks();

        // when: 회차마다 새 충격 초(앞 회차와 120초 떨어짐)를 4개 스레드가 장벽에서 함께 출발해 묶는다
        for (int round = 0; round < ROUNDS; round++) {
            long impactMs = T0 + round * 120_000L;
            detectAtOnce(service, member, impactMs, round);
        }

        // then
        long deadlocks = deadlocks() - deadlocksBefore;
        Integer impacts = jdbc.queryForObject("SELECT COUNT(*) FROM fall_impact WHERE member_id = ?",
                Integer.class, memberId);
        System.out.printf("[fall-mysql] rounds=%d threads=%d deadlocks=%d impacts=%d%n",
                ROUNDS, THREADS, deadlocks, impacts);
        assertThat(deadlocks).isZero();
        assertThat(impacts).isEqualTo(ROUNDS);
    }

    private void detectAtOnce(FallAssessmentService service, Member member, long impactMs, int round) throws Exception {
        List<SensorBatch> batches = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            batches.add(sensorBatchRepository.save(batch(member, "fall-%02d-%d".formatted(round, i), impactMs)));
        }
        ExecutorService executor = Executors.newFixedThreadPool(THREADS);
        try {
            CyclicBarrier barrier = new CyclicBarrier(THREADS);
            List<Future<?>> futures = new ArrayList<>();
            for (SensorBatch batch : batches) {
                futures.add(executor.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    service.detect(batch, SensorBatchRequest.Clock.of("b1", "cm-1", "0", T0, 1.0), acc(impactMs));
                    return null;
                }));
            }
            for (Future<?> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    private FallAssessmentService service() {
        SensorProperties.Config config = new SensorProperties.Config(
                "continuous", 50, 1, 1.8, 2, 10, 1, 5, 60, 60, 60, "product", true, 10);
        // 늦음 기준을 크게 둬 과거 시각 충격도 대기 사건으로 연다.
        SensorProperties properties = new SensorProperties(32_768, config, null,
                new SensorProperties.FallAi(true, "", "/api/fall", 300, 15, 60, Integer.MAX_VALUE, "s", "v"),
                null, null, null, null);
        return new FallAssessmentService(properties, sensorBatchRepository, mock(HeartRateEventRepository.class),
                mock(DeviceEventRepository.class), fallImpactRepository, memberRepository,
                mock(FallAssessmentClient.class), mock(DecisionRecordPersistenceService.class),
                mock(IncidentService.class), mock(SensorRawReader.class), new ObjectMapper(), transactionManager,
                new SimpleMeterRegistry());
    }

    private long deadlocks() {
        return jdbc.queryForObject(
                "SELECT `count` FROM information_schema.INNODB_METRICS WHERE name = 'lock_deadlocks'", Long.class);
    }

    private static SensorBatch batch(Member member, String batchId, long impactMs) {
        return SensorBatch.builder()
                .batchId(batchId).member(member).stream("imu_watch").source("watch")
                .deviceId("watch-1").sessionId("s-1").seq(1L).bootId("b1").clockMappingId("cm-1")
                .anchorElapsedNs(0L).anchorEpochMs(T0).uncertaintyMs(1.0)
                .measuredAtStartMs(impactMs - SAMPLE_MS).measuredAtEndMs(impactMs + SAMPLE_MS)
                .serverReceivedAtMs(impactMs).acceptedAtMs(impactMs).persistedAtMs(impactMs)
                .modelAvailableAtServerMs(impactMs)
                .onBody(true).qualityStatus("OK").gyroBackfill(false).isResend(false)
                .configMismatch(false).s3Key("sensor/" + batchId + ".json").byteSize(256)
                .payloadSha256("b".repeat(64))
                .build();
    }

    private static SensorBatchRequest.Axis acc(long impactMs) {
        return new SensorBatchRequest.Axis(50.0, 3, String.valueOf((impactMs - SAMPLE_MS - T0) * 1_000_000L),
                List.of(SAMPLE_MS * 1_000_000L, SAMPLE_MS * 1_000_000L),
                List.of(List.of(0, 0, 1000), List.of(2500, 0, 0), List.of(0, 0, 1000)), null, null, null, null);
    }

    private static String envOr(String name, String fallback) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        return value;
    }
}

package com.widyu.retention.repository;

import static com.widyu.retention.repository.RetentionFixture.activeParticipation;
import static com.widyu.retention.repository.RetentionFixture.deletionProcessedParticipation;
import static com.widyu.retention.repository.RetentionFixture.endedParticipation;
import static com.widyu.retention.repository.RetentionFixture.heartRate;
import static com.widyu.retention.repository.RetentionFixture.senior;
import static org.assertj.core.api.Assertions.assertThat;

import com.widyu.global.config.JpaAuditingConfig;
import com.widyu.member.Member;
import com.widyu.retention.application.RetentionTarget;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 참여 종료일 기준(LLD-0226 4.3)이 실제 MySQL 8에서도 H2와 같은 건수를 내고, 대상 건수 조회가 PK 범위로 읽히는지
 * 확인한다(인수조건 12번). 실행 방법과 환경변수는 {@link RetentionOutboxExemptMySqlTest}와 같다.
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
@EnabledIfEnvironmentVariable(named = "RETENTION_MYSQL_URL", matches = ".+")
@Tag("retention-mysql")
@DisplayName("참여 종료일 기준 MySQL 확인")
class RetentionParticipantEndMySqlTest {

    private static final Logger log = LoggerFactory.getLogger(RetentionParticipantEndMySqlTest.class);
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 11, 12, 3, 30);
    private static final RetentionTarget TARGET = RetentionTarget.HEART_RATE_EVENT;

    @Autowired private RetentionPurgeRepository retentionPurgeRepository;
    @Autowired private TestEntityManager entityManager;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private NamedParameterJdbcTemplate namedJdbc;
    @Autowired private PlatformTransactionManager transactionManager;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = System.getenv("RETENTION_MYSQL_URL");
        if (url == null || !url.matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/retention_[a-zA-Z0-9_]+(\\?.*)?")) {
            throw new IllegalArgumentException("루프백의 일회용 retention_ 데이터베이스만 허용합니다.");
        }
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> envOr("DB_USERNAME", "root"));
        registry.add("spring.datasource.password", () -> envOr("DB_PASSWORD", ""));
    }

    @Test
    @DisplayName("H2 테스트와 같은 자료를 MySQL에서 세면 종료일 경계와 참여 기록이 여럿인 회원을 같은 건수로 센다")
    void H2_테스트와_같은_자료를_MySQL에서_세면_같은_건수를_반환한다() {
        // given: RetentionPurgeRepositoryTest의 인수조건 7, 8번 자료를 한 표에 함께 넣는다
        LocalDateTime expired = TARGET.cutoff(NOW).minusDays(1);
        LocalDate keepEndedFrom = RetentionTarget.keepEndedFrom(NOW);
        LocalDate longAgo = keepEndedFrom.minusMonths(2);
        Member lastDay = persistSenior("01011150001");
        Member dayAfter = persistSenior("01011150002");
        Member rejoined = persistSenior("01011150003");
        Member endedTwice = persistSenior("01011150004");
        Member endedAndProcessed = persistSenior("01011150005");
        entityManager.persist(endedParticipation(lastDay, "part-0401", keepEndedFrom));
        entityManager.persist(endedParticipation(dayAfter, "part-0402", keepEndedFrom.minusDays(1)));
        entityManager.persist(endedParticipation(rejoined, "part-0403", longAgo));
        entityManager.persist(activeParticipation(rejoined, "part-0404"));
        entityManager.persist(endedParticipation(endedTwice, "part-0405", longAgo));
        entityManager.persist(endedParticipation(endedTwice, "part-0406", keepEndedFrom.plusMonths(2)));
        entityManager.persist(endedParticipation(endedAndProcessed, "part-0407", longAgo));
        entityManager.persist(deletionProcessedParticipation(endedAndProcessed, "part-0408"));
        // 남는 회원: lastDay, rejoined, endedTwice / 대상: dayAfter, endedAndProcessed
        List<Member> members = List.of(lastDay, dayAfter, rejoined, endedTwice, endedAndProcessed);
        for (int i = 0; i < members.size(); i++) {
            LocalDateTime createdAt = expired.plusSeconds(i);
            entityManager.persistAndFlush(heartRate(members.get(i), createdAt));
        }
        jdbcTemplate.update("UPDATE heart_rate_event SET created_at = measured_at");

        // when
        LocalDateTime cutoff = TARGET.cutoff(NOW);
        long bound = retentionPurgeRepository.findBoundary(TARGET, cutoff);
        long targets = retentionPurgeRepository.countTargets(TARGET, bound, cutoff, NOW);
        long exempt = retentionPurgeRepository.countExempt(TARGET, bound, cutoff, NOW);

        // then
        assertThat(targets).isEqualTo(2);
        assertThat(exempt).isEqualTo(3);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @DisplayName("수천 건을 넣고 통계를 갱신한 뒤 대상 건수 조회 계획을 보면 심박을 PK 범위로 읽고 건수가 직접 센 값과 같다")
    void 수천_건에서_대상_건수_조회는_심박을_PK_범위로_읽는다() {
        // given: ANALYZE TABLE이 암묵 커밋하므로 테스트 트랜잭션 없이 넣고 끝에 지운다
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        try {
            Expected expected = transaction.execute(status -> seedHeartRates());
            jdbcTemplate.execute("ANALYZE TABLE heart_rate_event, study_participation, member");
            LocalDateTime cutoff = TARGET.cutoff(NOW);
            long bound = retentionPurgeRepository.findBoundary(TARGET, cutoff);

            // when
            long targets = retentionPurgeRepository.countTargets(TARGET, bound, cutoff, NOW);
            long exempt = retentionPurgeRepository.countExempt(TARGET, bound, cutoff, NOW);
            List<Map<String, Object>> plan = namedJdbc.queryForList(
                    "EXPLAIN SELECT COUNT(*) FROM " + TARGET.table() + " WHERE " + TARGET.targetCondition(),
                    RetentionPurgeRepository.params(bound, cutoff, NOW));
            long total = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM heart_rate_event", Long.class);

            // then
            plan.forEach(row -> log.info("[RETENTION-MYSQL] plan id={} select_type={} table={} type={} key={}"
                            + " rows={} filtered={} extra={}", row.get("id"), row.get("select_type"),
                    row.get("table"), row.get("type"), row.get("key"), row.get("rows"), row.get("filtered"),
                    row.get("Extra")));
            log.info("[RETENTION-MYSQL] total={} bound={} keepEndedFrom={} targets={} exempt={}", total, bound,
                    RetentionTarget.keepEndedFrom(NOW), targets, exempt);
            assertThat(targets).isEqualTo(expected.targets());
            assertThat(exempt).isEqualTo(expected.exempt());
            Map<String, Object> heartRow = plan.stream()
                    .filter(row -> "heart_rate_event".equals(row.get("table")))
                    .findFirst().orElseThrow();
            assertThat(heartRow.get("key")).isEqualTo("PRIMARY");
            assertThat(heartRow.get("type")).isEqualTo("range");
        } finally {
            for (String table : List.of("heart_rate_event", "study_participation", "member")) {
                jdbcTemplate.update("DELETE FROM " + table);
            }
        }
    }

    /**
     * 어르신 20명과 심박 6,000건. 행마다 1시간씩 늘려 250일에 걸친다. 참여 기록은 0번 진행 중, 1번 1년 안 종료,
     * 2번 1년 지난 종료, 3번 1년 지난 종료와 진행 중, 4번 삭제 처리 마침, 5번 1년 지난 종료와 1년 안 종료,
     * 6번 종료일이 보관 기준일 당일, 7번 그 하루 앞이다. 나머지는 참여 기록이 없다.
     */
    private Expected seedHeartRates() {
        LocalDate keepEndedFrom = RetentionTarget.keepEndedFrom(NOW);
        LocalDate longAgo = keepEndedFrom.minusMonths(3);
        LocalDate recently = keepEndedFrom.plusMonths(3);
        List<Member> seniors = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            seniors.add(entityManager.persist(senior(String.format("0104000%04d", i))));
        }
        entityManager.persist(activeParticipation(seniors.get(0), "part-seed-0"));
        entityManager.persist(endedParticipation(seniors.get(1), "part-seed-1", recently));
        entityManager.persist(endedParticipation(seniors.get(2), "part-seed-2", longAgo));
        entityManager.persist(endedParticipation(seniors.get(3), "part-seed-3a", longAgo));
        entityManager.persist(activeParticipation(seniors.get(3), "part-seed-3b"));
        entityManager.persist(deletionProcessedParticipation(seniors.get(4), "part-seed-4"));
        entityManager.persist(endedParticipation(seniors.get(5), "part-seed-5a", longAgo));
        entityManager.persist(endedParticipation(seniors.get(5), "part-seed-5b", recently));
        entityManager.persist(endedParticipation(seniors.get(6), "part-seed-6", keepEndedFrom));
        entityManager.persist(endedParticipation(seniors.get(7), "part-seed-7", keepEndedFrom.minusDays(1)));
        entityManager.flush();
        Set<Integer> kept = Set.of(0, 1, 3, 5, 6);

        LocalDateTime start = NOW.minusDays(250);
        LocalDateTime cutoff = TARGET.cutoff(NOW);
        List<Object[]> rows = new ArrayList<>();
        long targets = 0;
        long exempt = 0;
        for (int i = 0; i < 6000; i++) {
            int seniorIndex = i % 20;
            LocalDateTime createdAt = start.plusHours(i);
            rows.add(new Object[] {Timestamp.valueOf(createdAt), seniors.get(seniorIndex).getId(),
                    Timestamp.valueOf(createdAt)});
            if (!createdAt.isBefore(cutoff)) {
                continue;
            }
            if (kept.contains(seniorIndex)) {
                exempt++;
            } else {
                targets++;
            }
        }
        jdbcTemplate.batchUpdate("INSERT INTO heart_rate_event (created_at, updated_at, member_id, heart_rate,"
                + " measured_at, status) VALUES (?, NOW(6), ?, 72, ?, 'NORMAL')", rows);
        return new Expected(targets, exempt);
    }

    private Member persistSenior(String phoneNumber) {
        return entityManager.persist(senior(phoneNumber));
    }

    private static String envOr(String name, String fallback) {
        String value = System.getenv(name);
        if (value == null) {
            return fallback;
        }
        return value;
    }

    private record Expected(long targets, long exempt) {
    }
}

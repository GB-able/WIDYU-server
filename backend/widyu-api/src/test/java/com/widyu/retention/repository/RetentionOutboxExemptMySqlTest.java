package com.widyu.retention.repository;

import static com.widyu.retention.repository.RetentionFixture.activeParticipation;
import static com.widyu.retention.repository.RetentionFixture.deletionProcessedParticipation;
import static com.widyu.retention.repository.RetentionFixture.fcmToken;
import static com.widyu.retention.repository.RetentionFixture.guardian;
import static com.widyu.retention.repository.RetentionFixture.senior;
import static com.widyu.retention.repository.RetentionFixture.typedOutbox;
import static org.assertj.core.api.Assertions.assertThat;

import com.widyu.fcm.FcmOutbox;
import com.widyu.fcm.MemberFcmToken;
import com.widyu.fcm.NotificationType;
import com.widyu.global.config.JpaAuditingConfig;
import com.widyu.member.Member;
import com.widyu.retention.application.RetentionTarget;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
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
 * 발송 대기의 실증 참가자 제외 조건(LLD-0224)이 실제 MySQL 8에서도 H2와 같은 건수를 내고, 대상 건수 조회가
 * PK 범위로 읽히는지 확인한다(인수조건 10번).
 *
 * <p>실행: {@code RETENTION_MYSQL_URL=jdbc:mysql://127.0.0.1:<port>/retention_<name> DB_USERNAME=root DB_PASSWORD=
 * ./gradlew :backend:widyu-api:test --tests 'com.widyu.retention.repository.RetentionOutboxExemptMySqlTest'}.
 * {@code ddl-auto=create}라 일회용 DB만 지정한다.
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
@DisplayName("발송 대기 참가자 제외 조건 MySQL 확인")
class RetentionOutboxExemptMySqlTest {

    private static final Logger log = LoggerFactory.getLogger(RetentionOutboxExemptMySqlTest.class);
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 11, 12, 3, 30);
    private static final RetentionTarget TARGET = RetentionTarget.FCM_OUTBOX;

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
    @DisplayName("H2 테스트와 같은 자료를 MySQL에서 세면 참가자 긴급 알림만 제외로 세고 나머지는 대상으로 센다")
    void H2_테스트와_같은_자료를_MySQL에서_세면_같은_건수를_반환한다() {
        // given: RetentionPurgeRepositoryTest의 인수조건 1~4번 자료를 한 표에 함께 넣는다
        LocalDateTime expired = TARGET.cutoff(NOW).minusDays(1);
        Member participant = entityManager.persist(senior("01011130001"));
        Member processed = entityManager.persist(senior("01011130002"));
        Member guardian = entityManager.persist(guardian("01011130003"));
        entityManager.persist(activeParticipation(participant, "part-0201"));
        entityManager.persist(deletionProcessedParticipation(processed, "part-0202"));
        MemberFcmToken seniorToken = entityManager.persist(fcmToken(participant, "token-mysql-senior"));
        MemberFcmToken guardianToken = entityManager.persist(fcmToken(guardian, "token-mysql-guardian"));
        // 1, 2번: 제외 3건
        persist(seniorToken, NotificationType.SAFETY_SELF_CHECK, null, expired);
        persist(guardianToken, NotificationType.HEART_RATE_EMERGENCY, participant.getId(), expired.plusSeconds(1));
        persist(guardianToken, NotificationType.SELF_HELP_REQUESTED, participant.getId(), expired.plusSeconds(2));
        // 3번: 도착을 재지 않는 종류, 종류가 빈 행, 관련 회원이 빈 보호자 행은 대상 3건
        persist(guardianToken, NotificationType.MEDICATION_PROOF_MISSING, participant.getId(), expired.plusSeconds(3));
        persist(seniorToken, null, null, expired.plusSeconds(4));
        persist(guardianToken, NotificationType.HEART_RATE_EMERGENCY, null, expired.plusSeconds(5));
        // 4번: 삭제 처리를 마친 참가자는 대상 1건
        persist(guardianToken, NotificationType.HEART_RATE_EMERGENCY, processed.getId(), expired.plusSeconds(6));

        // when
        LocalDateTime cutoff = TARGET.cutoff(NOW);
        long bound = retentionPurgeRepository.findBoundary(TARGET, cutoff);
        long targets = retentionPurgeRepository.countTargets(TARGET, bound, cutoff, NOW);
        long exempt = retentionPurgeRepository.countExempt(TARGET, bound, cutoff, NOW);

        // then
        assertThat(targets).isEqualTo(4);
        assertThat(exempt).isEqualTo(3);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @DisplayName("수천 건을 넣고 통계를 갱신한 뒤 대상 건수 조회 계획을 보면 발송 대기를 PK 범위로 읽고 건수가 직접 센 값과 같다")
    void 수천_건에서_대상_건수_조회는_발송_대기를_PK_범위로_읽는다() {
        // given: ANALYZE TABLE이 암묵 커밋하므로 테스트 트랜잭션 없이 넣고 끝에 지운다
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        try {
            Expected expected = transaction.execute(status -> seedOutbox());
            jdbcTemplate.execute("ANALYZE TABLE fcm_outbox, study_participation, member_fcm_token, member");
            LocalDateTime cutoff = TARGET.cutoff(NOW);
            long bound = retentionPurgeRepository.findBoundary(TARGET, cutoff);
            MapSqlParameterSource params = new MapSqlParameterSource()
                    .addValue("bound", bound).addValue("cutoff", cutoff).addValue("now", NOW);

            // when
            long targets = retentionPurgeRepository.countTargets(TARGET, bound, cutoff, NOW);
            long exempt = retentionPurgeRepository.countExempt(TARGET, bound, cutoff, NOW);
            List<Map<String, Object>> plan = namedJdbc.queryForList(
                    "EXPLAIN SELECT COUNT(*) FROM " + TARGET.table() + " WHERE " + TARGET.targetCondition(), params);
            long total = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM fcm_outbox", Long.class);

            // then
            plan.forEach(row -> log.info("[RETENTION-MYSQL] plan id={} select_type={} table={} type={} key={}"
                            + " rows={} filtered={} extra={}", row.get("id"), row.get("select_type"),
                    row.get("table"), row.get("type"), row.get("key"), row.get("rows"), row.get("filtered"),
                    row.get("Extra")));
            log.info("[RETENTION-MYSQL] total={} bound={} targets={} exempt={}", total, bound, targets, exempt);
            assertThat(targets).isEqualTo(expected.targets());
            assertThat(exempt).isEqualTo(expected.exempt());
            Map<String, Object> outboxRow = plan.stream()
                    .filter(row -> "fcm_outbox".equals(row.get("table")))
                    .findFirst().orElseThrow();
            assertThat(outboxRow.get("key")).isEqualTo("PRIMARY");
            assertThat(outboxRow.get("type")).isEqualTo("range");
        } finally {
            for (String table : List.of("fcm_outbox", "member_fcm_token", "study_participation", "member")) {
                jdbcTemplate.update("DELETE FROM " + table);
            }
        }
    }

    /**
     * 어르신 20명(참가자 3, 삭제 처리 마친 참가자 1)과 보호자 20명, 발송 행 6,000건. 행마다 1시간씩 늘려 250일에 걸치고
     * 종류, 상태, 관련 회원을 섞는다. 기대 건수는 넣으면서 조건을 그대로 따라 센다.
     */
    private Expected seedOutbox() {
        List<Member> seniors = new ArrayList<>();
        List<MemberFcmToken> guardianTokens = new ArrayList<>();
        List<MemberFcmToken> seniorTokens = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            Member senior = entityManager.persist(senior(String.format("0102000%04d", i)));
            Member guardian = entityManager.persist(guardian(String.format("0103000%04d", i)));
            seniors.add(senior);
            seniorTokens.add(entityManager.persist(fcmToken(senior, "token-seed-s" + i)));
            guardianTokens.add(entityManager.persist(fcmToken(guardian, "token-seed-g" + i)));
        }
        for (int i = 0; i < 3; i++) {
            entityManager.persist(activeParticipation(seniors.get(i), "part-seed-" + i));
        }
        entityManager.persist(deletionProcessedParticipation(seniors.get(3), "part-seed-3"));
        entityManager.flush();

        NotificationType[] types = {NotificationType.HEART_RATE_EMERGENCY, NotificationType.SELF_HELP_REQUESTED,
                NotificationType.SAFETY_SELF_CHECK, NotificationType.MEDICATION_PROOF_MISSING,
                NotificationType.ALBUM_CREATED, null};
        FcmOutbox.State[] states = {FcmOutbox.State.SENT, FcmOutbox.State.SENT, FcmOutbox.State.EXPIRED,
                FcmOutbox.State.EXHAUSTED, FcmOutbox.State.CANCELLED, FcmOutbox.State.PENDING};
        LocalDateTime start = NOW.minusDays(250);
        LocalDateTime cutoff = TARGET.cutoff(NOW);
        List<Object[]> rows = new ArrayList<>();
        long targets = 0;
        long exempt = 0;
        for (int i = 0; i < 6000; i++) {
            int seniorIndex = i % 20;
            NotificationType type = types[i % types.length];
            FcmOutbox.State state = states[(i / types.length) % states.length];
            MemberFcmToken token = guardianTokens.get(seniorIndex);
            Long related = seniors.get(seniorIndex).getId();
            if (type == NotificationType.SAFETY_SELF_CHECK) {
                token = seniorTokens.get(seniorIndex);
                related = null;
            }
            if (i % 7 == 0) {
                related = null;
            }
            LocalDateTime createdAt = start.plusHours(i);
            rows.add(new Object[] {Timestamp.valueOf(createdAt), token.getMember().getId(), token.getId(), related,
                    nameOf(type), state.name()});
            boolean expiredFinished = createdAt.isBefore(cutoff) && state != FcmOutbox.State.PENDING;
            if (!expiredFinished) {
                continue;
            }
            // 본인확인은 받는 사람이 어르신이고, 보호자 알림은 관련 회원이 있어야 참가자 것으로 본다
            boolean aboutSenior = type == NotificationType.SAFETY_SELF_CHECK || related != null;
            boolean participantAlert = type != null && type.tracksDeviceReceipt() && seniorIndex < 3 && aboutSenior;
            if (participantAlert) {
                exempt++;
            } else {
                targets++;
            }
        }
        jdbcTemplate.batchUpdate("INSERT INTO fcm_outbox (created_at, updated_at, recipient_member_id,"
                + " member_fcm_token_id, related_member_id, notification_type, state, fcm_category, emergency,"
                + " attempts, fence, available_at, expires_at)"
                + " VALUES (?, NOW(6), ?, ?, ?, ?, ?, 'HEART_MESSAGE', 0, 0, 0, NOW(6), NOW(6))", rows);
        return new Expected(targets, exempt);
    }

    private static String nameOf(NotificationType type) {
        if (type == null) {
            return null;
        }
        return type.name();
    }

    private void persist(MemberFcmToken token, NotificationType type, Long relatedMemberId, LocalDateTime createdAt) {
        FcmOutbox row = typedOutbox(token, type, relatedMemberId, FcmOutbox.State.SENT);
        entityManager.persistAndFlush(row);
        jdbcTemplate.update("UPDATE fcm_outbox SET created_at = ? WHERE id = ?", createdAt, row.getId());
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

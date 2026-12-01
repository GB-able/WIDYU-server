package com.widyu.retention.repository;

import static com.widyu.retention.repository.RetentionFixture.accessLog;
import static com.widyu.retention.repository.RetentionFixture.activeParticipation;
import static com.widyu.retention.repository.RetentionFixture.deletionProcessedParticipation;
import static com.widyu.retention.repository.RetentionFixture.fcmToken;
import static com.widyu.retention.repository.RetentionFixture.followupAnswer;
import static com.widyu.retention.repository.RetentionFixture.followupCard;
import static com.widyu.retention.repository.RetentionFixture.guardianResponse;
import static com.widyu.retention.repository.RetentionFixture.heartRate;
import static com.widyu.retention.repository.RetentionFixture.incident;
import static com.widyu.retention.repository.RetentionFixture.labelAnnotation;
import static com.widyu.retention.repository.RetentionFixture.locationFix;
import static com.widyu.retention.repository.RetentionFixture.notification;
import static com.widyu.retention.repository.RetentionFixture.outbox;
import static com.widyu.retention.repository.RetentionFixture.outboxFor;
import static com.widyu.retention.repository.RetentionFixture.responseAttempt;
import static com.widyu.retention.repository.RetentionFixture.senior;
import static com.widyu.retention.repository.RetentionFixture.sensorBatch;
import static org.assertj.core.api.Assertions.assertThat;

import com.widyu.fcm.FcmNotification;
import com.widyu.fcm.FcmOutbox;
import com.widyu.followup.FollowupCard;
import com.widyu.fcm.MemberFcmToken;
import com.widyu.global.config.JpaAuditingConfig;
import com.widyu.incident.Incident;
import com.widyu.incident.IncidentLabel;
import com.widyu.member.Member;
import com.widyu.retention.application.RetentionTarget;
import com.widyu.retention.repository.RetentionPurgeRepository.TargetObject;
import java.time.LocalDateTime;
import java.util.List;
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
@Import({JpaAuditingConfig.class, RetentionPurgeRepository.class})
@DisplayName("보관 기간 경과 건수 조회와 삭제 테스트")
class RetentionPurgeRepositoryTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 11, 12, 3, 30);

    @Autowired private RetentionPurgeRepository retentionPurgeRepository;
    @Autowired private TestEntityManager entityManager;
    @Autowired private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("모든 대상 테이블의 조회 문장이 빈 테이블에서 0건을 반환한다")
    void 모든_대상_테이블의_조회_문장이_빈_테이블에서_0건을_반환한다() {
        for (RetentionTarget target : RetentionTarget.values()) {
            // given
            LocalDateTime cutoff = target.cutoff(NOW);

            // when
            long bound = retentionPurgeRepository.findBoundary(target, cutoff);
            long targets = retentionPurgeRepository.countTargets(target, bound, cutoff, NOW);
            long exempt = retentionPurgeRepository.countExempt(target, bound, cutoff, NOW);

            // then
            assertThat(targets).as(target.table()).isZero();
            assertThat(exempt).as(target.table()).isZero();
        }
    }

    @Test
    @DisplayName("기준 시각이 컷오프보다 앞선 행만 세고 컷오프와 같은 행은 세지 않는다")
    void 기준_시각이_컷오프보다_앞선_행만_세고_컷오프와_같은_행은_세지_않는다() {
        // given
        RetentionTarget target = RetentionTarget.HEART_RATE_EVENT;
        LocalDateTime cutoff = target.cutoff(NOW);
        Member member = entityManager.persist(senior("01011110001"));
        persistHeartRate(member, cutoff.minusDays(3));
        persistHeartRate(member, cutoff.minusSeconds(1));
        persistHeartRate(member, cutoff);
        persistHeartRate(member, cutoff.plusDays(1));

        // when
        long count = countTargets(target);

        // then
        assertThat(count).isEqualTo(2);
    }

    @Test
    @DisplayName("삭제 처리를 마치지 않은 실증 참가자의 행은 대상에서 빠지고 제외 건수로 센다")
    void 삭제_처리를_마치지_않은_실증_참가자의_행은_대상에서_빠지고_제외_건수로_센다() {
        // given
        RetentionTarget target = RetentionTarget.HEART_RATE_EVENT;
        LocalDateTime expired = target.cutoff(NOW).minusDays(1);
        Member participant = entityManager.persist(senior("01011110002"));
        Member processed = entityManager.persist(senior("01011110003"));
        Member ordinary = entityManager.persist(senior("01011110004"));
        entityManager.persist(activeParticipation(participant, "part-0001"));
        entityManager.persist(deletionProcessedParticipation(processed, "part-0002"));
        persistHeartRate(participant, expired);
        persistHeartRate(processed, expired.plusSeconds(1));
        persistHeartRate(ordinary, expired.plusSeconds(2));

        // when
        LocalDateTime cutoff = target.cutoff(NOW);
        long bound = retentionPurgeRepository.findBoundary(target, cutoff);
        long targets = retentionPurgeRepository.countTargets(target, bound, cutoff, NOW);
        long exempt = retentionPurgeRepository.countExempt(target, bound, cutoff, NOW);

        // then
        assertThat(targets).isEqualTo(2);
        assertThat(exempt).isEqualTo(1);
    }

    @Test
    @DisplayName("위급 사유로 보낸 위치는 기간이 지나도 세지 않는다")
    void 위급_사유로_보낸_위치는_기간이_지나도_세지_않는다() {
        // given
        RetentionTarget target = RetentionTarget.LOCATION_FIX;
        LocalDateTime expired = target.cutoff(NOW).minusDays(1);
        persistWithCreatedAt(locationFix(10L, 1, "move"), "location_fix", "location_fix_id", expired);
        persistWithCreatedAt(locationFix(10L, 2, "incident"), "location_fix", "location_fix_id", expired);
        persistWithCreatedAt(locationFix(10L, 3, "keepalive"), "location_fix", "location_fix_id", expired);

        // when
        long count = countTargets(target);

        // then
        assertThat(count).isEqualTo(2);
    }

    @Test
    @DisplayName("알림센터 항목은 만료 시각이 지난 행만 세고 만료 시각이 없는 옛 행은 세지 않는다")
    void 알림센터_항목은_만료_시각이_지난_행만_세고_만료_시각이_없는_옛_행은_세지_않는다() {
        // given
        RetentionTarget target = RetentionTarget.FCM_NOTIFICATION;
        LocalDateTime created = NOW.minusDays(100);
        persistWithCreatedAt(notification("evt-1", created.plusDays(90)), "fcm_notification", "id", created);
        persistWithCreatedAt(notification("evt-2", created.plusDays(180)), "fcm_notification", "id", created);
        persistWithCreatedAt(notification("evt-3", null), "fcm_notification", "id", created);

        // when
        long count = countTargets(target);

        // then
        assertThat(count).isEqualTo(1);
    }

    @Test
    @DisplayName("발송 대기열에 끝난 행과 발송 중인 행이 섞여 있으면 기간이 지난 끝난 행만 센다")
    void 발송_대기열에_끝난_행과_발송_중인_행이_섞여_있으면_기간이_지난_끝난_행만_센다() {
        // given
        RetentionTarget target = RetentionTarget.FCM_OUTBOX;
        LocalDateTime cutoff = target.cutoff(NOW);
        LocalDateTime expired = cutoff.minusDays(1);
        MemberFcmToken token = entityManager.persist(fcmToken(entityManager.persist(senior("01011110005"))));
        persistOutbox(token, FcmOutbox.State.SENT, expired);
        persistOutbox(token, FcmOutbox.State.CANCELLED, expired.plusSeconds(1));
        persistOutbox(token, FcmOutbox.State.EXHAUSTED, expired.plusSeconds(2));
        persistOutbox(token, FcmOutbox.State.EXPIRED, expired.plusSeconds(3));
        persistOutbox(token, FcmOutbox.State.PENDING, expired.plusSeconds(4));
        persistOutbox(token, FcmOutbox.State.CLAIMED, expired.plusSeconds(5));
        persistOutbox(token, FcmOutbox.State.SENT, cutoff);

        // when
        long count = countTargets(target);

        // then
        assertThat(count).isEqualTo(4);
    }

    @Test
    @DisplayName("위치 열람 기록은 열람 시각 기준 1년으로 센다")
    void 위치_열람_기록은_열람_시각_기준_1년으로_센다() {
        // given
        RetentionTarget target = RetentionTarget.LOCATION_ACCESS_LOG;
        entityManager.persist(accessLog(NOW.minusYears(1).minusDays(1)));
        entityManager.persist(accessLog(NOW.minusDays(364)));
        entityManager.flush();

        // when
        long count = countTargets(target);

        // then
        assertThat(count).isEqualTo(1);
        assertThat(target.exemptsParticipants()).isFalse();
    }

    @Test
    @DisplayName("모든 삭제 대상의 고르기와 삭제 문장이 빈 테이블에서 0건을 반환한다")
    void 모든_삭제_대상의_고르기와_삭제_문장이_빈_테이블에서_0건을_반환한다() {
        for (RetentionTarget target : RetentionTarget.values()) {
            // given
            LocalDateTime cutoff = target.cutoff(NOW);
            long bound = retentionPurgeRepository.findBoundary(target, cutoff);

            // when
            retentionPurgeRepository.lockParticipants();
            List<Long> ids = retentionPurgeRepository.findTargetIds(target, bound, cutoff, NOW, 0L, 1000);
            long deleted = retentionPurgeRepository.deleteByIds(target, List.of(1L), bound, cutoff, NOW);
            List<TargetObject> objects = List.of();
            if (target.objectKeyColumn() != null) {
                objects = retentionPurgeRepository.findTargetObjects(target, bound, cutoff, NOW, 0L, 1000);
            }

            // then
            assertThat(ids).as(target.table()).isEmpty();
            assertThat(objects).as(target.table()).isEmpty();
            assertThat(deleted).as(target.table()).isZero();
        }
    }

    @Test
    @DisplayName("지울 PK는 세는 조건과 같은 행을 고르고 커서 뒤에서 한도만큼만 고른다")
    void 지울_PK는_세는_조건과_같은_행을_고르고_커서_뒤에서_한도만큼만_고른다() {
        // given
        RetentionTarget target = RetentionTarget.HEART_RATE_EVENT;
        LocalDateTime cutoff = target.cutoff(NOW);
        Member participant = entityManager.persist(senior("01011110006"));
        Member ordinary = entityManager.persist(senior("01011110007"));
        entityManager.persist(activeParticipation(participant, "part-0003"));
        persistHeartRate(ordinary, cutoff.minusDays(2));
        persistHeartRate(participant, cutoff.minusDays(2).plusSeconds(1));
        persistHeartRate(ordinary, cutoff.minusDays(1));
        persistHeartRate(ordinary, cutoff.minusSeconds(1));
        persistHeartRate(ordinary, cutoff);
        long bound = retentionPurgeRepository.findBoundary(target, cutoff);

        // when
        List<Long> all = retentionPurgeRepository.findTargetIds(target, bound, cutoff, NOW, 0L, 1000);
        List<Long> afterFirst = retentionPurgeRepository.findTargetIds(target, bound, cutoff, NOW, all.get(0), 1);

        // then
        assertThat(all).hasSize((int) retentionPurgeRepository.countTargets(target, bound, cutoff, NOW));
        assertThat(all).hasSize(3).isSorted();
        assertThat(afterFirst).containsExactly(all.get(1));
    }

    @Test
    @DisplayName("센서 묶음은 세는 조건과 같은 행의 PK와 S3 원문 키를 함께 고른다")
    void 센서_묶음은_세는_조건과_같은_행의_PK와_S3_원문_키를_함께_고른다() {
        // given
        RetentionTarget target = RetentionTarget.SENSOR_BATCH;
        LocalDateTime cutoff = target.cutoff(NOW);
        Member participant = entityManager.persist(senior("01011110010"));
        Member ordinary = entityManager.persist(senior("01011110011"));
        entityManager.persist(activeParticipation(participant, "part-0005"));
        persistSensorBatch(ordinary, "01KAAAAAAAAAAAAAAAAAAAAAA1", cutoff.minusDays(2));
        persistSensorBatch(participant, "01KAAAAAAAAAAAAAAAAAAAAAA2", cutoff.minusDays(1));
        persistSensorBatch(ordinary, "01KAAAAAAAAAAAAAAAAAAAAAA3", cutoff.minusSeconds(1));
        persistSensorBatch(ordinary, "01KAAAAAAAAAAAAAAAAAAAAAA4", cutoff);
        long bound = retentionPurgeRepository.findBoundary(target, cutoff);

        // when
        List<TargetObject> objects = retentionPurgeRepository.findTargetObjects(target, bound, cutoff, NOW, 0L, 1000);

        // then
        assertThat(objects).extracting(TargetObject::id)
                .isEqualTo(retentionPurgeRepository.findTargetIds(target, bound, cutoff, NOW, 0L, 1000));
        assertThat(objects).extracting(TargetObject::objectKey).containsExactly(
                "sensor/01KAAAAAAAAAAAAAAAAAAAAAA1.json", "sensor/01KAAAAAAAAAAAAAAAAAAAAAA3.json");
    }

    @Test
    @DisplayName("고른 PK를 지울 때 조건을 다시 걸어 고른 뒤 참가자가 된 회원과 기간 안의 행은 남긴다")
    void 고른_PK를_지울_때_조건을_다시_걸어_고른_뒤_참가자가_된_회원과_기간_안의_행은_남긴다() {
        // given
        RetentionTarget target = RetentionTarget.HEART_RATE_EVENT;
        LocalDateTime cutoff = target.cutoff(NOW);
        Member participant = entityManager.persist(senior("01011110008"));
        Member ordinary = entityManager.persist(senior("01011110009"));
        persistHeartRate(ordinary, cutoff.minusDays(1));
        persistHeartRate(participant, cutoff.minusDays(1).plusSeconds(1));
        persistHeartRate(ordinary, cutoff.plusDays(1));
        long bound = retentionPurgeRepository.findBoundary(target, cutoff);
        List<Long> ids = retentionPurgeRepository.findTargetIds(target, bound, cutoff, NOW, 0L, 1000);
        entityManager.persistAndFlush(activeParticipation(participant, "part-0004"));

        // when
        long deleted = retentionPurgeRepository.deleteByIds(target, ids, bound, cutoff, NOW);

        // then
        assertThat(ids).hasSize(2);
        assertThat(deleted).isEqualTo(1);
        assertThat(rows("heart_rate_event")).isEqualTo(2);
        assertThat(retentionPurgeRepository.countTargets(target, bound, cutoff, NOW)).isZero();
        assertThat(retentionPurgeRepository.countExempt(target, bound, cutoff, NOW)).isEqualTo(1);
    }

    @Test
    @DisplayName("발송 대기 행이 가리키는 알림센터 항목은 만료됐어도 고르지도 지우지도 않는다")
    void 발송_대기_행이_가리키는_알림센터_항목은_만료됐어도_고르지도_지우지도_않는다() {
        // given
        RetentionTarget target = RetentionTarget.FCM_NOTIFICATION;
        LocalDateTime created = NOW.minusDays(100);
        MemberFcmToken token = entityManager.persist(fcmToken(entityManager.persist(senior("01011110010"))));
        FcmNotification free = notification("evt-free", NOW.minusDays(1));
        FcmNotification referenced = notification("evt-ref", NOW.minusDays(1));
        persistWithCreatedAt(free, "fcm_notification", "id", created);
        persistWithCreatedAt(referenced, "fcm_notification", "id", created);
        entityManager.persistAndFlush(outboxFor(token, referenced.getId()));
        LocalDateTime cutoff = target.cutoff(NOW);
        long bound = retentionPurgeRepository.findBoundary(target, cutoff);

        // when
        List<Long> ids = retentionPurgeRepository.findTargetIds(target, bound, cutoff, NOW, 0L, 1000);
        long deleted = retentionPurgeRepository.deleteByIds(target,
                List.of(free.getId(), referenced.getId()), bound, cutoff, NOW);

        // then
        assertThat(ids).containsExactly(free.getId());
        assertThat(deleted).isEqualTo(1);
        assertThat(jdbcTemplate.queryForList("SELECT id FROM fcm_notification", Long.class))
                .containsExactly(referenced.getId());
        assertThat(rows("fcm_outbox")).isEqualTo(1);
    }

    @Test
    @DisplayName("사건을 지우면 딸린 표 6개의 그 사건 행을 함께 지우고 다른 사건의 행은 남긴다")
    void 사건을_지우면_딸린_표_6개의_그_사건_행을_함께_지우고_다른_사건의_행은_남긴다() {
        // given
        RetentionTarget target = RetentionTarget.INCIDENT;
        LocalDateTime cutoff = target.cutoff(NOW);
        Incident expired = persistIncidentWithChildren("inc-del", 10L);
        persistIncidentWithChildren("inc-keep", 10L);
        jdbcTemplate.update("UPDATE incident SET created_at = ? WHERE incident_id = ?",
                cutoff.minusDays(1), expired.getId());
        long bound = retentionPurgeRepository.findBoundary(target, cutoff);

        // when
        long deleted = retentionPurgeRepository.deleteByIds(target, List.of(expired.getId()), bound, cutoff, NOW);

        // then
        assertThat(deleted).isEqualTo(1);
        for (String table : List.of("incident", "followup_card", "followup_answer", "incident_label",
                "label_annotation", "incident_response_attempt", "incident_guardian_response")) {
            assertThat(rows(table)).as(table).isEqualTo(1);
        }
        assertThat(jdbcTemplate.queryForList("SELECT incident_ref FROM followup_card", String.class))
                .containsExactly("inc-keep");
        assertThat(jdbcTemplate.queryForList("SELECT incident_ref FROM incident_label", String.class))
                .containsExactly("inc-keep");
    }

    private Incident persistIncidentWithChildren(String incidentRef, Long memberId) {
        Incident incident = entityManager.persist(incident(incidentRef, memberId));
        FollowupCard card = entityManager.persist(followupCard(incidentRef, memberId));
        entityManager.persist(followupAnswer(card));
        IncidentLabel label = entityManager.persist(IncidentLabel.unreviewed(incidentRef));
        entityManager.persist(labelAnnotation(label));
        entityManager.persist(responseAttempt(incident.getId()));
        entityManager.persist(guardianResponse(incident.getId()));
        entityManager.flush();
        return incident;
    }

    private long rows(String table) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }

    private long countTargets(RetentionTarget target) {
        LocalDateTime cutoff = target.cutoff(NOW);
        long bound = retentionPurgeRepository.findBoundary(target, cutoff);
        return retentionPurgeRepository.countTargets(target, bound, cutoff, NOW);
    }

    private void persistOutbox(MemberFcmToken token, FcmOutbox.State state, LocalDateTime createdAt) {
        persistWithCreatedAt(outbox(token, state), "fcm_outbox", "id", createdAt);
    }

    private void persistHeartRate(Member member, LocalDateTime createdAt) {
        persistWithCreatedAt(heartRate(member, createdAt), "heart_rate_event", "heart_rate_event_id", createdAt);
    }

    private void persistSensorBatch(Member member, String batchId, LocalDateTime createdAt) {
        persistWithCreatedAt(sensorBatch(member, batchId), "sensor_batch", "sensor_batch_id", createdAt);
    }

    /** 감사 필드는 저장 시각으로 채워지므로 저장 뒤에 서버 생성 시각을 바꾼다. 오래된 행부터 넣어 PK와 시각 순서를 맞춘다. */
    private void persistWithCreatedAt(Object entity, String table, String pkColumn, LocalDateTime createdAt) {
        entityManager.persistAndFlush(entity);
        Object id = entityManager.getId(entity);
        jdbcTemplate.update("UPDATE " + table + " SET created_at = ? WHERE " + pkColumn + " = ?", createdAt, id);
    }
}

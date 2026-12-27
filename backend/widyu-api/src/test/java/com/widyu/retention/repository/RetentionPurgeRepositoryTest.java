package com.widyu.retention.repository;

import static com.widyu.retention.repository.RetentionFixture.accessLog;
import static com.widyu.retention.repository.RetentionFixture.activeParticipation;
import static com.widyu.retention.repository.RetentionFixture.deletionProcessedParticipation;
import static com.widyu.retention.repository.RetentionFixture.endedParticipation;
import static com.widyu.retention.repository.RetentionFixture.fcmToken;
import static com.widyu.retention.repository.RetentionFixture.followupAnswer;
import static com.widyu.retention.repository.RetentionFixture.followupCard;
import static com.widyu.retention.repository.RetentionFixture.guardian;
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
import static com.widyu.retention.repository.RetentionFixture.typedOutbox;
import static org.assertj.core.api.Assertions.assertThat;

import com.widyu.fcm.FcmNotification;
import com.widyu.fcm.FcmOutbox;
import com.widyu.followup.FollowupCard;
import com.widyu.fcm.MemberFcmToken;
import com.widyu.fcm.NotificationType;
import com.widyu.global.config.JpaAuditingConfig;
import com.widyu.incident.Incident;
import com.widyu.incident.IncidentLabel;
import com.widyu.member.Member;
import com.widyu.retention.application.RetentionTarget;
import com.widyu.retention.repository.RetentionPurgeRepository.TargetObject;
import java.time.LocalDate;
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
    @DisplayName("종료일이 오늘 한국 날짜에서 1년 전인 참여는 남기고 그보다 하루 앞선 참여는 대상으로 센다")
    void 종료일이_1년_전인_참여는_남기고_하루_앞선_참여는_대상으로_센다() {
        // given
        RetentionTarget target = RetentionTarget.HEART_RATE_EVENT;
        LocalDateTime expired = target.cutoff(NOW).minusDays(1);
        LocalDate keepEndedFrom = RetentionTarget.keepEndedFrom(NOW);
        Member lastDay = entityManager.persist(senior("01011140001"));
        Member dayAfter = entityManager.persist(senior("01011140002"));
        entityManager.persist(endedParticipation(lastDay, "part-0301", keepEndedFrom));
        entityManager.persist(endedParticipation(dayAfter, "part-0302", keepEndedFrom.minusDays(1)));
        persistHeartRate(lastDay, expired);
        persistHeartRate(dayAfter, expired.plusSeconds(1));

        // when
        long targets = countTargets(target);
        long exempt = countExempt(target);

        // then
        assertThat(targets).isEqualTo(1);
        assertThat(exempt).isEqualTo(1);
        assertThat(findTargetIds(target)).hasSize(1);
    }

    @Test
    @DisplayName("1년 지난 종료 참여와 진행 중이거나 1년 안 지난 참여를 함께 가진 회원의 자료는 남기고 1년 지난 종료 참여만 가진 회원의 자료는 센다")
    void 참여_기록이_여럿이면_하나라도_보관_중이면_회원의_자료를_남긴다() {
        // given
        RetentionTarget target = RetentionTarget.HEART_RATE_EVENT;
        LocalDateTime expired = target.cutoff(NOW).minusDays(1);
        LocalDate longAgo = RetentionTarget.keepEndedFrom(NOW).minusMonths(2);
        LocalDate recently = RetentionTarget.keepEndedFrom(NOW).plusMonths(2);
        Member rejoined = entityManager.persist(senior("01011140003"));
        Member endedTwice = entityManager.persist(senior("01011140004"));
        Member longEnded = entityManager.persist(senior("01011140005"));
        Member endedAndProcessed = entityManager.persist(senior("01011140006"));
        entityManager.persist(endedParticipation(rejoined, "part-0303", longAgo));
        entityManager.persist(activeParticipation(rejoined, "part-0304"));
        entityManager.persist(endedParticipation(endedTwice, "part-0305", longAgo));
        entityManager.persist(endedParticipation(endedTwice, "part-0306", recently));
        entityManager.persist(endedParticipation(longEnded, "part-0307", longAgo));
        entityManager.persist(endedParticipation(endedAndProcessed, "part-0308", longAgo));
        entityManager.persist(deletionProcessedParticipation(endedAndProcessed, "part-0309"));
        persistHeartRate(rejoined, expired);
        persistHeartRate(endedTwice, expired.plusSeconds(1));
        persistHeartRate(longEnded, expired.plusSeconds(2));
        persistHeartRate(endedAndProcessed, expired.plusSeconds(3));

        // when
        long targets = countTargets(target);
        long exempt = countExempt(target);

        // then
        assertThat(targets).isEqualTo(2);
        assertThat(exempt).isEqualTo(2);
        assertThat(targets + exempt).isEqualTo(rows("heart_rate_event"));
    }

    @Test
    @DisplayName("참여 종료일 기준은 긴급 알림 발송 행에도 같이 걸려 1년 지난 참가자 것은 대상으로 세고 1년 안 지난 참가자 것은 남긴다")
    void 참여_종료일_기준은_긴급_알림_발송_행에도_같이_걸린다() {
        // given
        RetentionTarget target = RetentionTarget.FCM_OUTBOX;
        LocalDateTime expired = target.cutoff(NOW).minusDays(1);
        LocalDate keepEndedFrom = RetentionTarget.keepEndedFrom(NOW);
        Member longEnded = entityManager.persist(senior("01011140007"));
        Member recentlyEnded = entityManager.persist(senior("01011140008"));
        Member guardian = entityManager.persist(guardian("01011140009"));
        entityManager.persist(endedParticipation(longEnded, "part-0310", keepEndedFrom.minusDays(1)));
        entityManager.persist(endedParticipation(recentlyEnded, "part-0311", keepEndedFrom));
        MemberFcmToken seniorToken = entityManager.persist(fcmToken(longEnded, "token-senior"));
        MemberFcmToken guardianToken = entityManager.persist(fcmToken(guardian, "token-guardian"));
        persistTypedOutbox(guardianToken, NotificationType.HEART_RATE_EMERGENCY, longEnded.getId(),
                FcmOutbox.State.SENT, expired);
        persistTypedOutbox(seniorToken, NotificationType.SAFETY_SELF_CHECK, null, FcmOutbox.State.SENT,
                expired.plusSeconds(1));
        persistTypedOutbox(guardianToken, NotificationType.HEART_RATE_EMERGENCY, recentlyEnded.getId(),
                FcmOutbox.State.SENT, expired.plusSeconds(2));

        // when
        long targets = countTargets(target);
        long exempt = countExempt(target);

        // then
        assertThat(targets).isEqualTo(2);
        assertThat(exempt).isEqualTo(1);
    }

    @Test
    @DisplayName("고르고 지울 때도 종료일 기준을 같이 걸어 1년 지난 참가자 행만 지우고 1년 안 지난 참가자 행은 남긴다")
    void 고르고_지울_때도_종료일_기준을_같이_건다() {
        // given
        RetentionTarget target = RetentionTarget.HEART_RATE_EVENT;
        LocalDateTime cutoff = target.cutoff(NOW);
        LocalDate keepEndedFrom = RetentionTarget.keepEndedFrom(NOW);
        Member longEnded = entityManager.persist(senior("01011140010"));
        Member recentlyEnded = entityManager.persist(senior("01011140011"));
        entityManager.persist(endedParticipation(longEnded, "part-0312", keepEndedFrom.minusDays(1)));
        entityManager.persist(endedParticipation(recentlyEnded, "part-0313", keepEndedFrom));
        persistHeartRate(longEnded, cutoff.minusDays(1));
        persistHeartRate(recentlyEnded, cutoff.minusDays(1).plusSeconds(1));
        long bound = retentionPurgeRepository.findBoundary(target, cutoff);
        List<Long> ids = retentionPurgeRepository.findTargetIds(target, bound, cutoff, NOW, 0L, 1000);

        // when
        long deleted = retentionPurgeRepository.deleteByIds(target, ids, bound, cutoff, NOW);

        // then
        assertThat(ids).hasSize(1);
        assertThat(deleted).isEqualTo(1);
        assertThat(jdbcTemplate.queryForList("SELECT member_id FROM heart_rate_event", Long.class))
                .containsExactly(recentlyEnded.getId());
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
    @DisplayName("실증 참가자 어르신의 긴급 알림 발송 행은 받는 사람이 보호자여도 대상에서 빠지고 제외 건수로 센다")
    void 실증_참가자_어르신의_긴급_알림_발송_행은_받는_사람이_보호자여도_제외_건수로_센다() {
        // given
        RetentionTarget target = RetentionTarget.FCM_OUTBOX;
        LocalDateTime expired = target.cutoff(NOW).minusDays(1);
        Member participant = entityManager.persist(senior("01011120001"));
        Member guardian = entityManager.persist(guardian("01011120002"));
        entityManager.persist(activeParticipation(participant, "part-0101"));
        MemberFcmToken seniorToken = entityManager.persist(fcmToken(participant, "token-senior"));
        MemberFcmToken guardianToken = entityManager.persist(fcmToken(guardian, "token-guardian"));
        persistTypedOutbox(seniorToken, NotificationType.SAFETY_SELF_CHECK, null, FcmOutbox.State.SENT, expired);
        persistTypedOutbox(guardianToken, NotificationType.HEART_RATE_EMERGENCY, participant.getId(),
                FcmOutbox.State.SENT, expired.plusSeconds(1));
        persistTypedOutbox(guardianToken, NotificationType.SELF_HELP_REQUESTED, participant.getId(),
                FcmOutbox.State.EXPIRED, expired.plusSeconds(2));

        // when
        long targets = countTargets(target);
        long exempt = countExempt(target);

        // then
        assertThat(target.exemptsParticipants()).isTrue();
        assertThat(targets).isZero();
        assertThat(exempt).isEqualTo(3);
    }

    @Test
    @DisplayName("도착을 재지 않는 종류와 종류나 관련 회원이 빈 발송 행은 참가자와 관련돼도 대상으로 센다")
    void 도착을_재지_않는_종류와_종류나_관련_회원이_빈_발송_행은_대상으로_센다() {
        // given
        RetentionTarget target = RetentionTarget.FCM_OUTBOX;
        LocalDateTime expired = target.cutoff(NOW).minusDays(1);
        Member participant = entityManager.persist(senior("01011120003"));
        Member guardian = entityManager.persist(guardian("01011120004"));
        entityManager.persist(activeParticipation(participant, "part-0102"));
        MemberFcmToken seniorToken = entityManager.persist(fcmToken(participant, "token-senior"));
        MemberFcmToken guardianToken = entityManager.persist(fcmToken(guardian, "token-guardian"));
        persistTypedOutbox(guardianToken, NotificationType.MEDICATION_PROOF_MISSING, participant.getId(),
                FcmOutbox.State.SENT, expired);
        persistTypedOutbox(seniorToken, null, null, FcmOutbox.State.SENT, expired.plusSeconds(1));
        persistTypedOutbox(guardianToken, NotificationType.HEART_RATE_EMERGENCY, null,
                FcmOutbox.State.SENT, expired.plusSeconds(2));

        // when
        long targets = countTargets(target);
        long exempt = countExempt(target);

        // then
        assertThat(targets).isEqualTo(3);
        assertThat(exempt).isZero();
    }

    @Test
    @DisplayName("삭제 처리를 마친 참가자 어르신의 긴급 알림 발송 행은 대상으로 센다")
    void 삭제_처리를_마친_참가자_어르신의_긴급_알림_발송_행은_대상으로_센다() {
        // given
        RetentionTarget target = RetentionTarget.FCM_OUTBOX;
        LocalDateTime expired = target.cutoff(NOW).minusDays(1);
        Member processed = entityManager.persist(senior("01011120005"));
        Member guardian = entityManager.persist(guardian("01011120006"));
        entityManager.persist(deletionProcessedParticipation(processed, "part-0103"));
        MemberFcmToken guardianToken = entityManager.persist(fcmToken(guardian, "token-guardian"));
        persistTypedOutbox(guardianToken, NotificationType.HEART_RATE_EMERGENCY, processed.getId(),
                FcmOutbox.State.SENT, expired);

        // when
        long targets = countTargets(target);
        long exempt = countExempt(target);

        // then
        assertThat(targets).isEqualTo(1);
        assertThat(exempt).isZero();
    }

    @Test
    @DisplayName("끝나지 않은 참가자 긴급 알림 발송 행은 대상과 제외 어느 쪽으로도 세지 않는다")
    void 끝나지_않은_참가자_긴급_알림_발송_행은_어느_쪽으로도_세지_않는다() {
        // given
        RetentionTarget target = RetentionTarget.FCM_OUTBOX;
        LocalDateTime expired = target.cutoff(NOW).minusDays(1);
        Member participant = entityManager.persist(senior("01011120007"));
        Member guardian = entityManager.persist(guardian("01011120008"));
        entityManager.persist(activeParticipation(participant, "part-0104"));
        MemberFcmToken guardianToken = entityManager.persist(fcmToken(guardian, "token-guardian"));
        persistTypedOutbox(guardianToken, NotificationType.HEART_RATE_EMERGENCY, participant.getId(),
                FcmOutbox.State.PENDING, expired);
        persistTypedOutbox(guardianToken, NotificationType.SELF_HELP_REQUESTED, participant.getId(),
                FcmOutbox.State.CLAIMED, expired.plusSeconds(1));

        // when
        long targets = countTargets(target);
        long exempt = countExempt(target);

        // then
        assertThat(targets).isZero();
        assertThat(exempt).isZero();
    }

    @Test
    @DisplayName("고른 뒤 참가자가 된 어르신의 긴급 알림 발송 행은 지우지 않고 고른 PK는 센 건수와 같다")
    void 고른_뒤_참가자가_된_어르신의_긴급_알림_발송_행은_지우지_않는다() {
        // given
        RetentionTarget target = RetentionTarget.FCM_OUTBOX;
        LocalDateTime cutoff = target.cutoff(NOW);
        Member ordinary = entityManager.persist(senior("01011120009"));
        Member joining = entityManager.persist(senior("01011120010"));
        Member guardian = entityManager.persist(guardian("01011120011"));
        MemberFcmToken guardianToken = entityManager.persist(fcmToken(guardian, "token-guardian"));
        persistTypedOutbox(guardianToken, NotificationType.HEART_RATE_EMERGENCY, ordinary.getId(),
                FcmOutbox.State.SENT, cutoff.minusDays(1));
        persistTypedOutbox(guardianToken, NotificationType.HEART_RATE_EMERGENCY, joining.getId(),
                FcmOutbox.State.SENT, cutoff.minusDays(1).plusSeconds(1));
        long bound = retentionPurgeRepository.findBoundary(target, cutoff);
        List<Long> ids = retentionPurgeRepository.findTargetIds(target, bound, cutoff, NOW, 0L, 1000);
        long countedBeforeJoin = retentionPurgeRepository.countTargets(target, bound, cutoff, NOW);
        entityManager.persistAndFlush(activeParticipation(joining, "part-0105"));

        // when
        long deleted = retentionPurgeRepository.deleteByIds(target, ids, bound, cutoff, NOW);

        // then
        assertThat(ids).hasSize((int) countedBeforeJoin).hasSize(2);
        assertThat(deleted).isEqualTo(1);
        assertThat(jdbcTemplate.queryForList("SELECT related_member_id FROM fcm_outbox", Long.class))
                .containsExactly(joining.getId());
        assertThat(retentionPurgeRepository.countExempt(target, bound, cutoff, NOW)).isEqualTo(1);
    }

    @Test
    @DisplayName("남은 참가자 긴급 알림 발송 행이 가리키는 알림센터 항목은 만료됐어도 고르지도 지우지도 않는다")
    void 남은_참가자_긴급_알림_발송_행이_가리키는_알림센터_항목은_지우지_않는다() {
        // given
        Member participant = entityManager.persist(senior("01011120012"));
        Member guardian = entityManager.persist(guardian("01011120013"));
        entityManager.persist(activeParticipation(participant, "part-0106"));
        MemberFcmToken guardianToken = entityManager.persist(fcmToken(guardian, "token-guardian"));
        FcmNotification center = notification("evt-alert", NOW.minusDays(1));
        persistWithCreatedAt(center, "fcm_notification", "id", NOW.minusDays(200));
        FcmOutbox alert = persistTypedOutbox(guardianToken, NotificationType.HEART_RATE_EMERGENCY,
                participant.getId(), FcmOutbox.State.SENT, NOW.minusDays(200));
        jdbcTemplate.update("UPDATE fcm_outbox SET notification_id = ? WHERE id = ?", center.getId(), alert.getId());

        // when
        List<Long> outboxIds = findTargetIds(RetentionTarget.FCM_OUTBOX);
        List<Long> centerIds = findTargetIds(RetentionTarget.FCM_NOTIFICATION);

        // then
        assertThat(outboxIds).isEmpty();
        assertThat(centerIds).isEmpty();
        assertThat(rows("fcm_outbox")).isEqualTo(1);
        assertThat(rows("fcm_notification")).isEqualTo(1);
    }

    @Test
    @DisplayName("발송 대기 참가자 조건은 폰 도착을 재는 종류만 남기는 목록으로 만든다")
    void 발송_대기_참가자_조건은_폰_도착을_재는_종류만_목록에_넣는다() {
        // given
        String condition = RetentionTarget.FCM_OUTBOX.exemptCondition();

        // when, then
        for (NotificationType type : NotificationType.values()) {
            assertThat(condition.contains("'" + type.name() + "'")).as(type.name())
                    .isEqualTo(type.tracksDeviceReceipt());
        }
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
    @DisplayName("묶음 객체는 가리키는 묶음이 모두 지워진 뒤에만 고르고 참가자의 객체는 남긴다")
    void 묶음_객체는_가리키는_묶음이_모두_지워진_뒤에만_고른다() {
        // given: 기간이 지난 객체 하나에 기간이 지난 묶음과 남은 묶음이 함께 있다
        RetentionTarget batchTarget = RetentionTarget.SENSOR_BATCH;
        RetentionTarget objectTarget = RetentionTarget.SENSOR_OBJECT;
        LocalDateTime cutoff = objectTarget.cutoff(NOW);
        Member participant = entityManager.persist(senior("01011110012"));
        Member ordinary = entityManager.persist(senior("01011110013"));
        entityManager.persist(activeParticipation(participant, "part-0006"));
        persistSensorBatch(ordinary, "01KAAAAAAAAAAAAAAAAAAAAAA1", cutoff.minusDays(2));
        persistSensorBatch(ordinary, "01KAAAAAAAAAAAAAAAAAAAAAA2", cutoff.plusSeconds(1));
        jdbcTemplate.update("INSERT INTO sensor_batch_raw (sensor_batch_id, payload)"
                + " SELECT sensor_batch_id, X'00' FROM sensor_batch");
        Long shared = persistSensorObject(ordinary, "sensor/shared.bin.gz", cutoff.minusSeconds(2));
        jdbcTemplate.update("UPDATE sensor_batch SET sensor_object_id = ?, s3_key = ''", shared);
        Long unreferenced = persistSensorObject(ordinary, "sensor/unreferenced.bin.gz", cutoff.minusSeconds(1));
        persistSensorObject(participant, "sensor/participant.bin.gz", cutoff.minusSeconds(1));
        persistSensorObject(ordinary, "sensor/fresh.bin.gz", cutoff);

        // when
        long batchBound = retentionPurgeRepository.findBoundary(batchTarget, cutoff);
        List<TargetObject> batches =
                retentionPurgeRepository.findTargetObjects(batchTarget, batchBound, cutoff, NOW, 0L, 1000);
        retentionPurgeRepository.deleteByIds(batchTarget, batches.stream().map(TargetObject::id).toList(),
                batchBound, cutoff, NOW);
        long bound = retentionPurgeRepository.findBoundary(objectTarget, cutoff);
        List<TargetObject> partly =
                retentionPurgeRepository.findTargetObjects(objectTarget, bound, cutoff, NOW, 0L, 1000);
        long deletedWhileReferenced =
                retentionPurgeRepository.deleteByIds(objectTarget, List.of(shared), bound, cutoff, NOW);
        long stagedLeft = rows("sensor_batch_raw");
        jdbcTemplate.update("DELETE FROM sensor_batch");
        List<TargetObject> all =
                retentionPurgeRepository.findTargetObjects(objectTarget, bound, cutoff, NOW, 0L, 1000);

        // then
        assertThat(batches).extracting(TargetObject::objectKey).containsExactly("");
        assertThat(stagedLeft).isEqualTo(1);
        assertThat(partly).containsExactly(new TargetObject(unreferenced, "sensor/unreferenced.bin.gz"));
        assertThat(deletedWhileReferenced).isZero();
        assertThat(all).extracting(TargetObject::objectKey)
                .containsExactly("sensor/shared.bin.gz", "sensor/unreferenced.bin.gz");
        assertThat(retentionPurgeRepository.countExempt(objectTarget, bound, cutoff, NOW)).isEqualTo(1);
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

    private long countExempt(RetentionTarget target) {
        LocalDateTime cutoff = target.cutoff(NOW);
        long bound = retentionPurgeRepository.findBoundary(target, cutoff);
        return retentionPurgeRepository.countExempt(target, bound, cutoff, NOW);
    }

    private List<Long> findTargetIds(RetentionTarget target) {
        LocalDateTime cutoff = target.cutoff(NOW);
        long bound = retentionPurgeRepository.findBoundary(target, cutoff);
        return retentionPurgeRepository.findTargetIds(target, bound, cutoff, NOW, 0L, 1000);
    }

    private void persistOutbox(MemberFcmToken token, FcmOutbox.State state, LocalDateTime createdAt) {
        persistWithCreatedAt(outbox(token, state), "fcm_outbox", "id", createdAt);
    }

    private FcmOutbox persistTypedOutbox(MemberFcmToken token, NotificationType type, Long relatedMemberId,
                                         FcmOutbox.State state, LocalDateTime createdAt) {
        FcmOutbox row = typedOutbox(token, type, relatedMemberId, state);
        persistWithCreatedAt(row, "fcm_outbox", "id", createdAt);
        return row;
    }

    private void persistHeartRate(Member member, LocalDateTime createdAt) {
        persistWithCreatedAt(heartRate(member, createdAt), "heart_rate_event", "heart_rate_event_id", createdAt);
    }

    private void persistSensorBatch(Member member, String batchId, LocalDateTime createdAt) {
        persistWithCreatedAt(sensorBatch(member, batchId), "sensor_batch", "sensor_batch_id", createdAt);
    }

    private Long persistSensorObject(Member member, String objectKey, LocalDateTime createdAt) {
        jdbcTemplate.update("INSERT INTO sensor_object (created_at, updated_at, member_id, object_key)"
                + " VALUES (?, ?, ?, ?)", createdAt, createdAt, member.getId(), objectKey);
        return jdbcTemplate.queryForObject("SELECT MAX(sensor_object_id) FROM sensor_object", Long.class);
    }

    /** 감사 필드는 저장 시각으로 채워지므로 저장 뒤에 서버 생성 시각을 바꾼다. 오래된 행부터 넣어 PK와 시각 순서를 맞춘다. */
    private void persistWithCreatedAt(Object entity, String table, String pkColumn, LocalDateTime createdAt) {
        entityManager.persistAndFlush(entity);
        Object id = entityManager.getId(entity);
        jdbcTemplate.update("UPDATE " + table + " SET created_at = ? WHERE " + pkColumn + " = ?", createdAt, id);
    }
}

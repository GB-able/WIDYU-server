package com.widyu.retention.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willReturn;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.verify;

import com.widyu.admin.AdminAction;
import com.widyu.admin.AdminAuditLog;
import com.widyu.album.Album;
import com.widyu.album.AlbumComment;
import com.widyu.album.AlbumLike;
import com.widyu.auth.SocialUnlinkTask;
import com.widyu.fcm.FcmCategory;
import com.widyu.fcm.FcmNotification;
import com.widyu.fcm.FcmOutbox;
import com.widyu.fcm.MemberFcmToken;
import com.widyu.global.config.JpaAuditingConfig;
import com.widyu.global.infrastructure.s3.deletion.S3ObjectDeletionTaskService;
import com.widyu.decision.FallImpact;
import com.widyu.heart.HeartBaseline;
import com.widyu.heart.HeartRateEvent;
import com.widyu.heart.HeartRateStatus;
import com.widyu.heart.application.AiMemberForgetClient;
import com.widyu.heart.application.AiMemberForgetClient.Result;
import com.widyu.location.access.LocationAccessLog;
import com.widyu.location.access.LocationAccessPath;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.retention.DataPurgeLog;
import com.widyu.retention.repository.DataPurgeLogRepository;
import com.widyu.retention.repository.WithdrawnMemberPurgeRepository;
import com.widyu.run.CollectionRun;
import com.widyu.run.CollectionRunStatus;
import com.widyu.run.RunDeviceAssignment;
import com.widyu.run.RunExport;
import com.widyu.run.RunExportStatus;
import com.widyu.run.RunMarker;
import com.widyu.sensor.ClockMapping;
import com.widyu.sensor.SensorBatch;
import com.widyu.sensor.application.SensorRawFixture;
import com.widyu.study.StudyParticipation;
import com.widyu.study.StudyParticipationHistory;
import com.widyu.study.StudyParticipationHistoryType;
import com.widyu.study.WithdrawalScope;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@DataJpaTest
@ActiveProfiles("test")
@Import({JpaAuditingConfig.class, WithdrawnMemberPurgeService.class, WithdrawnMemberPurgeRepository.class})
@DisplayName("탈퇴 30일 뒤 회원 자료 삭제 테스트")
class WithdrawnMemberPurgeServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 31, 3, 50);
    private static final String MEDIA_URL = "https://bucket.example/album/photo.jpg";
    private static final String EXPORT_KEY = "exports/STUDY-2026/run-due/run_run-due.zip";

    @Autowired private WithdrawnMemberPurgeService service;
    @SpyBean private WithdrawnMemberPurgeRepository repository;
    @Autowired private DataPurgeLogRepository dataPurgeLogRepository;
    @Autowired private TestEntityManager entityManager;
    @Autowired private JdbcTemplate jdbcTemplate;
    @MockBean private S3ObjectDeletionTaskService s3ObjectDeletionTaskService;
    @MockBean private AiMemberForgetClient aiMemberForgetClient;
    /** 판정 서버 대역이 호출 때 읽은 「대상이면 동의 값」. 테스트마다 새 인스턴스라 공유되지 않는다. */
    private final List<Optional<Boolean>> keepsRead = new ArrayList<>();

    @Test
    @DisplayName("모든 삭제 단계의 문장이 빈 테이블에서 0건을 지우고 기록 대상 이름이 칸 길이 안이다")
    void 모든_삭제_단계의_문장이_빈_테이블에서_0건을_지운다() {
        for (WithdrawnMemberPurgeStep step : WithdrawnMemberPurgeStep.values()) {
            assertThat(repository.delete(step, 1L)).as(step.name()).isZero();
            assertThat(step.logTarget()).as(step.name()).hasSizeLessThanOrEqualTo(40);
        }
    }

    @Test
    @DisplayName("30일이 지난 탈퇴 회원의 자료와 올린 앨범, 심박 기준, 넘어짐 충격 사건을 지우고 지운 건수를 남기며 다른 회원 자료는 남긴다")
    void 탈퇴_30일이_지난_회원의_자료와_앨범을_지운다() {
        // given
        Fixture fixture = fixture(false);

        // when
        service.purge(NOW);

        // then
        assertThat(albumsOf(fixture.due())).isZero();
        assertThat(albumsOf(fixture.other())).isEqualTo(1);
        assertThat(commentsOnAlbumsOf(fixture.due())).isZero();
        assertThat(rows("album_like")).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT content FROM album_comment WHERE member_id = ?", String.class, fixture.due().getId()))
                .isEqualTo(WithdrawnMemberPurgeRepository.MASKED_COMMENT);
        assertThat(rowsOf("heart_rate_event", "member_id", fixture.due())).isZero();
        assertThat(rowsOf("location_access_log", "senior_member_id", fixture.due())).isZero();
        assertThat(rowsOf("location_access_log", "senior_member_id", fixture.recent())).isEqualTo(1);
        assertThat(rowsOf("heart_baseline", "member_id", fixture.due())).isZero();
        assertThat(rowsOf("heart_baseline", "member_id", fixture.recent())).isEqualTo(1);
        assertThat(rowsOf("heart_baseline", "member_id", fixture.other())).isEqualTo(1);
        assertThat(rowsOf("fall_impact", "member_id", fixture.due())).isZero();
        assertThat(rowsOf("fall_impact", "member_id", fixture.other())).isEqualTo(1);
        assertThat(purgedAt(fixture.due())).isEqualTo(NOW);
        assertThat(purgedAt(fixture.recent())).isNull();
        verify(s3ObjectDeletionTaskService).schedule(fixture.due().getId(), List.of(MEDIA_URL));
        assertThat(logRows("withdrawn.album")).isEqualTo(1L);
        assertThat(logRows("withdrawn.album_comment_reply")).isEqualTo(1L);
        assertThat(logRows("withdrawn.album_comment")).isEqualTo(1L);
        assertThat(logRows("withdrawn.album_comment_mask")).isEqualTo(1L);
        assertThat(logRows("withdrawn.heart_rate_event")).isEqualTo(1L);
        assertThat(logRows("withdrawn.heart_baseline")).isEqualTo(2L);
        assertThat(logRows("withdrawn.fall_impact")).isEqualTo(1L);
        assertThat(dataPurgeLogRepository.findAll()).noneMatch(DataPurgeLog::isDryRun);
    }

    @Test
    @DisplayName("센서 원문은 전용 객체와 묶음 객체의 키만 삭제 작업에 넣고 임시 보관, 묶음, 객체 행을 지운다")
    void 센서_원문은_세_곳에서_모두_지운다() {
        // given
        Fixture fixture = fixture(false);
        for (Member member : List.of(fixture.due(), fixture.other())) {
            SensorBatch own = entityManager.persist(SensorRawFixture.batch(
                    member, "own" + member.getId(), "hr", null, new byte[] {1}));
            SensorBatch staged = entityManager.persist(SensorRawFixture.batch(
                    member, "staged" + member.getId(), "hr", null, new byte[] {2}));
            entityManager.flush();
            jdbcTemplate.update("UPDATE sensor_batch SET s3_key = ? WHERE sensor_batch_id = ?",
                    "sensor/own-" + member.getId(), own.getId());
            jdbcTemplate.update("INSERT INTO sensor_batch_raw (sensor_batch_id, payload) VALUES (?, X'02')",
                    staged.getId());
            jdbcTemplate.update("INSERT INTO sensor_object (created_at, updated_at, member_id, object_key)"
                    + " VALUES (?, ?, ?, ?)", NOW, NOW, member.getId(), "sensor/bundle-" + member.getId());
        }

        // when
        service.purge(NOW);

        // then: 빈 키는 들어가지 않는다
        Long dueId = fixture.due().getId();
        verify(s3ObjectDeletionTaskService).scheduleKeys(dueId, List.of("sensor/own-" + dueId, "sensor/bundle-" + dueId));
        assertThat(rowsOf("sensor_batch", "member_id", fixture.due())).isZero();
        assertThat(rowsOf("sensor_object", "member_id", fixture.due())).isZero();
        assertThat(rows("sensor_batch_raw")).isEqualTo(1);
        assertThat(rowsOf("sensor_batch", "member_id", fixture.other())).isEqualTo(2);
        assertThat(rowsOf("sensor_object", "member_id", fixture.other())).isEqualTo(1);
        assertThat(logRows("withdrawn.sensor_batch_raw")).isEqualTo(1L);
    }

    @Test
    @DisplayName("이미 지운 회원은 다음 실행에서 다시 고르지 않는다")
    void 이미_지운_회원은_다시_고르지_않는다() {
        // given
        Fixture fixture = fixture(false);
        service.purge(NOW);

        // when
        List<Long> due = repository.findDueMemberIds(NOW.minusDays(30), 0L, 100);

        // then
        assertThat(due).doesNotContain(fixture.due().getId());
    }

    @Test
    @DisplayName("실증 참가자도 연구 자료, 회차, 참여 기록과 내보내기 파일을 지우고 기기 시계 매핑은 남긴다")
    void 실증_참가자도_연구_자료와_회차와_참여_기록을_지운다() {
        // given
        Fixture fixture = fixture(true);

        // when
        service.purge(NOW);

        // then
        assertThat(rowsOf("heart_rate_event", "member_id", fixture.due())).isZero();
        assertThat(rowsOf("heart_baseline", "member_id", fixture.due())).isZero();
        assertThat(rowsOf("study_participation", "member_id", fixture.due())).isZero();
        assertThat(rowsOf("collection_run", "member_id", fixture.due())).isZero();
        assertThat(rows("study_participation_history")).isZero();
        assertThat(rows("run_device_assignment")).isZero();
        assertThat(rows("run_marker")).isZero();
        assertThat(rows("run_export")).isZero();
        assertThat(rows("clock_mapping")).isEqualTo(1);
        assertThat(purgedAt(fixture.due())).isEqualTo(NOW);
        verify(s3ObjectDeletionTaskService).scheduleKeys(fixture.due().getId(), List.of(EXPORT_KEY));
    }

    @Test
    @DisplayName("회차 내보내기를 만드는 중인 탈퇴 회원은 다음 실행으로 미룬다")
    void 회차_내보내기를_만드는_중인_회원은_미룬다() {
        // given
        Fixture fixture = fixture(true);
        jdbcTemplate.update("UPDATE run_export SET status = 'RUNNING', s3_key = NULL");

        // when
        service.purge(NOW);

        // then
        assertThat(albumsOf(fixture.due())).isEqualTo(1);
        assertThat(rows("run_export")).isEqualTo(1);
        assertThat(purgedAt(fixture.due())).isNull();
    }

    @Test
    @DisplayName("소셜 연동 해제가 대기 중인 탈퇴 회원은 작업을 남기고 다음 실행으로 미룬다")
    void 소셜_연동_해제가_대기_중인_회원은_미룬다() {
        // given
        Fixture fixture = fixture(false);
        entityManager.persist(SocialUnlinkTask.pending(fixture.due().getId(), "KAKAO", "oauth-1", null, NOW));
        entityManager.flush();

        // when
        service.purge(NOW);

        // then
        assertThat(albumsOf(fixture.due())).isEqualTo(1);
        assertThat(rows("social_unlink_task")).isEqualTo(1);
        assertThat(purgedAt(fixture.due())).isNull();
    }

    @Test
    @DisplayName("고른 뒤 관리자가 되살린 회원은 판정 서버를 부르지 않고 지우지 않으며 미룬 수로도 세지 않는다")
    void 고른_뒤_되살린_회원은_지우지_않는다() {
        // given: 대상을 고른 시점에는 탈퇴 상태였다
        Fixture fixture = fixture(false);
        willReturn(List.of(fixture.due().getId()), List.of())
                .given(repository).findDueMemberIds(any(), anyLong(), anyInt());
        jdbcTemplate.update("UPDATE member SET status = 'ACTIVE', withdrawn_at = NULL WHERE id = ?",
                fixture.due().getId());

        // when
        service.purge(NOW);

        // then
        assertThat(albumsOf(fixture.due())).isEqualTo(1);
        assertThat(purgedAt(fixture.due())).isNull();
        assertThat(keepsRead).containsExactly(Optional.empty());
        assertThat(dataPurgeLogRepository.findAll())
                .noneMatch(row -> row.getTarget().equals(WithdrawnMemberPurgeService.AI_FORGET_DEFERRED_TARGET));
    }

    @Test
    @DisplayName("탈퇴자의 기기 토큰으로 다른 보호자가 받은 알림은 토큰만 끊고 남긴다")
    void 다른_보호자가_받은_알림은_토큰만_끊고_남긴다() {
        // given: 같은 기기에서 다른 보호자가 받은 뒤 탈퇴자가 로그인해 토큰 주인이 바뀌었다
        Fixture fixture = fixture(false);
        MemberFcmToken token = entityManager.persist(MemberFcmToken.builder()
                .token("device-token").member(fixture.due()).active(true).build());
        entityManager.persist(FcmNotification.builder()
                .recipientMember(fixture.other()).memberFcmToken(token).title("알림").build());
        entityManager.flush();

        // when
        service.purge(NOW);

        // then
        assertThat(rowsOf("fcm_notification", "recipient_member_id", fixture.other())).isEqualTo(1);
        assertThat(rows("member_fcm_token")).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM fcm_notification WHERE member_fcm_token_id IS NOT NULL", Long.class)).isZero();
    }

    @Test
    @DisplayName("완료 저장에 실패해 키가 없는 내보내기도 워커 규칙의 키로 zip 삭제를 예약한다")
    void 키가_없는_실패_내보내기도_zip_삭제를_예약한다() {
        // given
        Fixture fixture = fixture(true);
        jdbcTemplate.update("UPDATE run_export SET status = 'FAILED', s3_key = NULL");

        // when
        service.purge(NOW);

        // then
        verify(s3ObjectDeletionTaskService).scheduleKeys(fixture.due().getId(),
                List.of("exports/run-due/exp-due/run_run-due.zip"));
    }

    @Test
    @DisplayName("고른 뒤 회차 내보내기가 시작된 회원은 판정 서버를 부르지 않고 미룬다")
    void 고른_뒤_내보내기가_시작된_회원은_미룬다() {
        // given: 대상을 고른 시점에는 내보내기가 없었다
        Fixture fixture = fixture(true);
        willReturn(List.of(fixture.due().getId()), List.of())
                .given(repository).findDueMemberIds(any(), anyLong(), anyInt());
        jdbcTemplate.update("UPDATE run_export SET status = 'QUEUED', s3_key = NULL");

        // when
        service.purge(NOW);

        // then
        assertThat(albumsOf(fixture.due())).isEqualTo(1);
        assertThat(rows("run_export")).isEqualTo(1);
        assertThat(purgedAt(fixture.due())).isNull();
        assertThat(keepsRead).containsExactly(Optional.empty());
    }

    @Test
    @DisplayName("판정 서버를 부르기 직전 대상인지 본 뒤 트랜잭션 전에 내보내기가 시작된 회원은 회차를 잠근 뒤 다시 보고 미룬다")
    void 대상_재확인_뒤_내보내기가_시작된_회원은_회차_잠금_뒤_미룬다() {
        // given: 판정 서버 호출 직전에는 대상이었고 그 뒤 내보내기가 대기에 들어갔다
        Fixture fixture = fixture(true);
        willReturn(List.of(fixture.due().getId()), List.of())
                .given(repository).findDueMemberIds(any(), anyLong(), anyInt());
        willReturn(true).given(repository).isDue(eq(fixture.due().getId()), any());
        jdbcTemplate.update("UPDATE run_export SET status = 'QUEUED', s3_key = NULL");

        // when
        service.purge(NOW);

        // then
        assertThat(albumsOf(fixture.due())).isEqualTo(1);
        assertThat(rows("run_export")).isEqualTo(1);
        assertThat(purgedAt(fixture.due())).isNull();
    }

    @Test
    @DisplayName("앞 회원이 실패해도 뒤 회원을 지우고 실패 수를 남긴다")
    void 앞_회원이_실패해도_뒤_회원을_지운다() {
        // given
        Fixture fixture = fixture(false);
        Member later = withdrawn("01020000004", NOW.minusDays(31));
        entityManager.flush();
        willThrow(new IllegalStateException("삭제 실패")).given(repository).markPurged(eq(fixture.due().getId()), any());

        // when
        service.purge(NOW);

        // then
        assertThat(purgedAt(fixture.due())).isNull();
        assertThat(purgedAt(later)).isEqualTo(NOW);
        assertThat(log(WithdrawnMemberPurgeService.FAILURE_TARGET).getErrorType()).isEqualTo("FAILED_MEMBERS=1");
    }

    @Test
    @DisplayName("관리자 상태 변경 감사 로그의 옛 상세에서 탈퇴 회원 이름을 걷고 다른 회원 기록은 남긴다")
    void 상태_변경_감사_로그에서_이름을_걷는다() {
        // given
        Fixture fixture = fixture(false);
        AdminAuditLog dueLog = entityManager.persist(AdminAuditLog.of(1L, "운영자", AdminAction.MEMBER_STATUS_CHANGE,
                "MEMBER", fixture.due().getId(), "김 시니어 ACTIVE → INACTIVE"));
        AdminAuditLog otherLog = entityManager.persist(AdminAuditLog.of(1L, "운영자", AdminAction.MEMBER_STATUS_CHANGE,
                "MEMBER", fixture.other().getId(), "가족 ACTIVE → INACTIVE"));
        entityManager.flush();

        // when
        service.purge(NOW);

        // then
        assertThat(auditDetail(dueLog)).isEqualTo("ACTIVE → INACTIVE");
        assertThat(auditDetail(otherLog)).isEqualTo("가족 ACTIVE → INACTIVE");
        assertThat(logRows(WithdrawnMemberPurgeService.AUDIT_NAME_TARGET)).isEqualTo(1L);
    }

    @Test
    @DisplayName("탈퇴자가 가족에게 보낸 메시지의 발송 사본은 지우고 가족의 알림센터 기록은 남긴다")
    void 탈퇴자가_보낸_메시지의_발송_사본을_지운다() {
        // given
        Fixture fixture = fixture(false);
        MemberFcmToken familyToken = entityManager.persist(MemberFcmToken.builder()
                .token("family-token").member(fixture.other()).active(true).build());
        FcmNotification received = entityManager.persist(FcmNotification.builder()
                .recipientMember(fixture.other()).memberFcmToken(familyToken).title("응원 메시지").build());
        LocalDateTime anyTime = NOW.minusDays(40);
        entityManager.persist(FcmOutbox.builder()
                .recipientMember(fixture.other()).memberFcmToken(familyToken).notificationId(received.getId())
                .relatedMemberId(fixture.due().getId()).title("응원 메시지").fcmCategory(FcmCategory.HEART_MESSAGE)
                .state(FcmOutbox.State.SENT).availableAt(anyTime).expiresAt(anyTime).build());
        entityManager.flush();

        // when
        service.purge(NOW);

        // then
        assertThat(rows("fcm_outbox")).isZero();
        assertThat(rowsOf("fcm_notification", "recipient_member_id", fixture.other())).isEqualTo(1);
    }

    @Test
    @DisplayName("줄바꿈이 든 이름이 담긴 옛 감사 로그도 이름을 걷는다")
    void 줄바꿈이_든_이름도_감사_로그에서_걷는다() {
        // given
        Fixture fixture = fixture(false);
        AdminAuditLog dueLog = entityManager.persist(AdminAuditLog.of(1L, "운영자", AdminAction.MEMBER_STATUS_CHANGE,
                "MEMBER", fixture.due().getId(), "김\n시니어 ACTIVE → INACTIVE"));
        entityManager.flush();

        // when
        service.purge(NOW);

        // then
        assertThat(auditDetail(dueLog)).isEqualTo("ACTIVE → INACTIVE");
    }

    @Test
    @DisplayName("판정 서버가 지웠다고 답하지 않은 회원은 DB를 지우지 않고 미룬 수를 남기며 다음 실행에서 다시 고른다")
    void 판정_서버가_지우지_못한_회원은_미룬다() {
        // given
        Fixture fixture = fixture(false);
        Member later = withdrawn("01020000004", NOW.minusDays(31));
        entityManager.flush();
        willReturn(Result.DEFERRED).given(aiMemberForgetClient).forget(eq(fixture.due().getId()), any());

        // when
        service.purge(NOW);

        // then
        assertThat(albumsOf(fixture.due())).isEqualTo(1);
        assertThat(rowsOf("heart_baseline", "member_id", fixture.due())).isEqualTo(2);
        assertThat(purgedAt(fixture.due())).isNull();
        assertThat(purgedAt(later)).isEqualTo(NOW);
        assertThat(log(WithdrawnMemberPurgeService.AI_FORGET_DEFERRED_TARGET).getErrorType())
                .isEqualTo("DEFERRED_MEMBERS=1");
        assertThat(repository.findDueMemberIds(NOW.minusDays(30), 0L, 100)).contains(fixture.due().getId());
    }

    @Test
    @DisplayName("판정 서버 삭제는 DB 삭제 전에 부르고 선택 동의 5번에 동의한 참가자는 가명 사본을 남기게 부른다")
    void 판정_서버_삭제를_DB_삭제_전에_부른다() {
        // given
        Fixture fixture = fixture(false);
        entityManager.persist(StudyParticipation.of("STUDY-2026", "part-keep", fixture.due(), "IRB-v1",
                LocalDate.of(2026, 9, 20), Map.of(WithdrawnMemberPurgeRepository.PSEUDONYMIZED_RESEARCH_USE, true),
                null, null, null, null));
        entityManager.flush();
        long[] albumsWhenCalled = {-1L};
        willAnswer(invocation -> {
            albumsWhenCalled[0] = albumsOf(fixture.due());
            return forgetIfDue(invocation.getArgument(1));
        }).given(aiMemberForgetClient).forget(eq(fixture.due().getId()), any());

        // when
        service.purge(NOW);

        // then
        assertThat(keepsRead).containsExactly(Optional.of(true));
        assertThat(albumsWhenCalled[0]).isEqualTo(1L);
        assertThat(albumsOf(fixture.due())).isZero();
        assertThat(rowsOf("study_participation", "member_id", fixture.due())).isZero();
    }

    @Test
    @DisplayName("선택 동의 5번에 동의하고 그 항목을 철회하지 않은 참가자만 가명 사본을 남긴다")
    void 선택_동의_5번을_유지한_참가자만_가명_사본을_남긴다() {
        // given
        Member active = withdrawn("01020000011", NOW.minusDays(31));
        participation(active, "part-a", true);
        Member otherItemWithdrawn = withdrawn("01020000012", NOW.minusDays(31));
        participation(otherItemWithdrawn, "part-b", true)
                .withdraw(WithdrawalScope.SELECTED_CONSENTS, Set.of("ecg"), NOW.minusDays(40));
        Member allWithdrawn = withdrawn("01020000013", NOW.minusDays(31));
        participation(allWithdrawn, "part-c", true).withdraw(WithdrawalScope.ALL, null, NOW.minusDays(40));
        Member keyWithdrawn = withdrawn("01020000014", NOW.minusDays(31));
        participation(keyWithdrawn, "part-d", true).withdraw(WithdrawalScope.SELECTED_CONSENTS,
                Set.of(WithdrawnMemberPurgeRepository.PSEUDONYMIZED_RESEARCH_USE), NOW.minusDays(40));
        Member refused = withdrawn("01020000015", NOW.minusDays(31));
        participation(refused, "part-e", false);
        Member nonParticipant = withdrawn("01020000016", NOW.minusDays(31));
        Member similarKey = withdrawn("01020000018", NOW.minusDays(31));
        entityManager.persist(StudyParticipation.of("STUDY-2026", "part-h", similarKey, "IRB-v1",
                LocalDate.of(2026, 9, 20),
                Map.of("PSEUDONYMIZED_RESEARCH_USE", true, "pseudonymizéd_research_use", true), null, null, null, null));
        Member reRegistered = withdrawn("01020000017", NOW.minusDays(31));
        participation(reRegistered, "part-f", true).withdraw(WithdrawalScope.ALL, null, NOW.minusDays(60));
        entityManager.flush();
        participation(reRegistered, "part-g", true);
        entityManager.flush();

        // when, then
        assertThat(repository.keepsPseudonymized(active.getId())).isTrue();
        assertThat(repository.keepsPseudonymized(otherItemWithdrawn.getId())).isTrue();
        assertThat(repository.keepsPseudonymized(allWithdrawn.getId())).isFalse();
        assertThat(repository.keepsPseudonymized(keyWithdrawn.getId())).isFalse();
        assertThat(repository.keepsPseudonymized(refused.getId())).isFalse();
        assertThat(repository.keepsPseudonymized(nonParticipant.getId())).isFalse();
        assertThat(repository.keepsPseudonymized(similarKey.getId())).isFalse();
        assertThat(repository.keepsPseudonymized(reRegistered.getId())).isFalse();
    }

    private StudyParticipation participation(Member member, String participationId, boolean pseudonymizedUse) {
        return entityManager.persist(StudyParticipation.of("STUDY-2026", participationId, member, "IRB-v1",
                LocalDate.of(2026, 9, 20),
                Map.of(WithdrawnMemberPurgeRepository.PSEUDONYMIZED_RESEARCH_USE, pseudonymizedUse, "ecg", true),
                null, null, null, null));
    }

    /** 판정 서버 대역. 실제 클라이언트처럼 「대상이면 동의 값」을 읽어 대상이면 지웠다고, 아니면 건너뛰었다고 답한다. */
    private Result forgetIfDue(Supplier<Optional<Boolean>> keepIfDue) {
        Optional<Boolean> keep = keepIfDue.get();
        keepsRead.add(keep);
        if (keep.isEmpty()) {
            return Result.SKIPPED;
        }
        return Result.DELETED;
    }

    private Fixture fixture(boolean dueIsParticipant) {
        willAnswer(invocation -> forgetIfDue(invocation.getArgument(1)))
                .given(aiMemberForgetClient).forget(anyLong(), any());
        Member due = withdrawn("01020000001", NOW.minusDays(31));
        Member recent = withdrawn("01020000002", NOW.minusDays(10));
        Member other = entityManager.persist(Member.createMember(MemberType.GUARDIAN, "가족", "01020000003"));

        Album dueAlbum = entityManager.persist(
                Album.createAlbumWithMetadata(due, "사진", List.of(MEDIA_URL), List.of(), List.of()));
        AlbumComment otherComment = entityManager.persist(AlbumComment.createComment(dueAlbum, other, "좋아요"));
        entityManager.persist(AlbumComment.createReply(dueAlbum, due, otherComment, "고마워"));
        entityManager.persist(AlbumLike.createLike(dueAlbum, other));

        Album otherAlbum = entityManager.persist(
                Album.createAlbumWithMetadata(other, "가족", List.of(), List.of(), List.of()));
        AlbumComment dueComment = entityManager.persist(AlbumComment.createComment(otherAlbum, due, "보고 싶다"));
        entityManager.persist(AlbumComment.createReply(otherAlbum, other, dueComment, "저도요"));

        entityManager.persist(HeartRateEvent.of(due, 72, NOW.minusDays(40), HeartRateStatus.NORMAL, null, null));
        entityManager.persist(HeartBaseline.of(due.getId(), HeartBaseline.Period.DAY, 68.5, 4.0, null));
        entityManager.persist(HeartBaseline.of(due.getId(), HeartBaseline.Period.NIGHT, 58.0, 3.5, null));
        entityManager.persist(HeartBaseline.of(recent.getId(), HeartBaseline.Period.DAY, 70.0, 4.0, null));
        entityManager.persist(HeartBaseline.of(other.getId(), HeartBaseline.Period.DAY, 66.0, 4.0, null));
        entityManager.persist(FallImpact.open(due.getId(), "01j8zfall00000000000000001",
                1_765_500_302_000L, 1_765_500_302_000L, 1_765_500_302_000L, 2_770, FallImpact.Status.CALLED));
        entityManager.persist(FallImpact.open(other.getId(), "01j8zfall00000000000000002",
                1_765_500_302_000L, 1_765_500_302_000L, 1_765_500_302_000L, 2_770, FallImpact.Status.PENDING));
        entityManager.persist(LocationAccessLog.of(other.getId(), due.getId(), LocationAccessPath.REST_LAST,
                NOW.minusDays(40)));
        entityManager.persist(LocationAccessLog.of(other.getId(), recent.getId(), LocationAccessPath.REST_LAST,
                NOW.minusDays(20)));
        if (dueIsParticipant) {
            persistStudyRun(due);
        }
        entityManager.flush();
        return new Fixture(due, recent, other);
    }

    private void persistStudyRun(Member member) {
        StudyParticipation participation = entityManager.persist(StudyParticipation.of("STUDY-2026", "part-due",
                member, "IRB-v1", LocalDate.of(2026, 9, 20), Map.of(), null, null, null, null));
        entityManager.persist(StudyParticipationHistory.snapshotOf(
                participation, StudyParticipationHistoryType.REGISTERED));
        CollectionRun run = entityManager.persist(CollectionRun.builder()
                .runId("run-due").member(member).participation(participation).studyId("STUDY-2026")
                .participationId("part-due").protocolRef("PROTO-1").consentVersion("v1").collectionMode("research")
                .startedAtMs(1_760_000_000_000L).status(CollectionRunStatus.CLOSED).build());
        entityManager.persist(RunDeviceAssignment.builder()
                .assignmentId("asg-due").run(run).deviceId("watch-1").role("WATCH").wearSite("LEFT_WRIST")
                .assignedAtMs(1_760_000_000_000L).build());
        entityManager.persist(ClockMapping.builder()
                .clockMappingId("cm-shared").deviceId("watch-1").bootId("boot-1").anchorElapsedNs(1L)
                .anchorEpochMs(1_760_000_000_000L).uncertaintyMs(1.0).observedMinElapsedNs(1L).observedMaxElapsedNs(1L)
                .firstSeenAtMs(1L).lastSeenAtMs(1L).build());
        entityManager.persist(RunMarker.builder()
                .markerId("mk-due").run(run).kind("START").sourceElapsedNs(1L).tsMs(1_760_000_000_000L).source("WATCH")
                .sourceDeviceId("watch-1").clockMappingId("cm-shared").build());
        RunExport export = RunExport.builder().exportId("exp-due").runId("run-due")
                .status(RunExportStatus.QUEUED).requestedAtMs(1L).serverBuild("test").build();
        export.finish(EXPORT_KEY, 10L, "0".repeat(64), 2L);
        entityManager.persist(export);
    }

    private Member withdrawn(String phoneNumber, LocalDateTime withdrawnAt) {
        Member member = Member.createMember(MemberType.SENIOR, "시니어", phoneNumber);
        member.maskPersonalInfo();
        member.markWithdrawn(withdrawnAt);
        return entityManager.persist(member);
    }

    private long rows(String table) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }

    private long rowsOf(String table, String column, Member member) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + table + " WHERE " + column + " = ?", Long.class, member.getId());
    }

    private long albumsOf(Member member) {
        return rowsOf("album", "member_id", member);
    }

    private long commentsOnAlbumsOf(Member member) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM album_comment c JOIN album a ON c.album_id = a.album_id WHERE a.member_id = ?",
                Long.class, member.getId());
    }

    private LocalDateTime purgedAt(Member member) {
        return jdbcTemplate.queryForObject(
                "SELECT personal_data_purged_at FROM member WHERE id = ?", LocalDateTime.class, member.getId());
    }

    private String auditDetail(AdminAuditLog auditLog) {
        return jdbcTemplate.queryForObject(
                "SELECT detail FROM admin_audit_log WHERE audit_log_id = ?", String.class, auditLog.getId());
    }

    private DataPurgeLog log(String target) {
        return dataPurgeLogRepository.findAll().stream()
                .filter(row -> row.getTarget().equals(target)).findFirst().orElseThrow();
    }

    private Long logRows(String target) {
        return log(target).getTargetRows();
    }

    private record Fixture(Member due, Member recent, Member other) {
    }
}

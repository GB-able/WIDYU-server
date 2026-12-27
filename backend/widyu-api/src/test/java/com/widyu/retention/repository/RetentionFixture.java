package com.widyu.retention.repository;

import com.widyu.fcm.FcmCategory;
import com.widyu.fcm.FcmNotification;
import com.widyu.fcm.FcmOutbox;
import com.widyu.fcm.MemberFcmToken;
import com.widyu.fcm.NotificationType;
import com.widyu.followup.FollowupAnswer;
import com.widyu.followup.FollowupCard;
import com.widyu.followup.FollowupQ1;
import com.widyu.followup.FollowupQ2;
import com.widyu.heart.HeartRateEvent;
import com.widyu.heart.HeartRateStatus;
import com.widyu.incident.AnnotatorType;
import com.widyu.incident.EventOccurrence;
import com.widyu.incident.GuardianResponseType;
import com.widyu.incident.HelpNeed;
import com.widyu.incident.Incident;
import com.widyu.incident.IncidentGuardianResponse;
import com.widyu.incident.IncidentKind;
import com.widyu.incident.IncidentLabel;
import com.widyu.incident.IncidentResponseAttempt;
import com.widyu.incident.IncidentResponseValue;
import com.widyu.incident.LabelAnnotation;
import com.widyu.incident.ResponseAttemptOutcome;
import com.widyu.incident.ResponseVia;
import com.widyu.location.access.LocationAccessLog;
import com.widyu.location.access.LocationAccessPath;
import com.widyu.location.raw.LocationFix;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.sensor.SensorBatch;
import com.widyu.study.StudyParticipation;
import com.widyu.study.WithdrawalScope;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Map;

/** 보관 기간 건수 조회 테스트의 행 고정값. 테스트마다 바꾸는 값만 인자로 받는다. */
final class RetentionFixture {

    private RetentionFixture() {
    }

    static Member senior(String phoneNumber) {
        return Member.createMember(MemberType.SENIOR, "시니어", phoneNumber);
    }

    static StudyParticipation activeParticipation(Member member, String participationId) {
        return StudyParticipation.of("STUDY-2026", participationId, member, "IRB-v1",
                LocalDate.of(2026, 9, 20), Map.of(), null, null, null, null);
    }

    /** 그 날 끝낸 참여. 서명일은 종료일 반년 전으로 둔다(종료일은 서명일보다 앞설 수 없다). */
    static StudyParticipation endedParticipation(Member member, String participationId, LocalDate endedOn) {
        StudyParticipation participation = StudyParticipation.of("STUDY-2026", participationId, member, "IRB-v1",
                endedOn.minusMonths(6), Map.of(), null, null, null, null);
        participation.end(endedOn, endedOn);
        return participation;
    }

    static StudyParticipation deletionProcessedParticipation(Member member, String participationId) {
        StudyParticipation participation = activeParticipation(member, participationId);
        participation.withdraw(WithdrawalScope.ALL, null, LocalDateTime.of(2026, 10, 1, 0, 0));
        participation.markDeletionProcessed(LocalDateTime.of(2026, 10, 2, 0, 0));
        return participation;
    }

    static SensorBatch sensorBatch(Member member, String batchId) {
        return SensorBatch.builder()
                .batchId(batchId)
                .member(member)
                .stream("hr")
                .source("watch")
                .deviceId("watch-1")
                .sessionId("s-1")
                .seq(1L)
                .bootId("b1")
                .clockMappingId("cm-1")
                .anchorElapsedNs(1L)
                .anchorEpochMs(1L)
                .uncertaintyMs(2.0)
                .measuredAtStartMs(1L)
                .measuredAtEndMs(2L)
                .serverReceivedAtMs(3L)
                .acceptedAtMs(3L)
                .persistedAtMs(3L)
                .modelAvailableAtServerMs(3L)
                .onBody(true)
                .wearState("WORN_VALID")
                .qualityStatus("OK")
                .gyroBackfill(false)
                .isResend(false)
                .configMismatch(false)
                .s3Key("sensor/" + batchId + ".json")
                .byteSize(256)
                .payloadSha256("b".repeat(64))
                .build();
    }

    static HeartRateEvent heartRate(Member member, LocalDateTime measuredAt) {
        return HeartRateEvent.of(member, 72, measuredAt, HeartRateStatus.NORMAL, null, null);
    }

    static LocationFix locationFix(Long memberId, long seq, String reason) {
        return LocationFix.builder()
                .memberId(memberId).deviceId("ph-9c1").sessionId("s-2026").seq(seq)
                .tsMs(1_760_000_000_000L + seq).lat(37.55).lon(126.97).isMock(false).reason(reason)
                .serverReceivedAtMs(1L).acceptedAtMs(1L).persistedAtMs(1L)
                .payload("{}").payloadSha256("0".repeat(64))
                .build();
    }

    static FcmNotification notification(String eventId, LocalDateTime expiresAt) {
        return FcmNotification.builder().eventId(eventId).title("알림").expiresAt(expiresAt).build();
    }

    static MemberFcmToken fcmToken(Member member) {
        return MemberFcmToken.builder().member(member).token("token-retention").active(true).build();
    }

    static FcmOutbox outbox(MemberFcmToken token, FcmOutbox.State state) {
        LocalDateTime anyTime = LocalDateTime.of(2026, 10, 1, 0, 0);
        return FcmOutbox.builder()
                .recipientMember(token.getMember()).memberFcmToken(token).title("알림")
                .fcmCategory(FcmCategory.HEART_MESSAGE).state(state)
                .availableAt(anyTime).expiresAt(anyTime)
                .build();
    }

    /** 토큰 문자열은 유일해야 해서 한 테스트에 토큰이 둘 이상이면 이것을 쓴다. */
    static MemberFcmToken fcmToken(Member member, String token) {
        return MemberFcmToken.builder().member(member).token(token).active(true).build();
    }

    static Member guardian(String phoneNumber) {
        return Member.createMember(MemberType.GUARDIAN, "보호자", phoneNumber);
    }

    /** 알림 종류와 관련 회원(위급 알림이면 사건의 어르신)을 받는 발송 행. */
    static FcmOutbox typedOutbox(MemberFcmToken token, NotificationType type, Long relatedMemberId,
                                 FcmOutbox.State state) {
        LocalDateTime anyTime = LocalDateTime.of(2026, 10, 1, 0, 0);
        return FcmOutbox.builder()
                .recipientMember(token.getMember()).memberFcmToken(token).title("알림")
                .fcmCategory(FcmCategory.HEART_MESSAGE).notificationType(type).relatedMemberId(relatedMemberId)
                .state(state).availableAt(anyTime).expiresAt(anyTime)
                .build();
    }

    static LocationAccessLog accessLog(LocalDateTime accessedAt) {
        return LocationAccessLog.of(1L, 2L, LocationAccessPath.REST_LAST, accessedAt);
    }

    static FcmOutbox outboxFor(MemberFcmToken token, Long notificationId) {
        LocalDateTime anyTime = LocalDateTime.of(2026, 10, 1, 0, 0);
        return FcmOutbox.builder()
                .recipientMember(token.getMember()).memberFcmToken(token).title("알림")
                .fcmCategory(FcmCategory.HEART_MESSAGE).state(FcmOutbox.State.SENT)
                .availableAt(anyTime).expiresAt(anyTime).notificationId(notificationId)
                .build();
    }

    static Incident incident(String incidentRef, Long memberId) {
        return Incident.builder().incidentRef(incidentRef).memberId(memberId).kind(IncidentKind.HR_ANOMALY)
                .openedAtMs(1_760_000_000_000L).respondByMs(1_760_000_060_000L).build();
    }

    static FollowupCard followupCard(String incidentRef, Long memberId) {
        return FollowupCard.issue(incidentRef, memberId, "v1", 1_760_000_000_000L, 1_760_000_001_000L);
    }

    static FollowupAnswer followupAnswer(FollowupCard card) {
        return FollowupAnswer.of(card, FollowupQ1.YES, FollowupQ2.NOT_NEEDED, null, null, null,
                1_760_000_002_000L, 1_760_000_003_000L);
    }

    static LabelAnnotation labelAnnotation(IncidentLabel label) {
        return LabelAnnotation.of(label, AnnotatorType.HUMAN, 1L, null, "rubric-v1",
                EventOccurrence.PRESENT, HelpNeed.NOT_NEEDED, null, null, 1, null);
    }

    static IncidentResponseAttempt responseAttempt(Long incidentId) {
        return IncidentResponseAttempt.of(incidentId, IncidentResponseValue.OK, ResponseVia.WATCH, null,
                1_760_000_004_000L, ResponseAttemptOutcome.ACCEPTED);
    }

    static IncidentGuardianResponse guardianResponse(Long incidentId) {
        return IncidentGuardianResponse.of(incidentId, 2L, GuardianResponseType.ACKNOWLEDGED, 1_760_000_005_000L);
    }
}

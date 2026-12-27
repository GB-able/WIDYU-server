package com.widyu.fcm.dto.response;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.widyu.fcm.FcmCategory;
import com.widyu.fcm.FcmNotification;
import com.widyu.fcm.NotificationType;
import com.widyu.fcm.event.goal.dto.GoalAchievedEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class FcmNotificationResponseTest {

    @Test
    @DisplayName("알림 목록 응답은 탭 카테고리, 아이콘, 경로와 읽음 상태를 반환한다")
    void 알림_목록은_카테고리_아이콘_경로와_읽음_상태를_반환한다() {
        // given
        FcmNotification notification = FcmNotification.builder()
                .id(1465L)
                .fcmCategory(FcmCategory.ALBUM)
                .image("https://cdn.widyu.store/profile/123.png")
                .deepLink("/album")
                .isRead(false)
                .build();
        ObjectMapper mapper = new ObjectMapper();

        // when
        FcmNotificationResponse unread = FcmNotificationResponse.from(notification);
        JsonNode unreadJson = mapper.valueToTree(unread);
        notification.markAsRead();
        FcmNotificationResponse read = FcmNotificationResponse.from(notification);
        JsonNode readJson = mapper.valueToTree(read);

        // then
        assertThat(unreadJson.path("category").asText()).isEqualTo("ALBUM");
        assertThat(unreadJson.path("icon").asText()).isEqualTo("PROFILE");
        assertThat(unreadJson.path("image").asText())
                .isEqualTo("https://cdn.widyu.store/profile/123.png");
        assertThat(unreadJson.path("path").asText()).isEqualTo("/album");
        assertThat(unreadJson.path("isRead").asBoolean()).isFalse();
        assertThat(unreadJson.has("scheme")).isFalse();
        assertThat(readJson.path("isRead").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("저장 카테고리가 탭과 다른 알림을 변환하면 category에 그 알림이 속한 탭 값을 반환한다")
    void 저장_카테고리가_탭과_다른_알림을_변환하면_탭_값을_반환한다() {
        // given
        FcmNotification medicine = typed(NotificationType.MEDICATION_PROOF_MISSING, FcmCategory.MEDICINE_SCHEDULE);
        FcmNotification walk = typed(NotificationType.WALK_GOAL_UNMET, FcmCategory.WALK);
        FcmNotification achieved = typed(NotificationType.GOAL_ACHIEVED, FcmCategory.TARGET);
        FcmNotification emergency = typed(NotificationType.HEART_RATE_EMERGENCY, FcmCategory.HEART_MESSAGE);
        FcmNotification notice = typed(NotificationType.LOCATION_ACCESS_NOTICE, FcmCategory.LOCATION_NOTICE);
        FcmNotification heart = typed(NotificationType.HEART_MESSAGE_RECEIVED, FcmCategory.HEART_MESSAGE);
        FcmNotification legacyHealth = legacy(FcmCategory.HEALTH_SCHEDULE);
        FcmNotification legacyNotice = legacy(FcmCategory.LOCATION_NOTICE);
        FcmNotification legacyUnknown = legacy(null);

        // when / then
        assertThat(FcmNotificationResponse.from(medicine).category()).isEqualTo("GOAL");
        assertThat(FcmNotificationResponse.from(walk).category()).isEqualTo("GOAL");
        assertThat(FcmNotificationResponse.from(achieved).category()).isEqualTo("GOAL");
        assertThat(FcmNotificationResponse.from(emergency).category()).isEqualTo("LOCATION");
        assertThat(FcmNotificationResponse.from(notice).category()).isEqualTo("ETC");
        assertThat(FcmNotificationResponse.from(heart).category()).isEqualTo("MESSAGE");
        assertThat(FcmNotificationResponse.from(legacyHealth).category()).isEqualTo("GOAL");
        assertThat(FcmNotificationResponse.from(legacyNotice).category()).isEqualTo("ETC");
        assertThat(FcmNotificationResponse.from(legacyUnknown).category()).isEqualTo("ETC");
    }

    @Test
    @DisplayName("목표 달성 알림을 변환하면 eventId로 달성한 목표의 아이콘을 반환하고 알 수 없으면 사람 사진을 반환한다")
    void 목표_달성_알림을_변환하면_달성한_목표의_아이콘을_반환한다() {
        // given
        FcmNotification walk = achieved(GoalAchievedEvent.forWalk(1L, 10L, 30L).eventId());
        FcmNotification health = achieved(GoalAchievedEvent.forHealthSchedule(1L, 20L, 30L).eventId());
        FcmNotification medicine = achieved(GoalAchievedEvent.forMedicationDay(1L, 30L, 30L).eventId());
        FcmNotification unknown = achieved("8d7f1c2e-uuid");
        FcmNotification grouped = typed(NotificationType.GOALS_ACHIEVED_GROUPED, FcmCategory.TARGET);

        // when / then
        assertThat(FcmNotificationResponse.from(walk).icon()).isEqualTo("WALK");
        assertThat(FcmNotificationResponse.from(health).icon()).isEqualTo("HEALTH_SCHEDULE");
        assertThat(FcmNotificationResponse.from(medicine).icon()).isEqualTo("MEDICINE");
        assertThat(FcmNotificationResponse.from(unknown).icon()).isEqualTo("PROFILE");
        assertThat(FcmNotificationResponse.from(grouped).icon()).isEqualTo("PROFILE");
    }

    @Test
    @DisplayName("알림을 변환하면 종류별 배정 아이콘을 반환하고 종류 없는 옛 행은 저장 카테고리로 아이콘을 반환한다")
    void 알림을_변환하면_종류별_아이콘을_반환하고_옛_행은_저장_카테고리로_정한다() {
        // given
        FcmNotification emergency = typed(NotificationType.HEART_RATE_EMERGENCY, FcmCategory.HEART_MESSAGE);
        FcmNotification notice = typed(NotificationType.LOCATION_ACCESS_NOTICE, FcmCategory.LOCATION_NOTICE);
        FcmNotification upload = typed(NotificationType.ALBUM_UPLOAD_COMPLETE, FcmCategory.ALBUM);
        FcmNotification comment = typed(NotificationType.ALBUM_COMMENTED, FcmCategory.ALBUM);
        FcmNotification reminder = typed(NotificationType.MEDICATION_REMINDER_10, FcmCategory.MEDICINE_SCHEDULE);

        // when / then
        assertThat(FcmNotificationResponse.from(emergency).icon()).isEqualTo("HEART_DANGER");
        assertThat(FcmNotificationResponse.from(notice).icon()).isEqualTo("LOCATION");
        assertThat(FcmNotificationResponse.from(upload).icon()).isEqualTo("ALBUM");
        assertThat(FcmNotificationResponse.from(comment).icon()).isEqualTo("PROFILE");
        assertThat(FcmNotificationResponse.from(reminder).icon()).isEqualTo("MEDICINE");
        assertThat(FcmNotificationResponse.from(legacy(FcmCategory.MEDICINE_SCHEDULE)).icon()).isEqualTo("MEDICINE");
        assertThat(FcmNotificationResponse.from(legacy(FcmCategory.WALK)).icon()).isEqualTo("WALK");
        assertThat(FcmNotificationResponse.from(legacy(FcmCategory.HEALTH_SCHEDULE)).icon())
                .isEqualTo("HEALTH_SCHEDULE");
        assertThat(FcmNotificationResponse.from(legacy(FcmCategory.SAFE_ZONE)).icon()).isEqualTo("LOCATION");
        assertThat(FcmNotificationResponse.from(legacy(FcmCategory.LOCATION_NOTICE)).icon()).isEqualTo("LOCATION");
        assertThat(FcmNotificationResponse.from(legacy(FcmCategory.INCIDENT_SELF_CHECK)).icon())
                .isEqualTo("HEART_DANGER");
        assertThat(FcmNotificationResponse.from(legacy(FcmCategory.HEART_MESSAGE)).icon()).isEqualTo("PROFILE");
        assertThat(FcmNotificationResponse.from(legacy(FcmCategory.ALBUM)).icon()).isEqualTo("PROFILE");
        assertThat(FcmNotificationResponse.from(legacy(FcmCategory.TARGET)).icon()).isEqualTo("PROFILE");
        assertThat(FcmNotificationResponse.from(legacy(null)).icon()).isEqualTo("PROFILE");
    }

    private static FcmNotification typed(NotificationType type, FcmCategory category) {
        return FcmNotification.builder().id(1L).type(type).fcmCategory(category).eventId("event-1").build();
    }

    private static FcmNotification achieved(String eventId) {
        return FcmNotification.builder().id(1L).type(NotificationType.GOAL_ACHIEVED)
                .fcmCategory(FcmCategory.TARGET).eventId(eventId).build();
    }

    private static FcmNotification legacy(FcmCategory category) {
        return FcmNotification.builder().id(1L).fcmCategory(category).build();
    }
}

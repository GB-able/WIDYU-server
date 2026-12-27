package com.widyu.fcm;

/**
 * 알림 목록 항목의 아이콘 종류. 앱이 아이콘을 내장하고 이 값으로 고른다.
 * PROFILE이면 앱이 image(사람 사진)를 쓰고, 비어 있으면 기본 사진 아이콘을 쓴다(LLD-0195).
 */
public enum NotificationIcon {
    ALBUM,
    LOCATION,
    MEDICINE,
    WALK,
    HEALTH_SCHEDULE,
    HEART_DANGER,
    PROFILE;

    public static NotificationIcon of(FcmNotification notification) {
        NotificationType type = notification.getType();
        if (type == NotificationType.GOAL_ACHIEVED) {
            return ofAchievedGoal(notification.getEventId());
        }
        if (type != null) {
            return type.icon();
        }
        return ofLegacy(notification.getFcmCategory());
    }

    /** 목표 달성은 달성한 목표를 eventId로 읽는다. GoalAchievedEvent가 G01:W|H|M:<id>로 만든다. */
    private static NotificationIcon ofAchievedGoal(String eventId) {
        if (eventId == null) {
            return PROFILE;
        }
        if (eventId.startsWith("G01:W:")) {
            return WALK;
        }
        if (eventId.startsWith("G01:H:")) {
            return HEALTH_SCHEDULE;
        }
        if (eventId.startsWith("G01:M:")) {
            return MEDICINE;
        }
        return PROFILE;
    }

    /** 종류가 없는 옛 행은 저장 카테고리로 정한다. */
    private static NotificationIcon ofLegacy(FcmCategory category) {
        if (category == null) {
            return PROFILE;
        }
        return switch (category) {
            case MEDICINE_SCHEDULE -> MEDICINE;
            case WALK -> WALK;
            case HEALTH_SCHEDULE -> HEALTH_SCHEDULE;
            case SAFE_ZONE, LOCATION_NOTICE -> LOCATION;
            case INCIDENT_SELF_CHECK -> HEART_DANGER;
            default -> PROFILE;
        };
    }
}

package com.widyu.fcm;

import static com.widyu.fcm.NotificationContracts.IdKind.ALBUM_ID;
import static com.widyu.fcm.NotificationContracts.IdKind.COMMENT_ID;
import static com.widyu.fcm.NotificationContracts.IdKind.DECISION_ID;
import static com.widyu.fcm.NotificationContracts.IdKind.FOLLOWUP_CARD_ID;
import static com.widyu.fcm.NotificationContracts.IdKind.HEALTH_SCHEDULE_ID;
import static com.widyu.fcm.NotificationContracts.IdKind.INCIDENT_REF;
import static com.widyu.fcm.NotificationContracts.IdKind.MEDICINE_SCHEDULE_ID;
import static com.widyu.fcm.NotificationContracts.IdKind.MEMBER_ID;
import static com.widyu.fcm.NotificationContracts.IdKind.MIXED;
import static com.widyu.fcm.NotificationContracts.IdKind.NONE;
import static com.widyu.fcm.NotificationContracts.Recipient.GUARDIAN;
import static com.widyu.fcm.NotificationContracts.Recipient.SENIOR;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 서버와 두 앱(위듀=SENIOR, 위듀케어=GUARDIAN)이 FCM data로 주고받는 계약(LLD-0198).
 * 딥링크, 전달 방식, 표시, 우선순위는 {@link NotificationType}에 있으므로 여기에는 받는 앱과 알림 고유 키만 적는다.
 * 모든 알림에 붙는 공통 키는 {@link #ENVELOPE}에 한 번만 적는다. 값은 2026-11-30 develop(d3cbea2f)의 생산 코드를 읽어 채웠다.
 */
public final class NotificationContracts {

    public enum Recipient { SENIOR, GUARDIAN }

    /** REQUIRED=모든 정상 생산 경로에 있음, OPTIONAL=넣을 수 있으나 앱이 기대하면 안 됨, CONDITIONAL=일부 경로에서만 있음(condition에 설명). */
    public enum Presence { REQUIRED, OPTIONAL, CONDITIONAL }

    /** 키 값이 어느 엔티티의 ID인가. seniorId는 시니어 Member.id이고 SeniorProfile.id가 아니다. */
    public enum IdKind {
        NONE, MEMBER_ID, INCIDENT_REF, ALBUM_ID, COMMENT_ID, MEDICINE_SCHEDULE_ID, HEALTH_SCHEDULE_ID,
        FOLLOWUP_CARD_ID, DECISION_ID,
        /** 한 키에 여러 엔티티 ID가 섞인다. condition에 구분 방법을 적는다. */
        MIXED
    }

    /** 봉투 키가 어느 단계에서 생기는가. ENQUEUE=FcmOutboxService 접수 시 dataForEnqueue, TRANSPORT=FcmHttpTransport 전송 직전. */
    public enum Stage { ENQUEUE, TRANSPORT }

    /**
     * only가 null이면 받는 앱 모두에 적용한다. 값이 있으면 그 앱 수신에만 요구하는 키이고,
     * 다른 앱에 실려도 그 앱이 읽지 않는 추가 키라 위반으로 보지 않는다(검증기는 누락과 형식만 본다).
     */
    public record KeyRule(Presence presence, IdKind idKind, String condition, Recipient only) {
    }

    public record EnvelopeRule(Presence presence, Stage stage, String condition) {
    }

    /**
     * deepLinks는 받는 앱의 최종 딥링크가 NotificationType 템플릿과 다를 때만 적는다(생산자가 GuardianDeepLinks 등으로 덮어쓰는 경우).
     * 값이 여럿이면 그중 하나여야 한다. appMustHandle은 기본 규칙(MODAL 표시, DATA_ONLY) 밖에서 앱이 반드시 처리해야 하는 알림만 true로 적는다.
     */
    public record NotificationContract(Set<Recipient> recipients, Map<String, KeyRule> keys,
                                       Map<Recipient, Set<String>> deepLinks, boolean appMustHandle) {
    }

    public static final Map<String, EnvelopeRule> ENVELOPE = Map.of(
            "notificationType", new EnvelopeRule(Presence.REQUIRED, Stage.ENQUEUE, null),
            "eventId", new EnvelopeRule(Presence.REQUIRED, Stage.ENQUEUE, null),
            "deepLink", new EnvelopeRule(Presence.REQUIRED, Stage.ENQUEUE,
                    "딥링크 템플릿이 없는 알림만 빈 문자열. 자리표시자를 못 채워 빈 문자열이 되면 위반"),
            "notificationId", new EnvelopeRule(Presence.CONDITIONAL, Stage.TRANSPORT,
                    "PUSH_AND_CENTER 알림에만 있고 다른 전달 방식에는 없어야 한다. DB 장애 저하 경로는 행이 없어 생략"),
            "deliveryId", new EnvelopeRule(Presence.CONDITIONAL, Stage.TRANSPORT,
                    "CRITICAL이고 DATA_ONLY가 아닌 outbox 발송일 때"),
            "sentAt", new EnvelopeRule(Presence.REQUIRED, Stage.TRANSPORT, null));

    /**
     * 이슈로 고칠 때까지 strict 모드에서도 예외를 내지 않는 알려진 위반. 값은 이슈 번호.
     * 키는 "경로:타입:규칙"이고, 경로 untyped는 DTO 타입 없이 data에만 타입을 실은 푸시, typed는 타입이 있는 푸시다.
     * 같은 타입의 정상 경로에서 같은 위반이 나면 면제하지 않는다.
     */
    // #1198(낙상 본인확인 타입과 사건 ID), #1200(보호자 건강 일정 딥링크)은 고쳐져 지웠다.
    // 고친 위반을 남겨 두면 같은 회귀가 strict 검사를 통과하므로 고치는 PR에서 함께 지운다.
    public static final Map<String, String> KNOWN_VIOLATIONS = Map.of();

    private static final Map<NotificationType, NotificationContract> CONTRACTS = new EnumMap<>(NotificationType.class);

    static {
        Set<Recipient> both = Set.of(SENIOR, GUARDIAN);
        Set<Recipient> senior = Set.of(SENIOR);
        Set<Recipient> guardian = Set.of(GUARDIAN);
        String seniorActorOnly = "행위자가 시니어일 때만(행위자 Member.id)";

        put(NotificationType.ALBUM_UPLOAD_COMPLETE, both, req("entityId", ALBUM_ID));
        put(NotificationType.ALBUM_CREATED, both, req("entityId", ALBUM_ID),
                condFor(GUARDIAN, "seniorId", MEMBER_ID, seniorActorOnly));
        put(NotificationType.ALBUM_COMMENTED, both, req("entityId", ALBUM_ID), req("commentId", COMMENT_ID),
                condFor(GUARDIAN, "seniorId", MEMBER_ID, seniorActorOnly));
        put(NotificationType.ALBUM_REPLIED, both, req("entityId", ALBUM_ID), req("commentId", COMMENT_ID),
                condFor(GUARDIAN, "seniorId", MEMBER_ID, seniorActorOnly));
        put(NotificationType.ALBUM_LIKED, both, req("entityId", ALBUM_ID));
        put(NotificationType.ALBUM_UNLOCKED, guardian, req("entityId", ALBUM_ID), req("seniorId", MEMBER_ID),
                cond("seniorDisplayName", NONE, "시니어 이름이 있을 때만. 없으면 대체 문구로 보내고 키를 뺀다(LLD-0066 6절)"),
                rule("remainingLockedCount", Presence.OPTIONAL, NONE,
                        "앱은 푸시 data로 읽지 않는다. 알림센터 목록은 알림 행의 remaining_locked_count 컬럼에서 읽는다"));
        put(NotificationType.ALBUM_ALL_VIEWED, guardian, req("seniorId", MEMBER_ID));
        put(NotificationType.ALBUM_OPENED_BY_SENIOR, senior, req("entityId", ALBUM_ID));
        // 위듀케어는 /post?postId= 를 /post/<id> 로 바꿔 연다.
        deepLink(NotificationType.ALBUM_UPLOAD_COMPLETE, GUARDIAN, "/post?postId={entityId}");
        deepLink(NotificationType.ALBUM_CREATED, GUARDIAN, "/post?postId={entityId}");
        deepLink(NotificationType.ALBUM_COMMENTED, GUARDIAN, "/post?postId={entityId}&commentId={commentId}");
        deepLink(NotificationType.ALBUM_REPLIED, GUARDIAN, "/post?postId={entityId}&commentId={commentId}");
        deepLink(NotificationType.ALBUM_LIKED, GUARDIAN, "/post?postId={entityId}");

        put(NotificationType.MEDICATION_REMINDER_10, senior, req("entityId", MEDICINE_SCHEDULE_ID), req("revision", NONE));
        put(NotificationType.MEDICATION_REMINDER_20, senior, req("entityId", MEDICINE_SCHEDULE_ID), req("revision", NONE));
        put(NotificationType.MEDICATION_PROOF_MISSING, guardian, req("entityId", MEDICINE_SCHEDULE_ID),
                req("seniorId", MEMBER_ID), req("revision", NONE));
        put(NotificationType.MEDICATION_SCHEDULE_CREATED, senior, medicineScheduleChange());
        put(NotificationType.MEDICATION_SCHEDULE_CHANGED, senior, medicineScheduleChange());
        put(NotificationType.MEDICATION_SCHEDULE_DELETED, senior, medicineScheduleChange());
        put(NotificationType.MEDICATION_SCHEDULE_SYNC, senior, req("revision", NONE));

        put(NotificationType.HEALTH_SCHEDULE_UPCOMING, both, req("entityId", HEALTH_SCHEDULE_ID),
                reqFor(GUARDIAN, "seniorId", MEMBER_ID), req("inAppTitle", NONE), req("inAppBody", NONE));
        // 위듀케어는 딥링크의 seniorId로 목표 화면의 시니어를 고른다.
        // 알려진 위반: 보호자에게 템플릿 /goal 그대로 보내 다른 시니어 화면이 열릴 수 있다(#1200).
        deepLink(NotificationType.HEALTH_SCHEDULE_UPCOMING, GUARDIAN, "/goal?seniorId={seniorId}");
        put(NotificationType.HEALTH_SCHEDULE_CREATED, senior, req("entityId", HEALTH_SCHEDULE_ID),
                req("actorDisplayName", NONE));
        put(NotificationType.HEALTH_SCHEDULE_UPDATED, senior, req("entityId", HEALTH_SCHEDULE_ID),
                req("actorDisplayName", NONE));
        put(NotificationType.HEALTH_SCHEDULE_DELETED, senior, req("entityId", HEALTH_SCHEDULE_ID),
                req("actorDisplayName", NONE));

        put(NotificationType.WALK_GOAL_UNMET, senior);
        put(NotificationType.WALK_GOAL_CHANGED, senior, req("actorDisplayName", NONE));
        put(NotificationType.WALK_DATA_SYNC, senior);
        put(NotificationType.GOAL_ACHIEVED, both,
                rule("entityId", Presence.REQUIRED, MIXED,
                        "걷기 walk.id, 건강 일정 health_schedule.id, 복약 medication_proof.id. eventId 접두사 G01:W/H/M로 구분"),
                req("seniorId", MEMBER_ID));
        deepLink(NotificationType.GOAL_ACHIEVED, GUARDIAN, "/goal/walk?seniorId={seniorId}",
                "/goal/hospital?seniorId={seniorId}", "/goal/medicine?seniorId={seniorId}");
        put(NotificationType.GOALS_ACHIEVED_GROUPED, both, req("seniorId", MEMBER_ID));
        deepLink(NotificationType.GOALS_ACHIEVED_GROUPED, GUARDIAN, "/goal?seniorId={seniorId}");
        // 포인트는 시니어 프로필에 쌓인다. 알림센터 전용이고 지금 생산하는 코드가 없다.
        put(NotificationType.POINT_EARNED, senior);
        put(NotificationType.POINT_USED, senior);

        put(NotificationType.HEART_MESSAGE_RECEIVED, both, req("actorDisplayName", NONE), req("inAppTitle", NONE),
                req("inAppBody", NONE));
        put(NotificationType.CHEER_MESSAGE_RECEIVED, both, req("actorDisplayName", NONE), req("inAppTitle", NONE),
                req("inAppBody", NONE));

        // 본인확인 화면은 BANNER 표시지만 앱이 반드시 처리해야 한다. 앱은 entityId가 없으면 화면을 열지 못한다.
        // 알려진 위반: 낙상 경로가 타입 없이 보내 entityId가 빠진다(#1198).
        put(NotificationType.SAFETY_SELF_CHECK, senior, req("entityId", INCIDENT_REF));
        mustHandle(NotificationType.SAFETY_SELF_CHECK);
        // DB 장애 저하 경로는 사건 행을 만들지 못해 사건 키를 싣지 못한다.
        // 위듀케어는 entityId가 없으면 위급 화면은 띄우지만 확인 기록과 같은 사건 합치기를 하지 못한다.
        String normalPathOnly = "정상 경로에만. DB 장애 저하 경로는 사건 행이 없어 싣지 못한다";
        put(NotificationType.HEART_RATE_EMERGENCY, guardian, req("seniorId", MEMBER_ID),
                cond("entityId", INCIDENT_REF, normalPathOnly),
                cond("safetyEventId", INCIDENT_REF, normalPathOnly),
                cond("deliveryStage", NONE, normalPathOnly + ". INITIAL_ALERT 또는 SECOND_ALERT"),
                cond("seniorName", NONE,
                        "정상 경로와 이름이 있는 저하 스냅샷에는 항상. 이름 없는 스냅샷에서만 생략하고 앱은 '어르신'으로 표시"),
                cond("decisionId", DECISION_ID, "정상 경로이고 배치 판정으로 만든 사건일 때만"));
        put(NotificationType.SELF_HELP_REQUESTED, guardian, req("entityId", INCIDENT_REF), req("seniorId", MEMBER_ID),
                req("safetyEventId", INCIDENT_REF), req("deliveryStage", NONE), req("seniorName", NONE));
        // 넘어짐 사건은 늘 판정에서 열려 decisionId가 있다. 저하 경로가 없어 모든 키가 늘 실린다(LLD-0223).
        put(NotificationType.FALL_EMERGENCY, guardian, req("entityId", INCIDENT_REF), req("seniorId", MEMBER_ID),
                req("safetyEventId", INCIDENT_REF), req("deliveryStage", NONE), req("seniorName", NONE),
                req("decisionId", DECISION_ID));
        put(NotificationType.SELF_HELP_REQUEST_CANCELLED, guardian, req("entityId", INCIDENT_REF),
                req("seniorId", MEMBER_ID));
        put(NotificationType.SAFETY_SENIOR_OK_NOTICE_HEART, guardian, req("entityId", INCIDENT_REF),
                req("seniorId", MEMBER_ID));
        put(NotificationType.SAFE_ZONE_EXITED, guardian, req("seniorId", MEMBER_ID));
        put(NotificationType.SAFE_ZONE_ENTERED, guardian, req("seniorId", MEMBER_ID));

        put(NotificationType.FAMILY_LEADER_CHANGED, both);
        deepLink(NotificationType.FAMILY_LEADER_CHANGED, SENIOR, "/my/management");
        put(NotificationType.LOCATION_ACCESS_NOTICE, senior);
        put(NotificationType.LOCATION_ACCESS_DIGEST, senior);
        put(NotificationType.FOLLOWUP_SURVEY_REQUESTED, senior, req("entityId", FOLLOWUP_CARD_ID));
        // 어르신 탈퇴 알림. 어르신 화면이 없어져 딥링크와 식별 키 없이 가족 보호자에게 보낸다(LLD-0186).
        put(NotificationType.SENIOR_WITHDRAWN, guardian);
    }

    private NotificationContracts() {
    }

    /** 계약이 없는 타입이면 null. 완전성 테스트가 모든 타입에 계약이 있음을 보장한다. */
    public static NotificationContract of(NotificationType type) {
        return CONTRACTS.get(type);
    }

    /** DTO 타입이 비어도 data의 notificationType이 등록 타입이면 앱은 그 타입으로 처리하므로 그 타입으로 본다. 둘 다 아니면 null(레거시). */
    public static NotificationType resolve(NotificationType dtoType, Map<String, String> data) {
        if (dtoType != null) {
            return dtoType;
        }
        String name = data.get("notificationType");
        if (name == null) {
            // 배포 전 outbox 행의 옛 type 키(LLD-0109). 전송기가 notificationType으로 옮기는 규칙과 맞춘다.
            name = data.get("type");
        }
        for (NotificationType type : NotificationType.values()) {
            if (type.name().equals(name)) {
                return type;
            }
        }
        return null;
    }

    /**
     * 런타임에 판단할 수 있는 계약 위반 규칙(missing:키, format:키, blank:deepLink, unexpected:notificationId, recipient:앱).
     * format은 ID 키의 형식만 본다(숫자, inc- 접두). 어느 엔티티의 ID인지는 DB를 보지 않고는 모르므로 생성 경로 테스트가 본다.
     * recipient가 null이면(전송 단계) 앱 전용 키와 받는 앱 판단을 하지 않는다.
     * 조건부 키, ID 의미, 딥링크 최종 값은 경로를 알아야 해서 생성 경로 테스트가 본다(LLD-0198 5.3).
     */
    public static List<String> violations(NotificationType type, Recipient recipient, Stage stage,
                                          Map<String, String> data) {
        NotificationContract contract = CONTRACTS.get(type);
        List<String> rules = new ArrayList<>();
        if (recipient != null && !contract.recipients().contains(recipient)) {
            rules.add("recipient:" + recipient);
        }
        for (Map.Entry<String, EnvelopeRule> envelope : ENVELOPE.entrySet()) {
            String key = envelope.getKey();
            EnvelopeRule rule = envelope.getValue();
            if (rule.presence() != Presence.REQUIRED || rule.stage().compareTo(stage) > 0) {
                continue;
            }
            String value = data.get(key);
            if (value == null) {
                rules.add("missing:" + key);
            } else if (value.isBlank() && (!"deepLink".equals(key) || needsDeepLink(type, recipient))) {
                rules.add("blank:" + key);
            }
        }
        if (stage == Stage.TRANSPORT && data.containsKey("notificationId")
                && type.deliveryMode() != DeliveryMode.PUSH_AND_CENTER) {
            rules.add("unexpected:notificationId");
        }
        for (Map.Entry<String, KeyRule> key : contract.keys().entrySet()) {
            KeyRule rule = key.getValue();
            // 앱 전용 키는 그 앱 수신에서만 본다. 받는 앱을 모르는 전송 단계에서는 접수 단계 검사에 맡긴다.
            if (rule.only() != null && rule.only() != recipient) {
                continue;
            }
            String value = data.get(key.getKey());
            if (isBlank(value)) {
                if (rule.presence() == Presence.REQUIRED) {
                    rules.add("missing:" + key.getKey());
                } else if (data.containsKey(key.getKey())) {
                    // 조건부 키는 생략만 허용한다. 키를 실었다면 null, 빈 값, 공백은 ID 종류와 상관없이 위반이다.
                    rules.add("format:" + key.getKey());
                }
            } else if (!formatOk(rule.idKind(), value)) {
                rules.add("format:" + key.getKey());
            }
        }
        return rules;
    }

    // ponytail: 판정 ID는 dec-, degraded: 두 형식이라 형식을 보지 않는다. 형식이 하나로 정해지면 더한다.
    private static boolean formatOk(IdKind idKind, String value) {
        if (idKind == IdKind.NONE || idKind == IdKind.DECISION_ID) {
            return true;
        }
        if (idKind == IdKind.INCIDENT_REF) {
            return value.startsWith("inc-");
        }
        return !value.isEmpty() && value.chars().allMatch(Character::isDigit);
    }

    private static boolean needsDeepLink(NotificationType type, Recipient recipient) {
        if (recipient != null) {
            return !deepLinks(type, recipient).isEmpty();
        }
        return CONTRACTS.get(type).recipients().stream().noneMatch(r -> deepLinks(type, r).isEmpty());
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** 받는 앱이 받아야 하는 최종 딥링크 후보. 비어 있으면 목적지가 없는 알림이라 deepLink는 빈 문자열이다. */
    public static Set<String> deepLinks(NotificationType type, Recipient recipient) {
        Set<String> override = CONTRACTS.get(type).deepLinks().get(recipient);
        if (override != null) {
            return override;
        }
        if (type.deepLinkTemplate() == null) {
            return Set.of();
        }
        return Set.of(type.deepLinkTemplate());
    }

    /** 앱이 이 타입을 반드시 알아야 하는가: 계약에 명시했거나, MODAL 표시이거나, DATA_ONLY 전달이다. */
    public static boolean appMustHandle(NotificationType type) {
        return CONTRACTS.get(type).appMustHandle()
                || "MODAL".equals(type.foregroundPresentation())
                || type.deliveryMode() == DeliveryMode.DATA_ONLY;
    }

    private static Map.Entry<String, KeyRule>[] medicineScheduleChange() {
        return array(req("entityId", MEDICINE_SCHEDULE_ID), req("revision", NONE), req("actorDisplayName", NONE),
                req("effectiveFromDate", NONE));
    }

    @SafeVarargs
    private static Map.Entry<String, KeyRule>[] array(Map.Entry<String, KeyRule>... entries) {
        return entries;
    }

    @SafeVarargs
    private static void put(NotificationType type, Set<Recipient> recipients, Map.Entry<String, KeyRule>... keys) {
        CONTRACTS.put(type, contract(recipients, keys));
    }

    @SafeVarargs
    private static NotificationContract contract(Set<Recipient> recipients, Map.Entry<String, KeyRule>... keys) {
        return new NotificationContract(recipients, Map.ofEntries(keys), Map.of(), false);
    }

    private static void deepLink(NotificationType type, Recipient recipient, String... patterns) {
        CONTRACTS.computeIfPresent(type, (t, c) -> {
            Map<Recipient, Set<String>> links = new EnumMap<>(Recipient.class);
            links.putAll(c.deepLinks());
            links.put(recipient, Set.of(patterns));
            return new NotificationContract(c.recipients(), c.keys(), Map.copyOf(links), c.appMustHandle());
        });
    }

    private static void mustHandle(NotificationType type) {
        CONTRACTS.computeIfPresent(type,
                (t, c) -> new NotificationContract(c.recipients(), c.keys(), c.deepLinks(), true));
    }

    private static Map.Entry<String, KeyRule> req(String key, IdKind idKind) {
        return rule(key, Presence.REQUIRED, idKind, null);
    }

    private static Map.Entry<String, KeyRule> reqFor(Recipient only, String key, IdKind idKind) {
        return Map.entry(key, new KeyRule(Presence.REQUIRED, idKind, null, only));
    }

    private static Map.Entry<String, KeyRule> condFor(Recipient only, String key, IdKind idKind, String condition) {
        return Map.entry(key, new KeyRule(Presence.CONDITIONAL, idKind, condition, only));
    }

    private static Map.Entry<String, KeyRule> cond(String key, IdKind idKind, String condition) {
        return rule(key, Presence.CONDITIONAL, idKind, condition);
    }

    private static Map.Entry<String, KeyRule> rule(String key, Presence presence, IdKind idKind, String condition) {
        return Map.entry(key, new KeyRule(presence, idKind, condition, null));
    }
}

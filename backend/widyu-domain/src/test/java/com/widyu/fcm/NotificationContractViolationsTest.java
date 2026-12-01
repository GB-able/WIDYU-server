package com.widyu.fcm;

import static org.assertj.core.api.Assertions.assertThat;

import com.widyu.fcm.NotificationContracts.KeyRule;
import com.widyu.fcm.NotificationContracts.Presence;
import com.widyu.fcm.NotificationContracts.Recipient;
import com.widyu.fcm.NotificationContracts.Stage;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class NotificationContractViolationsTest {

    @ParameterizedTest
    @EnumSource(NotificationType.class)
    @DisplayName("계약대로 만든 payload를 받는 앱마다 검사하면 접수와 전송 단계 모두 위반이 없다")
    void 계약대로_만든_payload를_검사하면_위반이_없다(NotificationType type) {
        for (Recipient recipient : NotificationContracts.of(type).recipients()) {
            // given
            Map<String, String> enqueued = payload(type, recipient);
            Map<String, String> sent = new HashMap<>(enqueued);
            sent.put("sentAt", "2026-11-30T00:00:00Z");
            if (type.deliveryMode() == DeliveryMode.PUSH_AND_CENTER) {
                sent.put("notificationId", "1");
            }

            // when
            List<String> atEnqueue = NotificationContracts.violations(type, recipient, Stage.ENQUEUE, enqueued);
            List<String> atTransport = NotificationContracts.violations(type, null, Stage.TRANSPORT, sent);

            // then
            assertThat(atEnqueue).as(type + " " + recipient).isEmpty();
            assertThat(atTransport).as(type + " " + recipient).isEmpty();
        }
    }

    @Test
    @DisplayName("접수 단계에서 전송 때 붙는 봉투 키가 없으면 위반으로 보지 않는다")
    void 접수_단계에서_전송_봉투_키가_없으면_위반이_아니다() {
        // given
        Map<String, String> data = payload(NotificationType.ALBUM_LIKED, Recipient.SENIOR);

        // when
        List<String> atEnqueue = NotificationContracts.violations(
                NotificationType.ALBUM_LIKED, Recipient.SENIOR, Stage.ENQUEUE, data);
        List<String> atTransport = NotificationContracts.violations(
                NotificationType.ALBUM_LIKED, null, Stage.TRANSPORT, data);

        // then
        assertThat(atEnqueue).isEmpty();
        assertThat(atTransport).containsExactly("missing:sentAt");
    }

    @Test
    @DisplayName("필수 키가 없거나 비어 있으면 키 이름으로 위반을 반환한다")
    void 필수_키가_없거나_비어_있으면_위반을_반환한다() {
        // given
        Map<String, String> missing = payload(NotificationType.SAFE_ZONE_EXITED, Recipient.GUARDIAN);
        missing.remove("seniorId");
        Map<String, String> blank = payload(NotificationType.SAFE_ZONE_EXITED, Recipient.GUARDIAN);
        blank.put("seniorId", " ");

        // when
        List<String> missingRules = NotificationContracts.violations(
                NotificationType.SAFE_ZONE_EXITED, Recipient.GUARDIAN, Stage.ENQUEUE, missing);
        List<String> blankRules = NotificationContracts.violations(
                NotificationType.SAFE_ZONE_EXITED, Recipient.GUARDIAN, Stage.ENQUEUE, blank);

        // then
        assertThat(missingRules).containsExactly("missing:seniorId");
        assertThat(blankRules).containsExactly("missing:seniorId");
    }

    @Test
    @DisplayName("조건부 키가 없으면 런타임에서는 위반으로 보지 않는다")
    void 조건부_키가_없으면_런타임_위반이_아니다() {
        // given: 저하 경로처럼 사건 키가 없는 심박 위급
        Map<String, String> data = payload(NotificationType.HEART_RATE_EMERGENCY, Recipient.GUARDIAN);

        // when
        List<String> rules = NotificationContracts.violations(
                NotificationType.HEART_RATE_EMERGENCY, Recipient.GUARDIAN, Stage.ENQUEUE, data);

        // then
        assertThat(data).doesNotContainKeys("entityId", "seniorName");
        assertThat(rules).isEmpty();
    }

    @Test
    @DisplayName("보호자 전용 필수 키는 보호자 수신에서만 요구하고 받는 앱을 모르는 전송 단계에서는 요구하지 않는다")
    void 보호자_전용_키는_보호자_수신에서만_요구한다() {
        // given
        Map<String, String> data = payload(NotificationType.HEALTH_SCHEDULE_UPCOMING, Recipient.SENIOR);
        data.put("sentAt", "2026-11-30T00:00:00Z");
        data.put("notificationId", "1");

        // when
        List<String> toSenior = NotificationContracts.violations(
                NotificationType.HEALTH_SCHEDULE_UPCOMING, Recipient.SENIOR, Stage.ENQUEUE, data);
        List<String> toGuardian = NotificationContracts.violations(
                NotificationType.HEALTH_SCHEDULE_UPCOMING, Recipient.GUARDIAN, Stage.ENQUEUE, data);
        List<String> atTransport = NotificationContracts.violations(
                NotificationType.HEALTH_SCHEDULE_UPCOMING, null, Stage.TRANSPORT, data);

        // then
        assertThat(toSenior).isEmpty();
        assertThat(toGuardian).containsExactly("missing:seniorId");
        assertThat(atTransport).isEmpty();
    }

    @Test
    @DisplayName("목적지가 없는 알림은 빈 딥링크가 정상이고 목적지가 있는 알림은 빈 딥링크가 위반이다")
    void 목적지_유무에_따라_빈_딥링크를_판정한다() {
        // given
        Map<String, String> sync = payload(NotificationType.WALK_DATA_SYNC, Recipient.SENIOR);
        Map<String, String> zone = payload(NotificationType.SAFE_ZONE_EXITED, Recipient.GUARDIAN);
        zone.put("deepLink", "");

        // when
        List<String> syncRules = NotificationContracts.violations(
                NotificationType.WALK_DATA_SYNC, Recipient.SENIOR, Stage.ENQUEUE, sync);
        List<String> zoneRules = NotificationContracts.violations(
                NotificationType.SAFE_ZONE_EXITED, Recipient.GUARDIAN, Stage.ENQUEUE, zone);

        // then
        assertThat(sync.get("deepLink")).isEmpty();
        assertThat(syncRules).isEmpty();
        assertThat(zoneRules).containsExactly("blank:deepLink");
    }

    @Test
    @DisplayName("알림센터 행이 없어야 하는 알림에 notificationId가 실리면 위반을 반환한다")
    void 푸시_전용_알림에_notificationId가_실리면_위반이다() {
        // given
        Map<String, String> data = payload(NotificationType.SAFETY_SELF_CHECK, Recipient.SENIOR);
        data.put("sentAt", "2026-11-30T00:00:00Z");
        data.put("notificationId", "7");

        // when
        List<String> rules = NotificationContracts.violations(
                NotificationType.SAFETY_SELF_CHECK, null, Stage.TRANSPORT, data);

        // then
        assertThat(rules).containsExactly("unexpected:notificationId");
    }

    @Test
    @DisplayName("받지 않는 앱에 알림을 접수하면 받는 앱 위반을 반환한다")
    void 받지_않는_앱에_접수하면_위반이다() {
        // given
        Map<String, String> data = payload(NotificationType.SAFE_ZONE_EXITED, Recipient.GUARDIAN);

        // when
        List<String> rules = NotificationContracts.violations(
                NotificationType.SAFE_ZONE_EXITED, Recipient.SENIOR, Stage.ENQUEUE, data);

        // then
        assertThat(rules).containsExactly("recipient:SENIOR");
    }

    @Test
    @DisplayName("DTO 타입이 비어도 data에 등록 타입(옛 type 키 포함)이 있으면 그 타입으로 판정하고 둘 다 없으면 레거시로 본다")
    void data의_등록_타입으로_계약을_찾는다() {
        // given
        Map<String, String> fallPath = Map.of("notificationType", "SAFETY_SELF_CHECK");
        Map<String, String> legacy = Map.of("notificationType", "MEDICATION_ON_TIME");

        // when
        NotificationType resolved = NotificationContracts.resolve(null, fallPath);
        NotificationType none = NotificationContracts.resolve(null, legacy);
        NotificationType oldKey = NotificationContracts.resolve(null, Map.of("type", "HEALTH_SCHEDULE_UPCOMING"));
        List<String> rules = NotificationContracts.violations(resolved, Recipient.SENIOR, Stage.ENQUEUE, fallPath);

        // then
        assertThat(resolved).isEqualTo(NotificationType.SAFETY_SELF_CHECK);
        assertThat(none).isNull();
        assertThat(oldKey).isEqualTo(NotificationType.HEALTH_SCHEDULE_UPCOMING);
        assertThat(rules).containsExactlyInAnyOrder("missing:eventId", "missing:deepLink", "missing:entityId");
    }

    @Test
    @DisplayName("ID 키의 형식이 종류와 다르면 형식 위반을 반환한다")
    void ID_키의_형식이_다르면_형식_위반을_반환한다() {
        // given
        Map<String, String> zone = payload(NotificationType.SAFE_ZONE_EXITED, Recipient.GUARDIAN);
        zone.put("seniorId", "abc");
        Map<String, String> heart = payload(NotificationType.HEART_RATE_EMERGENCY, Recipient.GUARDIAN);
        heart.put("entityId", "42");

        // when
        List<String> zoneRules = NotificationContracts.violations(
                NotificationType.SAFE_ZONE_EXITED, Recipient.GUARDIAN, Stage.ENQUEUE, zone);
        List<String> heartRules = NotificationContracts.violations(
                NotificationType.HEART_RATE_EMERGENCY, Recipient.GUARDIAN, Stage.ENQUEUE, heart);

        // then: 조건부 키도 값이 있으면 형식을 본다
        assertThat(zoneRules).containsExactly("format:seniorId");
        assertThat(heartRules).containsExactly("format:entityId");
    }

    @Test
    @DisplayName("조건부 ID 키는 생략만 허용하고, 실었다면 빈 값과 공백도 형식 위반이다")
    void 조건부_ID_키에_빈_값을_실으면_형식_위반이다() {
        // given
        Map<String, String> omitted = payload(NotificationType.HEART_RATE_EMERGENCY, Recipient.GUARDIAN);
        omitted.remove("entityId");
        Map<String, String> empty = payload(NotificationType.HEART_RATE_EMERGENCY, Recipient.GUARDIAN);
        empty.put("entityId", "");
        Map<String, String> space = payload(NotificationType.HEART_RATE_EMERGENCY, Recipient.GUARDIAN);
        space.put("entityId", " ");
        Map<String, String> explicitNull = payload(NotificationType.HEART_RATE_EMERGENCY, Recipient.GUARDIAN);
        explicitNull.put("entityId", null);
        explicitNull.put("decisionId", " ");
        Map<String, String> zone = payload(NotificationType.SAFE_ZONE_EXITED, Recipient.GUARDIAN);
        zone.put("seniorId", "");

        // when
        List<String> omittedRules = NotificationContracts.violations(
                NotificationType.HEART_RATE_EMERGENCY, Recipient.GUARDIAN, Stage.ENQUEUE, omitted);
        List<String> emptyRules = NotificationContracts.violations(
                NotificationType.HEART_RATE_EMERGENCY, Recipient.GUARDIAN, Stage.ENQUEUE, empty);
        List<String> spaceRules = NotificationContracts.violations(
                NotificationType.HEART_RATE_EMERGENCY, Recipient.GUARDIAN, Stage.ENQUEUE, space);
        List<String> nullRules = NotificationContracts.violations(
                NotificationType.HEART_RATE_EMERGENCY, Recipient.GUARDIAN, Stage.ENQUEUE, explicitNull);
        List<String> zoneRules = NotificationContracts.violations(
                NotificationType.SAFE_ZONE_EXITED, Recipient.GUARDIAN, Stage.ENQUEUE, zone);

        // then: 저하 경로처럼 사건 ID를 생략하는 것은 허용한다
        assertThat(omittedRules).doesNotContain("format:entityId", "missing:entityId");
        assertThat(emptyRules).contains("format:entityId");
        assertThat(spaceRules).contains("format:entityId");
        // 키를 null로 실거나 형식을 보지 않는 판정 ID를 공백으로 실어도 위반이다
        assertThat(nullRules).contains("format:entityId", "format:decisionId");
        // 필수 키의 빈 값은 지금처럼 누락으로 본다
        assertThat(zoneRules).contains("missing:seniorId").doesNotContain("format:seniorId");
    }

    @Test
    @DisplayName("보호자 전용 키가 다른 앱이나 전송 단계 payload에 실리면 누락과 형식 모두 보지 않는다")
    void 앱_전용_키는_그_앱_수신에서만_형식을_본다() {
        // given
        Map<String, String> data = payload(NotificationType.HEALTH_SCHEDULE_UPCOMING, Recipient.SENIOR);
        data.put("seniorId", "unknown");
        data.put("sentAt", "2026-11-30T00:00:00Z");
        data.put("notificationId", "1");

        // when
        List<String> toSenior = NotificationContracts.violations(
                NotificationType.HEALTH_SCHEDULE_UPCOMING, Recipient.SENIOR, Stage.ENQUEUE, data);
        List<String> atTransport = NotificationContracts.violations(
                NotificationType.HEALTH_SCHEDULE_UPCOMING, null, Stage.TRANSPORT, data);
        List<String> toGuardian = NotificationContracts.violations(
                NotificationType.HEALTH_SCHEDULE_UPCOMING, Recipient.GUARDIAN, Stage.ENQUEUE, data);

        // then
        assertThat(toSenior).isEmpty();
        assertThat(atTransport).isEmpty();
        assertThat(toGuardian).containsExactly("format:seniorId");
    }

    @Test
    @DisplayName("공통 키 값이 null이면 예외 없이 누락으로 보고 나머지 키도 계속 검사한다")
    void 공통_키_값이_null이면_누락으로_보고_계속_검사한다() {
        // given
        Map<String, String> data = payload(NotificationType.SAFE_ZONE_EXITED, Recipient.GUARDIAN);
        data.put("eventId", null);
        data.remove("seniorId");

        // when
        List<String> rules = NotificationContracts.violations(
                NotificationType.SAFE_ZONE_EXITED, Recipient.GUARDIAN, Stage.ENQUEUE, data);

        // then
        assertThat(rules).containsExactlyInAnyOrder("missing:eventId", "missing:seniorId");
    }

    private static String sample(NotificationContracts.IdKind idKind) {
        if (idKind == NotificationContracts.IdKind.INCIDENT_REF) {
            return "inc-1";
        }
        return "1";
    }

    /** 계약이 요구하는 최소 접수 payload. 딥링크는 받는 앱의 첫 후보, 목적지가 없으면 빈 문자열이다. */
    private static Map<String, String> payload(NotificationType type, Recipient recipient) {
        Map<String, String> data = new HashMap<>();
        data.put("notificationType", type.name());
        data.put("eventId", "event-1");
        data.put("deepLink", NotificationContracts.deepLinks(type, recipient).stream().findFirst().orElse(""));
        for (Map.Entry<String, KeyRule> key : NotificationContracts.of(type).keys().entrySet()) {
            KeyRule rule = key.getValue();
            if (rule.presence() == Presence.REQUIRED && (rule.only() == null || rule.only() == recipient)) {
                data.put(key.getKey(), sample(rule.idKind()));
            }
        }
        return data;
    }
}

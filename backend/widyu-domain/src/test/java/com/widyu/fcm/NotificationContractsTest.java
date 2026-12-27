package com.widyu.fcm;

import static org.assertj.core.api.Assertions.assertThat;

import com.widyu.fcm.NotificationContracts.IdKind;
import com.widyu.fcm.NotificationContracts.KeyRule;
import com.widyu.fcm.NotificationContracts.NotificationContract;
import com.widyu.fcm.NotificationContracts.Presence;
import com.widyu.fcm.NotificationContracts.Recipient;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class NotificationContractsTest {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{(\\w+)}");

    @Test
    @DisplayName("알림 종류를 추가하면 받는 앱이 있는 계약도 함께 선언해야 한다")
    void 알림_종류를_추가하면_계약도_선언해야_한다() {
        // given / when
        List<NotificationType> missing = Arrays.stream(NotificationType.values())
                .filter(type -> NotificationContracts.of(type) == null
                        || NotificationContracts.of(type).recipients().isEmpty())
                .toList();

        // then
        assertThat(missing).as("계약이 없거나 받는 앱이 빈 알림 종류").isEmpty();
    }

    @Test
    @DisplayName("받는 앱의 딥링크가 자리표시자를 쓰면 그 키는 그 앱에 항상 보내는 키로 선언되어 있다")
    void 딥링크_자리표시자를_쓰면_그_키는_그_앱의_필수_키로_선언되어_있다() {
        // given
        List<String> violations = new ArrayList<>();

        // when
        for (NotificationType type : NotificationType.values()) {
            for (Recipient recipient : NotificationContracts.of(type).recipients()) {
                for (String link : NotificationContracts.deepLinks(type, recipient)) {
                    Matcher matcher = PLACEHOLDER.matcher(link);
                    while (matcher.find()) {
                        KeyRule rule = NotificationContracts.of(type).keys().get(matcher.group(1));
                        boolean sentToRecipient = rule != null && rule.presence() == Presence.REQUIRED
                                && (rule.only() == null || rule.only() == recipient);
                        if (!sentToRecipient) {
                            violations.add(type + ":" + recipient + ":" + matcher.group(1));
                        }
                    }
                }
            }
        }

        // then
        assertThat(violations).as("값이 빠지면 딥링크가 빈 문자열이 되는 자리표시자").isEmpty();
    }

    @Test
    @DisplayName("받는 앱별 딥링크나 앱 전용 키를 선언하면 그 앱은 이 알림을 받는 앱이어야 한다")
    void 앱별_딥링크나_앱_전용_키를_선언하면_받는_앱이어야_한다() {
        // given
        List<String> violations = new ArrayList<>();

        // when
        for (NotificationType type : NotificationType.values()) {
            NotificationContract contract = NotificationContracts.of(type);
            contract.deepLinks().keySet().stream()
                    .filter(recipient -> !contract.recipients().contains(recipient))
                    .forEach(recipient -> violations.add(type + ":deepLink:" + recipient));
            contract.keys().forEach((key, rule) -> {
                if (rule.only() != null && !contract.recipients().contains(rule.only())) {
                    violations.add(type + ":" + key + ":" + rule.only());
                }
            });
        }

        // then
        assertThat(violations).isEmpty();
    }

    @Test
    @DisplayName("조건부 키나 섞인 ID 종류를 선언하면 조건 설명을 함께 적어야 한다")
    void 조건부_키나_섞인_ID_종류를_선언하면_조건_설명을_적어야_한다() {
        // given
        List<String> violations = new ArrayList<>();

        // when
        for (NotificationType type : NotificationType.values()) {
            for (Map.Entry<String, KeyRule> key : NotificationContracts.of(type).keys().entrySet()) {
                KeyRule rule = key.getValue();
                boolean needsCondition = rule.presence() == Presence.CONDITIONAL || rule.idKind() == IdKind.MIXED;
                if (needsCondition && (rule.condition() == null || rule.condition().isBlank())) {
                    violations.add(type + ":" + key.getKey());
                }
            }
        }

        // then
        assertThat(violations).isEmpty();
    }

    @Test
    @DisplayName("알림 고유 키를 선언하면 공통 봉투 키와 이름이 겹치지 않는다")
    void 알림_고유_키를_선언하면_봉투_키와_겹치지_않는다() {
        // given / when
        List<String> overlaps = Arrays.stream(NotificationType.values())
                .flatMap(type -> NotificationContracts.of(type).keys().keySet().stream()
                        .filter(NotificationContracts.ENVELOPE::containsKey)
                        .map(key -> type + ":" + key))
                .toList();

        // then
        assertThat(overlaps).isEmpty();
    }

    @Test
    @DisplayName("위급 화면, 데이터 동기화, 본인확인 알림을 조회하면 앱이 반드시 처리해야 하는 알림으로 반환한다")
    void 위급_동기화_본인확인_알림을_조회하면_앱_처리_필수로_반환한다() {
        // given / when
        List<NotificationType> mustHandle = Arrays.stream(NotificationType.values())
                .filter(NotificationContracts::appMustHandle)
                .toList();

        // then
        assertThat(mustHandle).containsExactlyInAnyOrder(
                NotificationType.HEART_RATE_EMERGENCY, NotificationType.SELF_HELP_REQUESTED,
                NotificationType.FALL_EMERGENCY, NotificationType.MEDICATION_SCHEDULE_SYNC, NotificationType.WALK_DATA_SYNC,
                NotificationType.SAFETY_SELF_CHECK);
    }
}

package com.widyu.fcm;

import com.widyu.fcm.NotificationContracts.Recipient;
import com.widyu.fcm.NotificationContracts.Stage;
import com.widyu.fcm.dto.FcmSendDto;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 생성 경로 테스트가 생산자가 만든 메시지를 알림 계약과 대조할 때 쓴다(LLD-0198 5.3). */
public final class FcmContractAssertions {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{(\\w+)}");

    private FcmContractAssertions() {
    }

    /** 접수 단계 data(FcmOutboxService가 만드는 값)로 런타임 계약 위반 규칙을 돌려준다. */
    public static List<String> violations(FcmSendDto message, Recipient recipient) {
        Map<String, String> data = enqueued(message);
        NotificationType type = NotificationContracts.resolve(message.notificationType(), data);
        return NotificationContracts.violations(type, recipient, Stage.ENQUEUE, data);
    }

    /** 받는 앱의 딥링크 후보 중 하나와 같은가. 자리표시자는 같은 payload의 키 값으로 채운다. 후보가 없으면 빈 문자열이어야 한다. */
    public static boolean deepLinkMatches(FcmSendDto message, Recipient recipient) {
        Map<String, String> data = enqueued(message);
        NotificationType type = NotificationContracts.resolve(message.notificationType(), data);
        Set<String> candidates = NotificationContracts.deepLinks(type, recipient);
        String actual = data.getOrDefault("deepLink", "");
        if (candidates.isEmpty()) {
            return actual.isEmpty();
        }
        return candidates.stream().anyMatch(candidate -> fill(candidate, data).equals(actual));
    }

    public static Map<String, String> enqueued(FcmSendDto message) {
        String eventId = message.eventId();
        if (eventId == null) {
            eventId = "generated-event-id";
        }
        return message.dataForEnqueue(eventId);
    }

    private static String fill(String pattern, Map<String, String> data) {
        Matcher matcher = PLACEHOLDER.matcher(pattern);
        StringBuilder filled = new StringBuilder();
        while (matcher.find()) {
            matcher.appendReplacement(filled, Matcher.quoteReplacement(data.getOrDefault(matcher.group(1), "")));
        }
        matcher.appendTail(filled);
        return filled.toString();
    }
}

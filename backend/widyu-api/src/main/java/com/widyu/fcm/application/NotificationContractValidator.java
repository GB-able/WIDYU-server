package com.widyu.fcm.application;

import com.widyu.fcm.NotificationContracts;
import com.widyu.fcm.NotificationContracts.Recipient;
import com.widyu.fcm.NotificationContracts.Stage;
import com.widyu.fcm.NotificationType;
import com.widyu.member.MemberType;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * FCM data가 알림 계약을 지키는지 접수와 전송 단계에서 본다(LLD-0198 5.2).
 * strict(테스트 프로필)면 위반에 예외를 던지고, 아니면 값 없이 로그와 지표만 남기고 발송을 막지 않는다.
 */
@Slf4j
@Component
public class NotificationContractValidator {

    static final String METRIC = "fcm.contract.violation";

    private final boolean strict;
    private final MeterRegistry meterRegistry;

    public NotificationContractValidator(@Value("${fcm.contract.strict:false}") boolean strict,
                                         MeterRegistry meterRegistry) {
        this.strict = strict;
        this.meterRegistry = meterRegistry;
    }

    public void checkEnqueue(NotificationType type, MemberType recipientType, Map<String, String> data) {
        Recipient recipient = null;
        if (recipientType != null) {
            recipient = Recipient.valueOf(recipientType.name());
        }
        check(type, recipient, Stage.ENQUEUE, () -> data);
    }

    /** 최종 data를 만드는 일도 검증기 예외 보호 안에서 하도록 Supplier로 받는다. 검증이 발송을 깨면 안 된다. */
    public void checkTransport(NotificationType type, Supplier<Map<String, String>> data) {
        check(type, null, Stage.TRANSPORT, data);
    }

    private void check(NotificationType dtoType, Recipient recipient, Stage stage,
                       Supplier<Map<String, String>> payload) {
        NotificationType type;
        List<String> unknown = new ArrayList<>();
        try {
            Map<String, String> data = payload.get();
            type = NotificationContracts.resolve(dtoType, data);
            if (type == null) {
                return;
            }
            String path = "typed:";
            if (dtoType == null) {
                path = "untyped:";
            }
            for (String rule : NotificationContracts.violations(type, recipient, stage, data)) {
                String issue = NotificationContracts.KNOWN_VIOLATIONS.get(path + type + ":" + rule);
                meterRegistry.counter(METRIC, "type", type.name(), "rule", rule,
                        "stage", stage.name().toLowerCase()).increment();
                // payload 값에는 이름, 회원 ID, 사건 정보가 있어 남기지 않는다.
                log.warn("FCM 계약 위반 type={} rule={} stage={} known={}", type, rule, stage, issue);
                if (issue == null) {
                    unknown.add(rule);
                }
            }
        } catch (RuntimeException e) {
            if (strict) {
                throw e;
            }
            log.warn("FCM 계약 검증 실패, 발송은 계속 stage={} error={}", stage, e.getClass().getSimpleName());
            return;
        }
        if (strict && !unknown.isEmpty()) {
            throw new ContractViolation("FCM 계약 위반 " + type + " " + unknown + " stage=" + stage);
        }
    }

    /** strict 모드의 계약 위반. 전송기가 일반 실패(재시도)와 구분해 그대로 드러낸다. */
    public static class ContractViolation extends IllegalStateException {
        ContractViolation(String message) {
            super(message);
        }
    }
}

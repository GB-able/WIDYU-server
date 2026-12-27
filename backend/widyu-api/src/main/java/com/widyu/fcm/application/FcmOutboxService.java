package com.widyu.fcm.application;

import com.widyu.fcm.FcmOutbox;
import com.widyu.fcm.FcmNotification;
import com.widyu.fcm.DeliveryMode;
import com.widyu.fcm.MemberFcmToken;
import com.widyu.fcm.NotificationType;
import com.widyu.fcm.dto.FcmSendDto;
import com.widyu.fcm.repository.FcmNotificationRepository;
import com.widyu.fcm.repository.FcmOutboxRepository;
import com.widyu.fcm.repository.MemberFcmTokenRepository;
import com.widyu.global.entity.Status;
import com.widyu.member.Member;
import com.widyu.member.repository.MemberRepository;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
@RequiredArgsConstructor
public class FcmOutboxService {
    public static final String RETENTION_POLICY_VERSION = "v1";
    private final FcmOutboxRepository outbox;
    private final FcmNotificationRepository notifications;
    private final MemberRepository members;
    private final MemberFcmTokenRepository tokens;
    private final FcmDeliveryProperties properties;
    private final FcmEligibility eligibility;
    private final FcmOutboxDispatcher dispatcher;
    private final NotificationContractValidator contractValidator;

    @Transactional
    public void enqueue(Long recipientId, FcmSendDto message) {
        LocalDateTime now = LocalDateTime.now();
        Member recipient = members.findById(recipientId).orElse(null);
        if (recipient == null || recipient.getStatus() != Status.ACTIVE) {
            return;
        }
        Long familyId = null;
        if (message.relatedMemberId() != null && !message.relatedMemberId().equals(recipientId)) {
            familyId = eligibility.familyId(message.relatedMemberId());
            if (!eligibility.sameActiveFamily(recipientId, message.relatedMemberId(), familyId)) {
                return;
            }
        }
        NotificationType type = message.notificationType();
        // 끈 알림은 푸시도 알림센터도 남기지 않는다(ADR-0046). 접수 시점 설정 기준이다.
        if (!eligibility.settingAllows(recipientId, recipient.getType(), type, category(message))) {
            return;
        }
        String eventId = message.eventId();
        if (eventId == null || eventId.isBlank()) {
            eventId = UUID.randomUUID().toString();
        }
        if (eventId.length() > 40) {
            throw new IllegalArgumentException("알림 eventId는 40자 이하여야 합니다.");
        }
        Map<String, String> data = message.dataForEnqueue(eventId);
        contractValidator.checkEnqueue(type, recipient.getType(), data);
        // null 값은 위에서 위반으로 남기고 싣지 않는다. 값 하나 때문에 위급 알림 접수가 멈추면 안 된다(LLD-0198 5.2).
        data = withoutNullValues(data);
        String dataPayload = FcmDelivery.encodeData(data);
        DeliveryMode mode = DeliveryMode.PUSH_AND_CENTER;
        if (type != null) {
            mode = type.deliveryMode();
        }
        Long notificationId = null;
        if (mode == DeliveryMode.PUSH_AND_CENTER || mode == DeliveryMode.CENTER_ONLY) {
            FcmNotification center = notifications.findByRecipientMemberIdAndEventId(recipientId, eventId)
                    .orElse(null);
            if (center == null) {
                center = notifications.save(FcmNotification.builder()
                        .recipientMember(recipient).eventId(eventId).type(type)
                        .fcmCategory(category(message))
                        .title(message.centerTitleOrTitle()).body(message.centerBodyOrContent())
                        .image(message.image()).deepLink(data.get("deepLink"))
                        .entityId(message.entityId()).seniorId(message.seniorId())
                        .actorDisplayName(message.actorDisplayName())
                        .seniorDisplayName(message.seniorDisplayName())
                        .remainingLockedCount(message.remainingLockedCount())
                        .decisionId(message.decisionId())
                        .expiresAt(centerExpiresAt(now, type))
                        .retentionPolicyVersion(retentionVersion(type))
                        .pushEligible(mode == DeliveryMode.PUSH_AND_CENTER)
                        .isRead(false).build());
            }
            notificationId = center.getId();
        }
        if (mode == DeliveryMode.CENTER_ONLY) {
            return;
        }
        for (MemberFcmToken token : tokens.findAllByMemberIdAndActiveTrue(recipientId)) {
            FcmOutbox row = FcmOutbox.builder().recipientMember(recipient).memberFcmToken(token)
                    .relatedMemberId(message.relatedMemberId()).familyId(familyId)
                    .title(message.title()).body(message.content()).image(message.image()).scheme(message.scheme())
                    .dataType(data.get("notificationType"))
                    .dataRevision(parseRevision(data.get("revision")))
                    .notificationType(type).dataPayload(dataPayload).notificationId(notificationId)
                    .fcmCategory(category(message)).emergency(message.emergency())
                    .decisionId(message.decisionId()).state(FcmOutbox.State.PENDING)
                    .availableAt(now).expiresAt(pushExpiresAt(now, message)).build();
            outbox.save(row);
            Long id = row.getId();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() { dispatcher.submit(id); }
            });
        }
    }

    private static Map<String, String> withoutNullValues(Map<String, String> data) {
        HashMap<String, String> values = new HashMap<>(data);
        values.values().removeIf(Objects::isNull);
        return Map.copyOf(values);
    }

    /** 일반·위급 TTL과 메시지가 정한 상한 중 이른 값이다(LLD-0127). */
    private LocalDateTime pushExpiresAt(LocalDateTime now, FcmSendDto message) {
        LocalDateTime byTtl = now.plus(properties.ttl(message.emergency()));
        if (message.pushExpiresAt() != null && message.pushExpiresAt().isBefore(byTtl)) {
            return message.pushExpiresAt();
        }
        return byTtl;
    }

    private LocalDateTime centerExpiresAt(LocalDateTime now, NotificationType type) {
        if (type == null) {
            return null;
        }
        return now.plus(type.retentionClass().duration());
    }

    private String retentionVersion(NotificationType type) {
        if (type == null) {
            return null;
        }
        return RETENTION_POLICY_VERSION;
    }

    private Long parseRevision(String revision) {
        if (revision == null) {
            return null;
        }
        return Long.parseLong(revision);
    }

    private com.widyu.fcm.FcmCategory category(FcmSendDto message) {
        if (message.notificationType() != null) {
            return message.notificationType().fcmCategory();
        }
        return message.fcmCategory();
    }
}

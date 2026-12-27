package com.widyu.fcm.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;

import com.widyu.fcm.FcmOutbox;
import com.widyu.fcm.MemberFcmToken;
import com.widyu.fcm.NotificationType;
import com.widyu.fcm.dto.FcmSendDto;
import com.widyu.fcm.repository.FcmNotificationRepository;
import com.widyu.fcm.repository.FcmOutboxRepository;
import com.widyu.fcm.repository.MemberFcmTokenRepository;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.member.repository.MemberRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 알림 data 값이 null이어도 접수가 깨지지 않고 계약 위반으로 드러나는지 본다(LLD-0198 5.2, #1234). */
@ExtendWith(MockitoExtension.class)
class FcmOutboxServiceNullDataTest {

    private static final Long GUARDIAN_ID = 2L;

    @Mock private FcmOutboxRepository outbox;
    @Mock private FcmNotificationRepository notifications;
    @Mock private MemberRepository members;
    @Mock private MemberFcmTokenRepository tokens;
    @Mock private FcmEligibility eligibility;
    @Mock private FcmOutboxDispatcher dispatcher;

    @Test
    @DisplayName("운영 모드에서 위급 알림의 조건부 키가 null이면 그 키를 빼고 접수하고 위반 지표를 올린다")
    void 운영_모드에서_조건부_키가_null이면_키를_빼고_접수한다() {
        // given
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        FcmOutboxService service = service(new NotificationContractValidator(false, registry));
        stubDeliverableGuardian();
        HashMap<String, String> data = emergencyData();
        data.put("decisionId", null);

        // when
        enqueue(service, emergency(data, 1L));

        // then
        ArgumentCaptor<FcmOutbox> saved = ArgumentCaptor.forClass(FcmOutbox.class);
        then(outbox).should().save(saved.capture());
        assertThat(saved.getValue().getDataPayload())
                .doesNotContain("decisionId")
                .contains("\"seniorName\":\"홍길순\"", "\"deliveryStage\":\"INITIAL_ALERT\"");
        assertThat(registry.get(NotificationContractValidator.METRIC)
                .tags("type", "HEART_RATE_EMERGENCY", "rule", "format:decisionId", "stage", "enqueue")
                .counter().count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("strict 모드에서 위급 알림의 조건부 키가 null이면 계약 위반 예외가 발생하고 접수하지 않는다")
    void strict_모드에서_조건부_키가_null이면_계약_위반_예외가_발생한다() {
        // given
        FcmOutboxService service = service(new NotificationContractValidator(true, new SimpleMeterRegistry()));
        Member guardian = Member.createMember(MemberType.GUARDIAN, "보호자", "01000000002");
        given(members.findById(GUARDIAN_ID)).willReturn(Optional.of(guardian));
        given(eligibility.settingAllows(eq(GUARDIAN_ID), eq(MemberType.GUARDIAN),
                eq(NotificationType.HEART_RATE_EMERGENCY), any())).willReturn(true);
        HashMap<String, String> data = emergencyData();
        data.put("decisionId", null);

        // when / then
        assertThatThrownBy(() -> enqueue(service, emergency(data, 1L)))
                .isInstanceOf(NotificationContractValidator.ContractViolation.class)
                .hasMessageContaining("format:decisionId");
        then(outbox).shouldHaveNoInteractions();
        then(notifications).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("운영 모드에서 필수 키가 null이면 누락 위반으로 기록하고 그 키 없이 접수를 계속한다")
    void 운영_모드에서_필수_키가_null이면_누락으로_기록하고_접수한다() {
        // given
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        FcmOutboxService service = service(new NotificationContractValidator(false, registry));
        stubDeliverableGuardian();
        HashMap<String, String> data = emergencyData();
        data.put("seniorId", null);

        // when
        enqueue(service, emergency(data, null));

        // then
        ArgumentCaptor<FcmOutbox> saved = ArgumentCaptor.forClass(FcmOutbox.class);
        then(outbox).should().save(saved.capture());
        assertThat(saved.getValue().getDataPayload()).doesNotContain("\"seniorId\"");
        assertThat(registry.get(NotificationContractValidator.METRIC)
                .tags("type", "HEART_RATE_EMERGENCY", "rule", "missing:seniorId", "stage", "enqueue")
                .counter().count()).isEqualTo(1.0);
    }

    private FcmOutboxService service(NotificationContractValidator validator) {
        FcmDeliveryProperties properties = new FcmDeliveryProperties(5, Duration.ofHours(24), Duration.ofMinutes(5),
                Duration.ofSeconds(60), Duration.ofSeconds(30));
        return new FcmOutboxService(outbox, notifications, members, tokens, properties, eligibility, dispatcher,
                validator);
    }

    private void stubDeliverableGuardian() {
        Member guardian = Member.createMember(MemberType.GUARDIAN, "보호자", "01000000002");
        given(members.findById(GUARDIAN_ID)).willReturn(Optional.of(guardian));
        given(eligibility.settingAllows(eq(GUARDIAN_ID), eq(MemberType.GUARDIAN),
                eq(NotificationType.HEART_RATE_EMERGENCY), any())).willReturn(true);
        given(notifications.findByRecipientMemberIdAndEventId(GUARDIAN_ID, "inc-9")).willReturn(Optional.empty());
        given(notifications.save(any())).willAnswer(invocation -> invocation.getArgument(0));
        given(tokens.findAllByMemberIdAndActiveTrue(GUARDIAN_ID)).willReturn(List.of(
                MemberFcmToken.builder().member(guardian).token("synthetic-token").active(true).build()));
    }

    /** 정상 경로(IncidentEscalation)와 같은 위급 알림 data. */
    private static HashMap<String, String> emergencyData() {
        HashMap<String, String> data = new HashMap<>();
        data.put("deliveryStage", "INITIAL_ALERT");
        data.put("safetyEventId", "inc-9");
        data.put("seniorName", "홍길순");
        return data;
    }

    private static FcmSendDto emergency(Map<String, String> data, Long seniorId) {
        return FcmSendDto.builder().title("위급").content("본문")
                .notificationType(NotificationType.HEART_RATE_EMERGENCY).eventId("inc-9").entityId("inc-9")
                .seniorId(seniorId).data(data).emergency(true).build();
    }

    /** 접수는 커밋 뒤 발송을 예약하므로 트랜잭션 동기화가 켜진 상태에서 부른다. */
    private static void enqueue(FcmOutboxService service, FcmSendDto message) {
        TransactionSynchronizationManager.initSynchronization();
        try {
            service.enqueue(GUARDIAN_ID, message);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }
}

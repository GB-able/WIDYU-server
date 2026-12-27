package com.widyu.fcm.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.widyu.fcm.NotificationType;
import com.widyu.member.MemberType;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class NotificationContractValidatorTest {

    /** 보호자 안전구역 이탈 알림에서 seniorId만 빠진 접수 payload. */
    private static Map<String, String> zoneExitWithoutSenior() {
        return Map.of("notificationType", "SAFE_ZONE_EXITED", "eventId", "Z01:9",
                "deepLink", "/location?seniorId=4242", "seniorName", "홍길순");
    }

    @Test
    @DisplayName("strict 모드에서 필수 키가 빠진 payload를 접수하면 예외가 발생한다")
    void strict_모드에서_필수_키가_빠지면_예외가_발생한다() {
        // given
        NotificationContractValidator validator = new NotificationContractValidator(true, new SimpleMeterRegistry());

        // when / then
        assertThatThrownBy(() -> validator.checkEnqueue(NotificationType.SAFE_ZONE_EXITED, MemberType.GUARDIAN,
                zoneExitWithoutSenior()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("missing:seniorId");
    }

    @Test
    @DisplayName("strict가 아니면 위반이 있어도 예외 없이 지표만 올리고 로그에 payload 값을 남기지 않는다")
    void strict가_아니면_지표만_올리고_값을_로그에_남기지_않는다(CapturedOutput output) {
        // given
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        NotificationContractValidator validator = new NotificationContractValidator(false, registry);

        // when
        validator.checkEnqueue(NotificationType.SAFE_ZONE_EXITED, MemberType.GUARDIAN, zoneExitWithoutSenior());

        // then
        assertThat(registry.get(NotificationContractValidator.METRIC)
                .tags("type", "SAFE_ZONE_EXITED", "rule", "missing:seniorId", "stage", "enqueue")
                .counter().count()).isEqualTo(1.0);
        assertThat(output).contains("FCM 계약 위반").doesNotContain("홍길순", "4242", "Z01:9");
    }

    @Test
    @DisplayName("고쳐진 낙상 본인확인이 다시 타입 없이 사건 ID를 빼고 나가면 strict 모드에서 예외가 난다")
    void 고쳐진_위반이_다시_생기면_strict에서_예외가_발생한다() {
        // given: #1198 전처럼 DTO 타입 없이 data에만 타입을 싣는 회귀
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        NotificationContractValidator validator = new NotificationContractValidator(true, registry);

        // when / then
        assertThatThrownBy(() -> validator.checkEnqueue(null, MemberType.SENIOR,
                Map.of("notificationType", "SAFETY_SELF_CHECK")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("missing:entityId");
        assertThat(registry.get(NotificationContractValidator.METRIC)
                .tags("type", "SAFETY_SELF_CHECK", "rule", "missing:entityId").counter().count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("타입이 있는 본인확인 푸시에서 사건 ID가 빠지면 낙상 경로의 알려진 위반으로 면제하지 않는다")
    void 타입이_있는_경로의_같은_위반은_면제하지_않는다() {
        // given
        NotificationContractValidator validator = new NotificationContractValidator(true, new SimpleMeterRegistry());

        // when / then
        assertThatThrownBy(() -> validator.checkEnqueue(NotificationType.SAFETY_SELF_CHECK, MemberType.SENIOR,
                Map.of("notificationType", "SAFETY_SELF_CHECK", "eventId", "inc-1", "deepLink", "")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("missing:entityId");
    }

    @Test
    @DisplayName("등록 타입이 없는 레거시 푸시를 검사하면 위반 없이 통과한다")
    void 레거시_푸시는_검사하지_않는다() {
        // given
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        NotificationContractValidator validator = new NotificationContractValidator(true, registry);

        // when
        validator.checkTransport(null, () -> Map.of("notificationType", "MEDICATION_ON_TIME"));

        // then
        assertThat(registry.find(NotificationContractValidator.METRIC).counters()).isEmpty();
    }

    @Test
    @DisplayName("strict가 아니면 검증기 안에서 예외가 나도 밖으로 던지지 않아 발송이 이어진다")
    void strict가_아니면_검증기_예외를_삼킨다() {
        // given: 최종 data를 만드는 중에 예외가 난다
        NotificationContractValidator lenient = new NotificationContractValidator(false, new SimpleMeterRegistry());
        NotificationContractValidator strict = new NotificationContractValidator(true, new SimpleMeterRegistry());
        java.util.function.Supplier<Map<String, String>> broken = () -> {
            throw new IllegalArgumentException("data 생성 실패");
        };

        // when / then
        assertThatCode(() -> lenient.checkTransport(NotificationType.ALBUM_LIKED, broken)).doesNotThrowAnyException();
        assertThatThrownBy(() -> strict.checkTransport(NotificationType.ALBUM_LIKED, broken))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

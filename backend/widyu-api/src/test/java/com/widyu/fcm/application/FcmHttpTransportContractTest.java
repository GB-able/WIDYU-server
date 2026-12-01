package com.widyu.fcm.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.widyu.fcm.NotificationType;
import com.widyu.fcm.dto.FcmSendDto;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class FcmHttpTransportContractTest {

    /** 앨범 등록 알림에서 필수 키 entityId가 빠진 outbox 전송 건. HTTP 호출 전에 끝나므로 주소는 쓰이지 않는다. */
    private static FcmDelivery deliveryWithoutEntity() {
        return deliveryWithoutEntity(null);
    }

    private static FcmDelivery deliveryWithoutEntity(java.time.Instant expiresAt) {
        FcmSendDto message = FcmSendDto.builder().title("새 게시물").content("새 소식이 있어요.")
                .notificationType(NotificationType.ALBUM_CREATED)
                .data(Map.of("eventId", "album-91", "deepLink", "/album/post?postId=91"))
                .build();
        return new FcmDelivery(4072L, 1, "loopback-token", message, expiresAt, 8111L);
    }

    private static FcmHttpTransport strictTransport(SimpleMeterRegistry registry) {
        return new FcmHttpTransport(URI.create("http://127.0.0.1:9/send"), new ObjectMapper(),
                () -> "test-access-token", Duration.ofSeconds(2), Clock.systemUTC(),
                new NotificationContractValidator(true, registry));
    }

    @Test
    @DisplayName("전송 자격 재확인에서 취소된 건은 계약 위반으로 세지 않는다")
    void 전송_자격_재확인에서_취소되면_계약을_검사하지_않는다() {
        // given
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        FcmHttpTransport transport = strictTransport(registry);

        // when
        FcmTransport.Result result = transport.send(deliveryWithoutEntity(), () -> false);

        // then
        assertThat(result.detail()).isEqualTo(FcmTransport.Result.PREFLIGHT);
        assertThat(registry.find(NotificationContractValidator.METRIC).counters()).isEmpty();
    }

    @Test
    @DisplayName("전송 전에 만료된 건은 계약 위반으로 세지 않고 만료로 돌려준다")
    void 전송_전에_만료되면_계약을_검사하지_않는다() {
        // given
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        FcmHttpTransport transport = strictTransport(registry);

        // when
        FcmTransport.Result result = transport.send(
                deliveryWithoutEntity(java.time.Instant.now().minusSeconds(1)), () -> true);

        // then
        assertThat(result.detail()).isEqualTo(FcmTransport.Result.EXPIRED_BEFORE_SEND);
        assertThat(registry.find(NotificationContractValidator.METRIC).counters()).isEmpty();
    }

    @Test
    @DisplayName("strict 모드에서 전송 data가 계약을 어기면 재시도로 바꾸지 않고 계약 위반 예외가 발생한다")
    void strict_모드에서_전송_계약_위반은_재시도가_아니라_예외다() {
        // given
        FcmHttpTransport transport = strictTransport(new SimpleMeterRegistry());

        // when / then
        assertThatThrownBy(() -> transport.send(deliveryWithoutEntity(), () -> true))
                .isInstanceOf(NotificationContractValidator.ContractViolation.class)
                .hasMessageContaining("missing:entityId");
    }
}

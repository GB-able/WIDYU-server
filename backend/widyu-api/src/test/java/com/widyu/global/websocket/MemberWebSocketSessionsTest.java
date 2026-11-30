package com.widyu.global.websocket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.widyu.auth.event.MemberWithdrawnEvent;
import com.widyu.global.infrastructure.s3.deletion.S3ObjectDeletionEvent;
import com.widyu.global.infrastructure.s3.deletion.S3ObjectDeletionListener;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.event.TransactionalApplicationListenerMethodAdapter;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

@DisplayName("회원별 WebSocket 연결 단위 테스트")
class MemberWebSocketSessionsTest {

    @Test
    @DisplayName("회원이 탈퇴하면 그 회원의 열린 연결만 닫는다")
    void 회원이_탈퇴하면_그_회원의_연결만_닫는다() throws Exception {
        // given
        MemberWebSocketSessions sessions = new MemberWebSocketSessions();
        WebSocketSession withdrawn = session(7L);
        WebSocketSession other = session(8L);
        sessions.register(withdrawn);
        sessions.register(other);

        // when
        sessions.closeAfterWithdrawal(new MemberWithdrawnEvent(7L));

        // then
        verify(withdrawn).close(any(CloseStatus.class));
        verify(other, never()).close(any(CloseStatus.class));
    }

    @Test
    @DisplayName("이미 닫혀 등록을 지운 연결은 탈퇴 때 다시 닫지 않는다")
    void 등록을_지운_연결은_다시_닫지_않는다() throws Exception {
        // given
        MemberWebSocketSessions sessions = new MemberWebSocketSessions();
        WebSocketSession closed = session(7L);
        sessions.register(closed);
        sessions.unregister(closed);

        // when
        sessions.closeAfterWithdrawal(new MemberWithdrawnEvent(7L));

        // then
        verify(closed, never()).close(any(CloseStatus.class));
    }

    @Test
    @DisplayName("탈퇴 커밋 전에 핸드셰이크를 통과한 연결이 닫기 뒤에 등록되면 바로 닫는다")
    void 탈퇴_뒤에_늦게_등록된_연결도_닫는다() throws Exception {
        // given
        MemberWebSocketSessions sessions = new MemberWebSocketSessions();
        WebSocketSession late = session(7L);
        sessions.closeAfterWithdrawal(new MemberWithdrawnEvent(7L));

        // when
        sessions.register(late);

        // then
        verify(late).close(any(CloseStatus.class));
    }

    @Test
    @DisplayName("탈퇴 연결을 닫은 뒤에 핸드셰이크를 통과한 연결은 등록한다")
    void 되살린_회원의_새_연결은_등록한다() throws Exception {
        // given: 관리자가 되살린 보호자는 활성 확인을 새로 통과해 다시 연결한다
        MemberWebSocketSessions sessions = new MemberWebSocketSessions();
        sessions.closeAfterWithdrawal(new MemberWithdrawnEvent(7L));
        WebSocketSession reconnected = session(7L);
        sessions.register(reconnected);

        // when
        sessions.closeAfterWithdrawal(new MemberWithdrawnEvent(8L));

        // then: 닫히지 않았고, 연결 목록에 올라 다음 탈퇴 때 닫힌다
        verify(reconnected, never()).close(any(CloseStatus.class));
        sessions.closeAfterWithdrawal(new MemberWithdrawnEvent(7L));
        verify(reconnected).close(any(CloseStatus.class));
    }

    @Test
    @DisplayName("탈퇴 커밋 뒤 연결 닫기는 S3 삭제 리스너보다 먼저 실행된다")
    void 연결_닫기는_S3_삭제보다_먼저_실행된다() throws Exception {
        // given: 커밋 뒤 동기화 콜백은 리스너 order 순으로 돈다
        TransactionalApplicationListenerMethodAdapter close = new TransactionalApplicationListenerMethodAdapter(
                "memberWebSocketSessions", MemberWebSocketSessions.class,
                MemberWebSocketSessions.class.getMethod("closeAfterWithdrawal", MemberWithdrawnEvent.class));
        TransactionalApplicationListenerMethodAdapter s3 = new TransactionalApplicationListenerMethodAdapter(
                "s3ObjectDeletionListener", S3ObjectDeletionListener.class,
                S3ObjectDeletionListener.class.getMethod("deleteImagesAfterCommit", S3ObjectDeletionEvent.class));

        // when
        int closeOrder = close.getOrder();

        // then
        assertThat(closeOrder).isLessThan(s3.getOrder());
    }

    private static WebSocketSession session(Long memberId) {
        WebSocketSession session = mock(WebSocketSession.class);
        Map<String, Object> attributes = new HashMap<>();
        attributes.put("memberId", memberId);
        attributes.put(MemberWebSocketSessions.HANDSHAKE_AT_NANOS, System.nanoTime());
        given(session.getAttributes()).willReturn(attributes);
        return session;
    }
}

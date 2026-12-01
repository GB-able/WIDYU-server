package com.widyu.global.websocket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.widyu.auth.event.MemberWithdrawnEvent;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;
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
        sessions.close(7L);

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
        sessions.close(7L);

        // then
        verify(closed, never()).close(any(CloseStatus.class));
    }

    @Test
    @DisplayName("탈퇴 커밋 전에 핸드셰이크를 통과한 연결이 닫기 뒤에 등록되면 바로 닫는다")
    void 탈퇴_뒤에_늦게_등록된_연결도_닫는다() throws Exception {
        // given
        MemberWebSocketSessions sessions = new MemberWebSocketSessions();
        WebSocketSession late = session(7L);
        sessions.close(7L);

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
        sessions.close(7L);
        WebSocketSession reconnected = session(7L);
        sessions.register(reconnected);

        // when
        sessions.close(8L);

        // then: 닫히지 않았고, 연결 목록에 올라 다음 탈퇴 때 닫힌다
        verify(reconnected, never()).close(any(CloseStatus.class));
        sessions.close(7L);
        verify(reconnected).close(any(CloseStatus.class));
    }

    @Test
    @DisplayName("탈퇴가 커밋되면 먼저 등록된 다른 커밋 뒤 작업보다 연결을 먼저 닫는다")
    void 탈퇴_커밋_뒤_연결을_다른_작업보다_먼저_닫는다() throws Exception {
        // given: 스냅샷 삭제처럼 먼저 예약된 커밋 뒤 작업이 있다
        MemberWebSocketSessions sessions = new MemberWebSocketSessions();
        WebSocketSession open = session(7L);
        sessions.register(open);
        List<String> calls = new ArrayList<>();
        willAnswer(invocation -> calls.add("close")).given(open).close(any(CloseStatus.class));
        TransactionSynchronizationManager.initSynchronization();
        try {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    calls.add("snapshot");
                }
            });
            sessions.closeAfterCommit(new MemberWithdrawnEvent(7L));

            // when
            TransactionSynchronizationUtils.invokeAfterCommit(TransactionSynchronizationManager.getSynchronizations());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }

        // then
        assertThat(calls).containsExactly("close", "snapshot");
    }

    @Test
    @DisplayName("탈퇴가 롤백되면 연결을 닫지 않는다")
    void 탈퇴가_롤백되면_연결을_닫지_않는다() throws Exception {
        // given
        MemberWebSocketSessions sessions = new MemberWebSocketSessions();
        WebSocketSession open = session(7L);
        sessions.register(open);
        TransactionSynchronizationManager.initSynchronization();
        try {
            sessions.closeAfterCommit(new MemberWithdrawnEvent(7L));

            // when: 커밋 없이 끝난다
            TransactionSynchronizationUtils.invokeAfterCompletion(
                    TransactionSynchronizationManager.getSynchronizations(), TransactionSynchronization.STATUS_ROLLED_BACK);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }

        // then
        verify(open, never()).close(any(CloseStatus.class));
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

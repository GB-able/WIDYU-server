package com.widyu.global.websocket;

import com.widyu.auth.event.MemberWithdrawnEvent;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.context.event.EventListener;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

/**
 * 회원별로 열린 STOMP 연결. 탈퇴한 회원의 연결을 커밋 뒤 닫아 위치, 심박, 센서 전송을 바로 멈춘다(LLD-0186).
 *
 * <p>REST는 요청마다, 핸드셰이크는 연결 때 활성 회원을 확인하지만 이미 열린 연결의 SEND 프레임은 확인하지 않는다.
 * SEND마다 DB를 읽는 대신 탈퇴 때 연결을 닫는다. 다시 연결하려면 일회용 WS 토큰을 REST로 받아야 하는데
 * 비활성 회원이라 받지 못한다.
 */
// ponytail: 인스턴스 메모리라 단일 인스턴스 전제다(ADR-0023). 여러 대로 늘리면 탈퇴 이벤트를 모든 인스턴스에 알린다
@Slf4j
@Component
public class MemberWebSocketSessions {

    // 등록, 해제, 탈퇴 처리를 한 잠금으로 줄 세운다. 탈퇴는 드물고 등록은 연결마다 한 번이라 경합이 작다.
    /** 핸드셰이크가 활성 회원 확인 직전에 남기는 {@link System#nanoTime()} 값. */
    public static final String HANDSHAKE_AT_NANOS = "handshakeAtNanos";

    private final Map<Long, Set<WebSocketSession>> sessions = new HashMap<>();
    /**
     * 연결을 닫은 탈퇴 회원과 닫은 시각(nanoTime). 그보다 먼저 활성 확인을 통과한 연결이 늦게 등록되면 바로 닫는다.
     * 그 뒤의 핸드셰이크는 활성 확인을 새로 거쳤으므로 등록한다(관리자가 되살린 보호자는 다시 연결할 수 있다).
     */
    // ponytail: 탈퇴 회원 ID가 재시작 전까지 쌓인다. 탈퇴는 드물어 메모리가 작다
    private final Map<Long, Long> withdrawnAt = new HashMap<>();

    public void register(WebSocketSession session) {
        Long memberId = memberId(session);
        if (memberId == null) {
            return;
        }
        synchronized (this) {
            Long closedAt = withdrawnAt.get(memberId);
            if (closedAt == null || handshakeAt(session) > closedAt) {
                sessions.computeIfAbsent(memberId, id -> new HashSet<>()).add(session);
                return;
            }
        }
        close(memberId, session);
    }

    public synchronized void unregister(WebSocketSession session) {
        Long memberId = memberId(session);
        if (memberId == null) {
            return;
        }
        Set<WebSocketSession> open = sessions.get(memberId);
        if (open == null) {
            return;
        }
        open.remove(session);
        if (open.isEmpty()) {
            sessions.remove(memberId);
        }
    }

    /**
     * 탈퇴 트랜잭션 안에서 받아 커밋 직후 닫기를 예약한다. {@code @TransactionalEventListener(AFTER_COMMIT)}는
     * 다른 커밋 뒤 콜백(스냅샷 삭제 afterCommit, S3 삭제 리스너)이 끝난 뒤에야 돌아, 그동안 열린 연결로 센서가
     * 저장될 수 있다. 가장 높은 순서의 afterCommit으로 다른 작업보다 먼저 닫는다. 롤백되면 닫지 않는다.
     */
    @EventListener
    public void closeAfterCommit(MemberWithdrawnEvent event) {
        Long memberId = event.memberId();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public int getOrder() {
                return Ordered.HIGHEST_PRECEDENCE;
            }

            @Override
            public void afterCommit() {
                close(memberId);
            }
        });
    }

    /** 그 회원의 열린 연결을 닫고, 그보다 먼저 활성 확인을 통과한 늦은 등록도 닫게 기억한다. */
    public void close(Long memberId) {
        Set<WebSocketSession> open;
        synchronized (this) {
            withdrawnAt.put(memberId, System.nanoTime());
            open = sessions.remove(memberId);
        }
        if (open == null) {
            return;
        }
        // 닫기는 잠금 밖에서 한다. 닫힘 콜백이 같은 잠금으로 해제를 부른다.
        for (WebSocketSession session : open) {
            close(memberId, session);
        }
        log.info("탈퇴 회원 WebSocket 연결 닫음: memberId={}, sessions={}", memberId, open.size());
    }

    private static void close(Long memberId, WebSocketSession session) {
        try {
            session.close(CloseStatus.POLICY_VIOLATION.withReason("member withdrawn"));
        } catch (Exception e) {
            log.warn("탈퇴 회원 WebSocket 연결 닫기 실패: memberId={}, errorType={}",
                    memberId, e.getClass().getSimpleName());
        }
    }

    /** 시각이 없으면 가장 이른 값으로 보아 탈퇴 뒤 등록을 닫는 쪽으로 둔다. */
    private static long handshakeAt(WebSocketSession session) {
        if (session.getAttributes().get(HANDSHAKE_AT_NANOS) instanceof Long nanos) {
            return nanos;
        }
        return Long.MIN_VALUE;
    }

    private static Long memberId(WebSocketSession session) {
        if (session.getAttributes().get("memberId") instanceof Long memberId) {
            return memberId;
        }
        return null;
    }
}

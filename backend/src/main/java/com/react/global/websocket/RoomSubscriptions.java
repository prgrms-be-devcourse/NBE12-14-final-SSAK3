package com.react.global.websocket;

import com.react.auth.event.AccountWithdrawn;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 연결이 여러 방을 구독할 수 있으므로 실제 구독 중인 소켓만 정리한다. */
@Component
public class RoomSubscriptions {
    private record Socket(String id, HttpSessionWebSocketLinks links, Map<String, Long> subscriptions) {}

    private final Map<String, Socket> sockets = new HashMap<>();

    // 먼저 추적한 뒤 DB에서 방 권한을 확인한다. 동시에 방이 삭제되어도 구독이 남지 않는다.
    synchronized void track(StompHeaderAccessor headers, long roomId) {
        var attributes = headers.getSessionAttributes();
        String id = headers.getSessionId();
        if (attributes == null || headers.getSubscriptionId() == null
                || !(attributes.get(HttpSessionWebSocketLinks.HANDSHAKE_ATTRIBUTE) instanceof HttpSessionWebSocketLinks links)
                || !links.isActive(id)) {
            throw new AccessDeniedException("유효한 WebSocket 구독이 필요합니다.");
        }
        Socket socket = sockets.computeIfAbsent(id, key -> new Socket(key, links, new HashMap<>()));
        if (socket.subscriptions.putIfAbsent(headers.getSubscriptionId(), roomId) != null) {
            throw new AccessDeniedException("이미 사용 중인 구독 ID입니다.");
        }
    }

    synchronized void unsubscribe(StompHeaderAccessor headers) {
        Socket socket = sockets.get(headers.getSessionId());
        if (socket != null) {
            socket.subscriptions.remove(headers.getSubscriptionId());
            if (socket.subscriptions.isEmpty()) sockets.remove(socket.id);
        }
    }

    public synchronized void disconnected(String socketId) {
        sockets.remove(socketId);
    }

    @TransactionalEventListener
    public void revoke(AccountWithdrawn event) {
        Set<Long> deleted = new HashSet<>(event.roomIds());
        List<Socket> affected = new ArrayList<>();
        synchronized (this) {
            for (Socket socket : sockets.values()) {
                if (socket.subscriptions.values().stream().anyMatch(deleted::contains)) affected.add(socket);
            }
        }
        for (Socket socket : affected) socket.links.closeSocket(socket.id);
    }
}

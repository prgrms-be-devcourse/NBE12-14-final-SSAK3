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

/** 연결이 여러 방을 구독할 수 있으므로 실제 구독 중인 소켓만 정리한다. 청중 정원 계산과 접속 인원 표시에 쓰도록 구독한 청중도 기억한다. */
@Component
public class RoomSubscriptions {
    // participants 는 구독 ID → 청중 ID. 강연자 구독은 담지 않는다.
    private record Socket(String id, HttpSessionWebSocketLinks links, Map<String, Long> subscriptions,
                          Map<String, Long> participants) {}

    private final Map<String, Socket> sockets = new HashMap<>();
    // 마지막으로 접속 인원을 알린 뒤 구독이 바뀐 강연방. 새로 구독한 화면도 현재 인원을 받도록 구독만 늘어도 담는다.
    private final Set<Long> changedRooms = new HashSet<>();

    // 먼저 추적한 뒤 DB에서 방 권한을 확인한다. 동시에 방이 삭제되어도 구독이 남지 않는다.
    synchronized void track(StompHeaderAccessor headers, long roomId) {
        var attributes = headers.getSessionAttributes();
        String id = headers.getSessionId();
        if (attributes == null || headers.getSubscriptionId() == null
                || !(attributes.get(HttpSessionWebSocketLinks.HANDSHAKE_ATTRIBUTE) instanceof HttpSessionWebSocketLinks links)
                || !links.isActive(id)) {
            throw new AccessDeniedException("유효한 WebSocket 구독이 필요합니다.");
        }
        Socket socket = sockets.computeIfAbsent(id, key -> new Socket(key, links, new HashMap<>(), new HashMap<>()));
        if (socket.subscriptions.putIfAbsent(headers.getSubscriptionId(), roomId) != null) {
            throw new AccessDeniedException("이미 사용 중인 구독 ID입니다.");
        }
        changedRooms.add(roomId);
    }

    synchronized void unsubscribe(StompHeaderAccessor headers) {
        Socket socket = sockets.get(headers.getSessionId());
        if (socket != null) {
            Long roomId = socket.subscriptions.remove(headers.getSubscriptionId());
            if (socket.participants.remove(headers.getSubscriptionId()) != null) changedRooms.add(roomId);
            if (socket.subscriptions.isEmpty()) sockets.remove(socket.id);
        }
    }

    /** 권한 확인을 마친 청중의 구독에 청중 ID 를 붙인다. 그 사이 구독이 해제됐거나 연결이 끊겼으면 아무것도 하지 않는다. */
    synchronized void identifyParticipant(StompHeaderAccessor headers, long participantId) {
        Socket socket = sockets.get(headers.getSessionId());
        if (socket != null && socket.subscriptions.containsKey(headers.getSubscriptionId())) {
            socket.participants.put(headers.getSubscriptionId(), participantId);
            changedRooms.add(socket.subscriptions.get(headers.getSubscriptionId()));
        }
    }

    /** 지금 그 강연방을 구독 중인 청중 ID. 한 청중이 여러 연결로 구독해도 한 번만 담는다. */
    public synchronized Set<Long> connectedParticipants(long roomId) {
        Set<Long> participantIds = new HashSet<>();
        for (Socket socket : sockets.values()) {
            socket.participants.forEach((subscriptionId, participantId) -> {
                if (Long.valueOf(roomId).equals(socket.subscriptions.get(subscriptionId))) {
                    participantIds.add(participantId);
                }
            });
        }
        return participantIds;
    }

    /** 마지막 호출 뒤 구독이 바뀐 강연방과 그 방의 접속 중인 청중 수. 돌려준 방은 다시 바뀔 때까지 담지 않는다. */
    public synchronized Map<Long, Integer> drainChangedAudienceCounts() {
        Map<Long, Integer> counts = new HashMap<>();
        for (Long roomId : changedRooms) {
            counts.put(roomId, connectedParticipants(roomId).size());
        }
        changedRooms.clear();
        return counts;
    }

    public synchronized void disconnected(String socketId) {
        Socket socket = sockets.remove(socketId);
        if (socket != null) {
            socket.participants.keySet().forEach(subscriptionId -> changedRooms.add(socket.subscriptions.get(subscriptionId)));
        }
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

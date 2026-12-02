package com.react.global.websocket;

import com.react.auth.event.AccountWithdrawn;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 연결이 여러 방을 구독할 수 있으므로 실제 구독 중인 소켓만 정리한다. 청중 정원 계산, 접속 인원 표시,
 * 투표 분모에 쓰도록 구독한 청중도 기억한다.
 */
@Component
public class RoomSubscriptions {
    // 연결이 끊긴 청중을 이 시간 동안은 접속 중으로 센다. 잠깐 끊겼다 다시 연결되는 사이에 투표가 마감되어도 분모에서 빠지지 않게 한다.
    static final Duration RECONNECT_GRACE = Duration.ofSeconds(30);

    // participants 는 구독 ID → 청중 ID. 강연자 구독은 담지 않는다.
    private record Socket(String id, HttpSessionWebSocketLinks links, Map<String, Long> subscriptions,
                          Map<String, Long> participants) {}

    private final Clock clock;
    private final Map<String, Socket> sockets = new HashMap<>();
    // 강연방 → (연결이 끊긴 청중 → 끊긴 시각). 유예 시간이 지나면 지운다.
    private final Map<Long, Map<Long, Instant>> recentlyLeft = new HashMap<>();
    // 마지막으로 접속 인원을 알린 뒤 구독이 바뀐 강연방. 새로 구독한 화면도 현재 인원을 받도록 구독만 늘어도 담는다.
    private final Set<Long> changedRooms = new HashSet<>();

    public RoomSubscriptions() {
        this(Clock.systemUTC());
    }

    RoomSubscriptions(Clock clock) {
        this.clock = clock;
    }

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
            Long participantId = socket.participants.remove(headers.getSubscriptionId());
            if (participantId != null) {
                changedRooms.add(roomId);
                markLeftIfGone(roomId, participantId);
            }
            if (socket.subscriptions.isEmpty()) sockets.remove(socket.id);
        }
    }

    /** 권한 확인을 마친 청중의 구독에 청중 ID 를 붙인다. 그 사이 구독이 해제됐거나 연결이 끊겼으면 아무것도 하지 않는다. */
    synchronized void identifyParticipant(StompHeaderAccessor headers, long participantId) {
        Socket socket = sockets.get(headers.getSessionId());
        if (socket != null && socket.subscriptions.containsKey(headers.getSubscriptionId())) {
            Long roomId = socket.subscriptions.get(headers.getSubscriptionId());
            socket.participants.put(headers.getSubscriptionId(), participantId);
            changedRooms.add(roomId);
            // 유예 시간 안에 다시 연결했으면 끊긴 기록을 지운다.
            Map<Long, Instant> left = recentlyLeft.get(roomId);
            if (left != null) {
                left.remove(participantId);
                if (left.isEmpty()) recentlyLeft.remove(roomId);
            }
        }
    }

    /**
     * 지금 그 강연방을 구독 중인 청중 ID와, 연결이 끊긴 지 RECONNECT_GRACE 가 지나지 않은 청중 ID.
     * 한 청중이 여러 연결로 구독해도 한 번만 담는다.
     */
    public synchronized Set<Long> connectedParticipants(long roomId) {
        Set<Long> participantIds = subscribedParticipants(roomId);
        Instant now = clock.instant();
        recentlyLeft.getOrDefault(roomId, Map.of()).forEach((participantId, leftAt) -> {
            if (withinGrace(leftAt, now)) participantIds.add(participantId);
        });
        return participantIds;
    }

    /** 마지막 호출 뒤 구독이 바뀐 강연방과 그 방의 접속 중인 청중 수. 돌려준 방은 다시 바뀔 때까지 담지 않는다. */
    public synchronized Map<Long, Integer> drainChangedAudienceCounts() {
        expireRecentlyLeft();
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
            socket.participants.forEach((subscriptionId, participantId) -> {
                Long roomId = socket.subscriptions.get(subscriptionId);
                changedRooms.add(roomId);
                markLeftIfGone(roomId, participantId);
            });
        }
    }

    // 지금 그 방을 구독 중인 청중만. 유예 중인 청중은 넣지 않는다.
    private Set<Long> subscribedParticipants(long roomId) {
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

    // 다른 연결이나 다른 구독으로 그 방에 아직 남아 있으면 떠난 것으로 보지 않는다.
    private void markLeftIfGone(long roomId, long participantId) {
        if (!subscribedParticipants(roomId).contains(participantId)) {
            recentlyLeft.computeIfAbsent(roomId, key -> new HashMap<>()).put(participantId, clock.instant());
        }
    }

    // 유예 시간이 지난 청중을 지우고, 그 방은 인원이 줄었으니 다시 알린다.
    private void expireRecentlyLeft() {
        Instant now = clock.instant();
        recentlyLeft.entrySet().removeIf(room -> {
            if (room.getValue().values().removeIf(leftAt -> !withinGrace(leftAt, now))) {
                changedRooms.add(room.getKey());
            }
            return room.getValue().isEmpty();
        });
    }

    private static boolean withinGrace(Instant leftAt, Instant now) {
        return now.isBefore(leftAt.plus(RECONNECT_GRACE));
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

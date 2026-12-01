package com.react.room.service;

import com.react.room.dto.ConfusionSignalCount;
import com.react.room.dto.MyConfusionSignal;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 단일 실시간 서버에서 최근 1분간만 유지한다. 투표 응답이나 강연 기록에 저장하지 않는다. */
final class ConfusionSignalWindow {
    private static final long WINDOW_MS = Duration.ofMinutes(1).toMillis();

    private final Map<Long, Map<Long, Long>> expiriesByRoom = new HashMap<>();
    private final Clock clock;
    private long revision;

    ConfusionSignalWindow(Clock clock) {
        this.clock = clock;
    }

    record Submission(MyConfusionSignal receipt, ConfusionSignalCount update) {}

    synchronized Submission submit(long roomId, long participantId) {
        long now = clock.millis();
        var expiries = expiriesByRoom.computeIfAbsent(roomId, ignored -> new HashMap<>());
        Long previous = expiries.get(participantId);
        if (previous != null && previous > now) {
            return new Submission(new MyConfusionSignal(previous, now), null);
        }
        expiries.values().removeIf(expiry -> expiry <= now);
        long expiry = now + WINDOW_MS;
        expiries.put(participantId, expiry);
        return new Submission(new MyConfusionSignal(expiry, now),
                new ConfusionSignalCount(roomId, expiries.size(), ++revision));
    }

    synchronized MyConfusionSignal mine(long roomId, long participantId) {
        long now = clock.millis();
        Long expiry = expiriesByRoom.getOrDefault(roomId, Map.of()).get(participantId);
        return new MyConfusionSignal(expiry != null && expiry > now ? expiry : null, now);
    }

    synchronized ConfusionSignalCount snapshot(long roomId) {
        long now = clock.millis();
        // 조회 사이에 만료된 인원은 즉시 제외하되, 백그라운드 정리가 다른 접속에도 감소를 방송하게 둔다.
        var expiries = expiriesByRoom.getOrDefault(roomId, Map.of());
        int count = (int) expiries.values().stream().filter(expiry -> expiry > now).count();
        return new ConfusionSignalCount(roomId, count, ++revision);
    }

    synchronized List<ConfusionSignalCount> expire() {
        long now = clock.millis();
        List<ConfusionSignalCount> changes = new ArrayList<>();
        var rooms = expiriesByRoom.entrySet().iterator();
        while (rooms.hasNext()) {
            var room = rooms.next();
            var expiries = room.getValue();
            if (expiries.values().removeIf(expiry -> expiry <= now)) {
                changes.add(new ConfusionSignalCount(room.getKey(), expiries.size(), ++revision));
                if (expiries.isEmpty()) {
                    rooms.remove();
                }
            }
        }
        return changes;
    }
}

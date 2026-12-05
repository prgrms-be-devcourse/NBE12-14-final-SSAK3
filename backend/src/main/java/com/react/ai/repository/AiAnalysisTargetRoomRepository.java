package com.react.ai.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

@Repository
@RequiredArgsConstructor
public class AiAnalysisTargetRoomRepository {
    private final JdbcClient jdbc;

    public List<LiveRoom> findLiveRoomsWithStartedAt() {
        return jdbc.sql("""
                SELECT r.id AS room_id, r.started_at
                FROM lecture_rooms r
                JOIN users u ON u.id = r.host_user_id
                WHERE r.status = 'LIVE'
                  AND r.started_at IS NOT NULL
                  AND u.warmup_account = FALSE
                ORDER BY r.id
                """).query(LiveRoom.class).list();
    }

    public record LiveRoom(long roomId, LocalDateTime startedAt) {
    }
}

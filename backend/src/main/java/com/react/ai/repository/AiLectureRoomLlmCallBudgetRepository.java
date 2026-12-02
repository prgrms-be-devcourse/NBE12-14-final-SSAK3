package com.react.ai.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Gemini 호출 전에만 갱신하는 강연방별 영속 예산이다. */
@Repository
@RequiredArgsConstructor
public class AiLectureRoomLlmCallBudgetRepository {
    private final JdbcClient jdbc;

    public void ensureRoom(long roomId) {
        jdbc.sql("""
                INSERT INTO ai_lecture_room_llm_call_budgets(
                    lecture_room_id, reserved_call_count, created_at, updated_at
                ) VALUES (?, 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                ON DUPLICATE KEY UPDATE lecture_room_id = VALUES(lecture_room_id)
                """).param(roomId).update();
    }

    /** 조건부 UPDATE가 성공한 경우에만 외부 Gemini 호출을 시작할 수 있다. */
    public boolean reserveOne(long roomId, int maxCallsPerRoom) {
        return jdbc.sql("""
                UPDATE ai_lecture_room_llm_call_budgets
                SET reserved_call_count = reserved_call_count + 1,
                    updated_at = CURRENT_TIMESTAMP
                WHERE lecture_room_id = ?
                  AND reserved_call_count < ?
                """).params(roomId, maxCallsPerRoom).update() == 1;
    }

    public int reservedCallCount(long roomId) {
        return jdbc.sql("""
                SELECT reserved_call_count
                FROM ai_lecture_room_llm_call_budgets
                WHERE lecture_room_id = ?
                """).param(roomId).query(Integer.class).optional().orElse(0);
    }
}

package com.react.auth.repository;

import com.react.room.entity.LectureRoomStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
@RequiredArgsConstructor
public class WithdrawalRepository {
    private static final String OWNED_ROOMS = "(SELECT id FROM lecture_rooms WHERE host_user_id = ?)";
    private final JdbcClient jdbc;

    public record OwnedRoom(long id, LectureRoomStatus status, String title, Long reportId) {}

    public List<OwnedRoom> ownedRooms(long hostId, boolean lock) {
        String sql = """
                SELECT r.id, r.status, r.title, p.id AS report_id
                FROM lecture_rooms r LEFT JOIN lecture_reports p ON p.lecture_room_id = r.id
                WHERE r.host_user_id = ? ORDER BY r.id
                """;
        return jdbc.sql(lock ? sql + " FOR UPDATE" : sql).param(hostId).query((row, index) ->
                new OwnedRoom(row.getLong("id"), LectureRoomStatus.valueOf(row.getString("status")),
                        row.getString("title"), row.getObject("report_id", Long.class))).list();
    }

    public void deleteReportExports(long hostId) {
        // PDF 내보내기(V19)가 설치된 환경에서는 보고서와 계정에 걸린 FK를 먼저 해제한다.
        // 항목·재시도 행은 헤더에 종속되며 DB에 남지 않은 파일은 PDF 정리 작업자가 회수한다.
        boolean installed = jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM information_schema.tables
                              WHERE table_schema = DATABASE() AND table_name = 'report_exports')
                """).query(Boolean.class).single();
        if (installed) {
            jdbc.sql("DELETE FROM report_exports WHERE host_user_id = ?").param(hostId).update();
        }
    }

    public void deleteOwnedRooms(long hostId) {
        // 커밋 뒤 원격 결과를 받아도 보고서를 다시 만들지 않고 삭제만 할 수 있게 한다.
        jdbc.sql("""
                INSERT INTO withdrawn_report_attempts(attempt_key, response_id, next_action_at)
                SELECT a.attempt_key, a.response_id, UTC_TIMESTAMP(6) FROM report_generation_attempts a
                JOIN lecture_reports p ON p.id = a.report_id JOIN lecture_rooms r ON r.id = p.lecture_room_id
                WHERE r.host_user_id = ? AND a.state <> 'FINISHED'
                """).param(hostId).update();
        // 시도·슬롯·알림 outbox는 기존 FK의 CASCADE/SET NULL 규칙을 따른다.
        deleteForOwnedRooms("DELETE FROM lecture_reports WHERE lecture_room_id IN ", hostId);

        // 종료 직후에는 비동기 작업자가 같은 분석과 하위 레코드를 갱신 중일 수 있다.
        jdbc.sql("SELECT id FROM ai_analyses WHERE lecture_room_id IN " + OWNED_ROOMS + " ORDER BY id FOR UPDATE")
                .param(hostId).query(Long.class).list();
        deleteForOwnedRooms("""
                DELETE gm FROM ai_topic_group_messages gm JOIN ai_topic_groups g ON g.id = gm.topic_group_id
                JOIN ai_analyses a ON a.id = g.analysis_id WHERE a.lecture_room_id IN
                """, hostId);
        deleteForOwnedRooms("DELETE g FROM ai_topic_groups g JOIN ai_analyses a ON a.id = g.analysis_id WHERE a.lecture_room_id IN ", hostId);
        deleteForOwnedRooms("DELETE b FROM ai_analysis_batches b JOIN ai_analyses a ON a.id = b.analysis_id WHERE a.lecture_room_id IN ", hostId);
        deleteForOwnedRooms("DELETE u FROM ai_llm_call_usages u JOIN ai_analyses a ON a.id = u.analysis_id WHERE a.lecture_room_id IN ", hostId);
        deleteForOwnedRooms("DELETE FROM ai_analyses WHERE lecture_room_id IN ", hostId);
        deleteForOwnedRooms("DELETE FROM ai_analysis_finalizations WHERE lecture_room_id IN ", hostId);
        deleteForOwnedRooms("DELETE s FROM stt_segments s JOIN stt_sessions t ON t.id = s.stt_session_id WHERE t.lecture_room_id IN ", hostId);
        deleteForOwnedRooms("DELETE g FROM stt_gaps g JOIN stt_sessions t ON t.id = g.stt_session_id WHERE t.lecture_room_id IN ", hostId);
        deleteForOwnedRooms("DELETE FROM stt_sessions WHERE lecture_room_id IN ", hostId);
        deleteForOwnedRooms("DELETE r FROM poll_responses r JOIN polls p ON p.id = r.poll_id WHERE p.lecture_room_id IN ", hostId);
        deleteForOwnedRooms("DELETE o FROM poll_options o JOIN polls p ON p.id = o.poll_id WHERE p.lecture_room_id IN ", hostId);
        deleteForOwnedRooms("DELETE FROM polls WHERE lecture_room_id IN ", hostId);
        deleteForOwnedRooms("DELETE FROM chat_messages WHERE lecture_room_id IN ", hostId);
        deleteForOwnedRooms("DELETE FROM lecture_participants WHERE lecture_room_id IN ", hostId);
        jdbc.sql("DELETE FROM lecture_rooms WHERE host_user_id = ?").param(hostId).update();
    }

    private void deleteForOwnedRooms(String sql, long hostId) {
        jdbc.sql(sql + OWNED_ROOMS).param(hostId).update();
    }
}

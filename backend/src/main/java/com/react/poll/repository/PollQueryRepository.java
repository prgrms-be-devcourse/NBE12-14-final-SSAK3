package com.react.poll.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/** 엔티티가 없는 강연방 테이블을 확인하고 잠그는 저장소. */
@Repository
@RequiredArgsConstructor
public class PollQueryRepository {
    private final JdbcClient jdbc;

    public record RoomInfo(String status, String hostEmail) { }

    /** 강연방 소유자만 읽는 조회. 잠그지 않는다. */
    public Optional<RoomInfo> findRoom(long roomId) {
        return jdbc.sql("""
                        SELECT r.status, u.email FROM lecture_rooms r
                        JOIN users u ON u.id = r.host_user_id WHERE r.id = ?
                        """)
                .param(roomId)
                .query((rs, rowNum) -> new RoomInfo(rs.getString("status"), rs.getString("email")))
                .optional();
    }

    /**
     * 참여자가 해당 강연방 소속인지 확인하며 그 청중 행을 쓰기 잠금한다. 다른 강연방의 참여자 ID 로는 응답할 수 없다.
     * 같은 청중의 동시 응답만 한 줄로 세우고, 다른 청중의 응답은 막지 않는다.
     * 그래서 투표 행은 공유 잠금으로도 첫 응답이 두 번 저장되지 않는다.
     */
    public boolean lockParticipant(long roomId, long participantId) {
        return jdbc.sql("SELECT id FROM lecture_participants WHERE id = ? AND lecture_room_id = ? FOR UPDATE")
                .params(participantId, roomId)
                .query(Long.class)
                .optional()
                .isPresent();
    }

    /** 이 투표에 응답한 청중 ID. 응답한 뒤 접속을 끊은 청중도 투표 분모에 넣기 위해 쓴다. */
    public Set<Long> findRespondentIds(long pollId) {
        return new HashSet<>(jdbc.sql("SELECT participant_id FROM poll_responses WHERE poll_id = ?")
                .param(pollId)
                .query(Long.class)
                .list());
    }

    /** 강연방에 joinedBefore 전에 입장한 청중 ID. 제한 시간 정각부터는 투표에 참여할 수 없으므로 마감 후 입장자를 거른다. */
    public Set<Long> findParticipantIdsJoinedBefore(long roomId, Instant joinedBefore) {
        return new HashSet<>(jdbc.sql("SELECT id FROM lecture_participants WHERE lecture_room_id = ? AND joined_at < ?")
                .params(roomId, LocalDateTime.ofInstant(joinedBefore, ZoneId.of("Asia/Seoul")))
                .query(Long.class)
                .list());
    }

    /**
     * 쓰기 잠금 읽기. 같은 강연방의 투표 생성이 한 줄로 처리되어 열린 투표가 둘이 되지 않고,
     * 강연 종료의 UPDATE 와도 순서가 갈린다. 잠금 순서는 강연방 → 투표.
     */
    public Optional<RoomInfo> lockRoomForUpdate(long roomId) {
        return jdbc.sql("""
                        SELECT r.status, u.email FROM lecture_rooms r
                        JOIN users u ON u.id = r.host_user_id WHERE r.id = ? FOR UPDATE OF r
                        """)
                .param(roomId)
                .query((rs, rowNum) -> new RoomInfo(rs.getString("status"), rs.getString("email")))
                .optional();
    }

    /** 공유 잠금 읽기. 강연 종료(UPDATE)는 이 트랜잭션이 끝날 때까지 기다린다. */
    public Optional<RoomInfo> lockRoomForShare(long roomId) {
        return jdbc.sql("""
                        SELECT r.status, u.email FROM lecture_rooms r
                        JOIN users u ON u.id = r.host_user_id WHERE r.id = ? FOR SHARE OF r
                        """)
                .param(roomId)
                .query((rs, rowNum) -> new RoomInfo(rs.getString("status"), rs.getString("email")))
                .optional();
    }
}

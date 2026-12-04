package com.react.room.repository;

import com.react.room.entity.LectureParticipant;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface LectureParticipantRepository
        extends JpaRepository<LectureParticipant, Long> {

    @Query("""
        SELECT p FROM LectureParticipant p
        JOIN FETCH p.lectureRoom
        WHERE p.participantTokenHash = :participantTokenHash
        """)
    Optional<LectureParticipant> findByParticipantTokenHash(
            @Param("participantTokenHash") String participantTokenHash
    );

    @Transactional
    @Modifying
    @Query("""
            update LectureParticipant p set p.recordingNoticeVersion = :version, p.recordingNoticeAcceptedAt = :acceptedAt
            where p.id = :id and (p.recordingNoticeVersion is null or p.recordingNoticeVersion <> :version
                or p.recordingNoticeAcceptedAt is null)
            """)
    void acceptRecordingNotice(@Param("id") long id, @Param("version") String version,
                               @Param("acceptedAt") LocalDateTime acceptedAt);

    // 강연방에 since 이후로 입장한 청중 ID 조회
    @Query("select p.id from LectureParticipant p where p.lectureRoom.id = :roomId and p.joinedAt >= :since")
    List<Long> findIdsJoinedSince(@Param("roomId") Long roomId, @Param("since") LocalDateTime since);

    @Modifying
    @Query("delete from LectureParticipant p where p.lectureRoom.id = :roomId")
    void deleteAllInRoom(@Param("roomId") Long roomId);
}

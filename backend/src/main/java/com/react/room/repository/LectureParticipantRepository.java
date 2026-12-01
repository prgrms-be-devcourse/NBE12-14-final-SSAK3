package com.react.room.repository;

import com.react.room.entity.LectureParticipant;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface LectureParticipantRepository
        extends JpaRepository<LectureParticipant, Long> {

    @EntityGraph(attributePaths = "lectureRoom")
    Optional<LectureParticipant> findByParticipantTokenHash(
            String participantTokenHash
    );

    // 강연방에 since 이후로 입장한 청중 ID 조회
    @Query("select p.id from LectureParticipant p where p.lectureRoom.id = :roomId and p.joinedAt >= :since")
    List<Long> findIdsJoinedSince(@Param("roomId") Long roomId, @Param("since") LocalDateTime since);

    @Modifying
    @Query("delete from LectureParticipant p where p.lectureRoom.id = :roomId")
    void deleteAllInRoom(@Param("roomId") Long roomId);
}

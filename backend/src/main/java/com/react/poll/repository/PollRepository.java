package com.react.poll.repository;

import com.react.poll.entity.Poll;
import com.react.poll.entity.PollStatus;
import com.react.poll.entity.PollType;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface PollRepository extends JpaRepository<Poll, Long> {

    List<Poll> findByLectureRoomIdAndStatus(Long lectureRoomId, PollStatus status);

    /** 제한 시간이 지났지만 아직 OPEN 으로 남은 투표. 한 번에 너무 많이 처리하지 않도록 오래된 것부터 끊어서 읽는다. */
    List<Poll> findTop100ByStatusAndClosesAtLessThanEqualOrderByClosesAtAsc(PollStatus status, Instant now);

    @EntityGraph(attributePaths = "options")
    List<Poll> findByLectureRoomIdOrderByIdDesc(Long lectureRoomId);

    /** 한 강연방의 같은 종류 투표를 만든 순서대로. 이해도 체크 라운드 비교에 쓴다. */
    @EntityGraph(attributePaths = "options")
    List<Poll> findByLectureRoomIdAndTypeOrderByIdAsc(Long lectureRoomId, PollType type);

    /** 마감·만료용 쓰기 잠금. 진행 중인 응답(공유 잠금)이 커밋될 때까지 기다린 뒤 최신 값을 읽는다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Poll p where p.id = :pollId and p.lectureRoomId = :roomId")
    Optional<Poll> findForUpdate(@Param("roomId") Long roomId, @Param("pollId") Long pollId);

    /**
     * 응답 저장용 공유 잠금. 여러 청중의 응답은 함께 진행하고, 쓰기 잠금을 잡는 마감·만료와는 순서가 갈린다.
     * 마감은 진행 중인 응답이 커밋될 때까지 기다리고, 마감 뒤에 들어온 응답은 마감된 상태를 읽는다.
     */
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("select p from Poll p where p.id = :pollId and p.lectureRoomId = :roomId")
    Optional<Poll> findForShare(@Param("roomId") Long roomId, @Param("pollId") Long pollId);
}

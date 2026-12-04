package com.react.poll.service;

import com.react.global.exception.BusinessException;
import com.react.global.exception.ErrorCode;
import com.react.global.websocket.RoomSubscriptions;
import com.react.poll.dto.CreatePollRequest;
import com.react.poll.dto.MyPollResponseView;
import com.react.poll.dto.PollCloseView;
import com.react.poll.dto.PollLifecycleEvent;
import com.react.poll.dto.PollListView;
import com.react.poll.dto.PollOptionResultView;
import com.react.poll.dto.PollOptionView;
import com.react.poll.dto.PollResponseView;
import com.react.poll.dto.PollResultView;
import com.react.poll.dto.PollView;
import com.react.poll.dto.UnderstandingRoundView;
import com.react.poll.dto.UnderstandingRoundsView;
import com.react.poll.entity.Poll;
import com.react.poll.entity.PollCloseReason;
import com.react.poll.entity.PollResponse;
import com.react.poll.entity.PollStatus;
import com.react.poll.entity.PollType;
import com.react.poll.entity.UnderstandingStatus;
import com.react.poll.repository.PollQueryRepository;
import com.react.poll.repository.PollRepository;
import com.react.poll.repository.PollResponseRepository;
import com.react.room.service.LectureParticipantService;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class PollService {
    static final int DEFAULT_DURATION_SECONDS = 60;
    static final int MIN_DURATION_SECONDS = 10;
    static final int MAX_DURATION_SECONDS = 300;
    static final String DEFAULT_UNDERSTANDING_QUESTION = "지금 설명을 이해하셨나요?";
    static final int DEFAULT_LOW_UNDERSTANDING_MIN_COUNT = 3;
    static final double DEFAULT_LOW_UNDERSTANDING_RATIO = 40.0;
    private static final int MIN_OPTIONS = 2;
    private static final int MAX_OPTIONS = 5;
    private static final int MAX_QUESTION_LENGTH = 500;
    private static final int MAX_OPTION_LENGTH = 255;

    private final PollRepository polls;
    private final PollResponseRepository responses;
    private final PollQueryRepository rooms;
    private final RoomSubscriptions subscriptions;
    private final ApplicationEventPublisher events;
    private final LectureParticipantService participants;

    @Transactional
    public PollView create(long roomId, String hostEmail, CreatePollRequest request) {
        // 강연방 행을 쓰기 잠금으로 읽어 같은 방의 투표 생성을 한 줄로 세우고, 강연 종료와의 순서도 가른다.
        var room = rooms.lockRoomForUpdate(roomId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ROOM_NOT_FOUND));
        requireOwner(room, hostEmail);
        requireLive(room.status());

        PollType type = request.type() == null ? PollType.GENERAL : request.type();
        int duration = request.durationSeconds() == null ? DEFAULT_DURATION_SECONDS : request.durationSeconds();
        if (duration < MIN_DURATION_SECONDS || duration > MAX_DURATION_SECONDS) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }

        Instant now = now();
        // 스케줄러가 아직 마감하지 못한 만료 투표는 여기서 먼저 마감한다. 시간이 남은 투표가 있을 때만 거절한다.
        for (Poll open : polls.findByLectureRoomIdAndStatus(roomId, PollStatus.OPEN)) {
            if (!open.isExpired(now)) {
                throw new BusinessException(ErrorCode.POLL_ALREADY_OPEN);
            }
            open.expire(participantsAtTimeout(open));
            publishClosed(open);
        }

        Poll poll = type == PollType.UNDERSTANDING
                ? Poll.understanding(roomId, understandingQuestion(request.question()), now, duration)
                : Poll.general(roomId, generalQuestion(request.question()), generalOptions(request.options()), now, duration);
        PollView view = toView(polls.save(poll), now);
        // 방송은 이 트랜잭션이 커밋된 뒤에 PollLifecycleBroadcaster 가 한다.
        events.publishEvent(new PollLifecycleChangedEvent(roomId, PollLifecycleEvent.created(view)));
        return view;
    }

    /**
     * READ_COMMITTED 로 실행한다. 투표 행 잠금을 기다리는 동안 커밋된 응답도 마감 분모(응답자)에 넣어야 하는데,
     * REPEATABLE_READ 에서는 잠금 전 조회에서 고정된 스냅숏을 읽어 그 응답이 빠지고 응답률이 100%를 넘는다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PollCloseView close(long roomId, long pollId, String hostEmail) {
        // 잠금 순서는 강연방 → 투표. 강연방을 공유 잠금으로 읽어 강연 종료와 순서가 엇갈리지 않게 한다.
        var room = rooms.lockRoomForShare(roomId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ROOM_NOT_FOUND));
        requireOwner(room, hostEmail);

        Poll poll = polls.findForUpdate(roomId, pollId)
                .orElseThrow(() -> new BusinessException(ErrorCode.POLL_NOT_FOUND));
        Instant now = now();
        // 제한 시간이 지난 투표는 이미 마감된 것으로 본다. status 는 스케줄러나 다음 쓰기 요청이 갱신한다.
        if (poll.effectiveStatus(now) == PollStatus.CLOSED) {
            throw new BusinessException(ErrorCode.POLL_ALREADY_CLOSED);
        }
        poll.closeByHost(now, activeParticipants(poll));
        publishClosed(poll);
        return new PollCloseView(poll.getId(), poll.getStatus(), poll.getClosedAt(), poll.getCloseReason());
    }

    /**
     * 청중 참여 쿠키로 참여자를 확인하고, 같은 트랜잭션에서 {@link #respond} 로 응답을 저장한다.
     * 확인과 저장을 따로 하면 요청 한 건이 DB 커넥션을 두 번 빌린다. 투표가 열리면 응답이 한꺼번에 몰리므로
     * 커넥션을 한 번만 빌리도록 묶었다. 참여자 확인은 잠금 없는 조회라 아래 잠금 순서는 그대로다.
     * 오류 순서도 그대로다. 쿠키가 없거나 만료·위조면 401, 다른 방 토큰이면 403, 그다음 선택지가 없으면 400 이다.
     * {@link #respond} 는 같은 객체 안에서 부르므로 그 메서드의 트랜잭션 설정은 적용되지 않는다. 격리 수준을 같게 둔다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PollResponseView respondWithToken(long roomId, long pollId, String participantToken, Long optionId) {
        long participantId = participants.me(roomId, participantToken).participantId();
        if (optionId == null) {
            throw new BusinessException(ErrorCode.INVALID_POLL_OPTION);
        }
        return respond(roomId, pollId, participantId, optionId);
    }

    /**
     * 청중이 투표에 응답하거나 마감 전에 선택을 바꾼다. participantId 는 서버가 확인한 값만 받는다.
     * 잠금 순서는 강연방(공유) → 청중(쓰기) → 투표(공유)다. 같은 투표의 응답끼리는 서로 기다리지 않아 응답이 몰려도
     * DB 커넥션을 쥔 채 줄 서지 않는다. 같은 청중의 동시 요청만 청중 행 잠금으로 한 줄로 서고,
     * 투표 행 쓰기 잠금을 잡는 마감·만료와 강연 종료와는 순서가 갈린다.
     * READ_COMMITTED에서는 첫 응답 조회가 빈 인덱스 구간을 잠그지 않아 다른 투표의 첫 표도 저장할 수 있다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PollResponseView respond(long roomId, long pollId, long participantId, long optionId) {
        var room = rooms.lockRoomForShare(roomId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ROOM_NOT_FOUND));
        if (!rooms.lockParticipant(roomId, participantId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }
        requireLive(room.status());

        Poll poll = polls.findForShare(roomId, pollId)
                .orElseThrow(() -> new BusinessException(ErrorCode.POLL_NOT_FOUND));
        Instant now = now();
        // 마감 판단과 저장이 같은 트랜잭션이라 마감 시각이 지난 요청은 저장되지 않는다.
        if (poll.effectiveStatus(now) == PollStatus.CLOSED) {
            throw new BusinessException(ErrorCode.POLL_CLOSED);
        }
        if (poll.getOptions().stream().noneMatch(option -> option.getId().equals(optionId))) {
            throw new BusinessException(ErrorCode.INVALID_POLL_OPTION);
        }

        var existing = responses.findByPollIdAndParticipantId(pollId, participantId);
        if (existing.isEmpty()) {
            var saved = responses.save(new PollResponse(pollId, optionId, participantId, now));
            events.publishEvent(new PollResponseSavedEvent(roomId, pollId));
            return responseView(saved, true, poll);
        }
        PollResponse response = existing.get();
        boolean changed = !response.getPollOptionId().equals(optionId);
        if (changed) {
            response.changeOption(optionId, now);
            // 방송은 이 트랜잭션이 커밋된 뒤에 PollResultsBroadcaster 가 한다. 선택이 바뀌지 않았으면 알리지 않는다.
            events.publishEvent(new PollResponseSavedEvent(roomId, pollId));
        }
        return responseView(response, changed, poll);
    }

    /**
     * 강연 종료로 진행 중이던 투표를 마감한다. 강연 종료 API 가 방 상태를 ENDED 로 바꾸는 트랜잭션 안에서 호출한다
     * (방 행 UPDATE 가 쓰기 잠금이라 투표 생성·마감과 순서가 갈린다). 이미 제한 시간이 지난 투표는 TIMEOUT 으로 남긴다.
     *
     * @return 마감한 투표 수
     */
    @Transactional
    public int closeOpenPollsOnRoomEnded(long roomId) {
        Instant now = now();
        List<Poll> open = polls.findByLectureRoomIdAndStatus(roomId, PollStatus.OPEN);
        for (Poll poll : open) {
            if (poll.isExpired(now)) {
                poll.expire(participantsAtTimeout(poll));
            } else {
                poll.closeByRoomEnded(now, activeParticipants(poll));
            }
            publishClosed(poll);
        }
        return open.size();
    }

    /**
     * 제한 시간이 지난 투표 하나를 TIMEOUT 으로 마감한다. 그 사이에 강연자가 닫았거나 강연이 끝나 이미 마감됐다면 아무것도 하지 않는다.
     * 잠금 순서는 강연방(공유) → 투표(쓰기)라 수동 마감·응답 저장·강연 종료와 같은 순서로 직렬화된다.
     * 수동 마감과 같은 이유로 READ_COMMITTED 로 실행해, 잠금을 기다리는 동안 커밋된 응답도 분모에 넣는다.
     *
     * @return 이번에 마감했으면 true
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean closeIfExpired(long roomId, long pollId) {
        if (rooms.lockRoomForShare(roomId).isEmpty()) {
            return false;
        }
        Poll poll = polls.findForUpdate(roomId, pollId).orElse(null);
        if (poll == null || poll.getStatus() != PollStatus.OPEN || !poll.isExpired(now())) {
            return false;
        }
        poll.expire(participantsAtTimeout(poll));
        publishClosed(poll);
        return true;
    }

    /** 마감 시각이 지난 OPEN 투표의 (강연방, 투표) 번호. 스케줄러가 하나씩 closeIfExpired 로 넘긴다. */
    public List<long[]> findExpiredPolls() {
        return polls.findTop100ByStatusAndClosesAtLessThanEqualOrderByClosesAtAsc(PollStatus.OPEN, now()).stream()
                .map(poll -> new long[] {poll.getLectureRoomId(), poll.getId()})
                .toList();
    }

    public PollListView list(long roomId, String hostEmail, PollStatus status) {
        var room = rooms.findRoom(roomId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ROOM_NOT_FOUND));
        requireOwner(room, hostEmail);
        return listOf(roomId, status);
    }

    /** 청중 조회. participantId 는 서버가 방별 쿠키로 확인한 값이며, 응답에는 질문·선택지·남은 시간만 있고 집계는 없다. */
    public PollListView listForParticipant(long roomId, PollStatus status) {
        rooms.findRoom(roomId).orElseThrow(() -> new BusinessException(ErrorCode.ROOM_NOT_FOUND));
        return listOf(roomId, status);
    }

    /** 재접속한 청중이 자신의 선택을 복원한다. 응답이 없으면 선택을 비워서 돌려준다. */
    public MyPollResponseView myResponse(long roomId, long pollId, long participantId) {
        Poll poll = polls.findById(pollId)
                .filter(found -> found.getLectureRoomId().equals(roomId))
                .orElseThrow(() -> new BusinessException(ErrorCode.POLL_NOT_FOUND));
        return responses.findFirstByPollIdAndParticipantId(poll.getId(), participantId)
                .map(response -> new MyPollResponseView(poll.getId(), participantId,
                        response.getPollOptionId(), response.getRespondedAt()))
                .orElseGet(() -> new MyPollResponseView(poll.getId(), participantId, null, null));
    }

    /**
     * 투표 결과 집계. 강연방 소유자만 조회하며 진행 중에도 볼 수 있다. 읽기 전용 트랜잭션 하나에서 모두 읽어
     * 같은 시점의 데이터로 계산하므로, 읽는 도중 응답이 들어와도 인원 합계가 어긋나지 않는다. 잠그지 않아 응답 저장을 막지 않는다.
     */
    public PollResultView results(long roomId, long pollId, String hostEmail) {
        var room = rooms.findRoom(roomId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ROOM_NOT_FOUND));
        requireOwner(room, hostEmail);
        return aggregate(roomPoll(roomId, pollId), roomId);
    }

    /**
     * 마감된 이해도 체크를 시간순으로 비교한다. 강연방 소유자만 조회하며, 진행 중인 라운드와 일반 투표는 담지 않는다.
     * 한 읽기 전용 트랜잭션에서 라운드를 모두 집계하므로 같은 시점의 데이터이고, 숫자는 투표 결과 조회와 같은 집계를 쓴다.
     */
    public UnderstandingRoundsView understandingRounds(long roomId, String hostEmail, Integer minCountParam, Double ratioParam) {
        int minCount = minCountParam == null ? DEFAULT_LOW_UNDERSTANDING_MIN_COUNT : minCountParam;
        double ratio = ratioParam == null ? DEFAULT_LOW_UNDERSTANDING_RATIO : ratioParam;
        if (minCount < 1 || !(ratio > 0 && ratio <= 100)) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }
        var room = rooms.findRoom(roomId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ROOM_NOT_FOUND));
        requireOwner(room, hostEmail);

        Instant now = now();
        List<UnderstandingRoundView> rounds = polls.findByLectureRoomIdAndTypeOrderByIdAsc(roomId, PollType.UNDERSTANDING).stream()
                .filter(poll -> poll.effectiveStatus(now) == PollStatus.CLOSED)
                .map(poll -> round(poll, roomId, minCount, ratio))
                .toList();
        return new UnderstandingRoundsView(roomId, ratio, minCount, rounds);
    }

    private UnderstandingRoundView round(Poll poll, long roomId, int minCount, double ratio) {
        PollResultView result = aggregate(poll, roomId);
        Map<UnderstandingStatus, Long> counts = new EnumMap<>(UnderstandingStatus.class);
        for (UnderstandingStatus status : UnderstandingStatus.values()) {
            counts.put(status, 0L);
        }
        result.options().forEach(option -> counts.merge(option.understandingStatus(), option.count(), Long::sum));
        long lack = counts.get(UnderstandingStatus.CONFUSED) + counts.get(UnderstandingStatus.NOT_UNDERSTOOD);
        double lackRatio = PollResultMath.percentage(lack, result.respondedParticipants());
        // 자동 마감이면 closedAt 은 closesAt 이다. 아직 마감 처리 전이라 비어 있어도 같은 값을 쓴다.
        Instant closedAt = poll.getClosedAt() != null ? poll.getClosedAt() : poll.getClosesAt();
        return new UnderstandingRoundView(poll.getId(), poll.getCreatedAt(), closedAt, result.totalParticipants(),
                result.respondedParticipants(), counts, lack, lackRatio,
                PollResultMath.lowUnderstanding(lack, lackRatio, minCount, ratio));
    }

    /**
     * 응답 저장이 커밋된 뒤 방송할 때 쓰는 집계. 소유자 확인은 응답 저장 쪽에서 이미 끝났다.
     * 새 트랜잭션에서 읽으므로, 방금 커밋된 응답이 스냅샷에서 빠지는 일이 없다.
     */
    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public PollResultView currentResults(long roomId, long pollId) {
        return aggregate(roomPoll(roomId, pollId), roomId);
    }

    private void publishClosed(Poll poll) {
        long roomId = poll.getLectureRoomId();
        events.publishEvent(new PollLifecycleChangedEvent(roomId,
                PollLifecycleEvent.closed(roomId, poll.getId(), poll.getClosedAt(), poll.getCloseReason())));
    }

    // 다른 강연방의 투표 번호로는 결과를 볼 수 없다.
    private Poll roomPoll(long roomId, long pollId) {
        return polls.findById(pollId)
                .filter(found -> found.getLectureRoomId().equals(roomId))
                .orElseThrow(() -> new BusinessException(ErrorCode.POLL_NOT_FOUND));
    }

    private PollResultView aggregate(Poll poll, long roomId) {
        long pollId = poll.getId();
        Map<Long, Long> counts = responses.countByOption(pollId).stream()
                .collect(Collectors.toMap(PollResponseRepository.OptionCount::getOptionId,
                        PollResponseRepository.OptionCount::getCount));
        // 응답자 수는 따로 세지 않고 선택지별 인원을 더해 구한다. 그래서 인원 합계가 항상 일치한다.
        long responded = counts.values().stream().mapToLong(Long::longValue).sum();
        Instant now = now();
        long total = resultParticipantCount(poll, now);

        // 응답이 없는 선택지는 쿼리에 나오지 않으므로 선택지 목록을 기준으로 0 을 채운다.
        List<PollOptionResultView> options = poll.getOptions().stream()
                .map(option -> {
                    long count = counts.getOrDefault(option.getId(), 0L);
                    return new PollOptionResultView(option.getId(), option.getContent(), option.getUnderstandingStatus(),
                            count, PollResultMath.percentage(count, responded), PollResultMath.percentage(count, total));
                })
                .toList();
        return new PollResultView(poll.getId(), poll.getType(), poll.effectiveStatus(now), poll.getClosesAt(),
                total, responded, PollResultMath.unresponded(total, responded),
                PollResultMath.percentage(responded, total), options, now);
    }

    private long resultParticipantCount(Poll poll, Instant now) {
        if (poll.getClosedTotalParticipants() != null) {
            return poll.getClosedTotalParticipants();
        }
        if (poll.isExpired(now)) {
            return participantsAtTimeout(poll);
        }
        return activeParticipants(poll);
    }

    /**
     * 투표 분모(전체 참여 인원). 지금 강연방에 접속 중인 청중과 이 투표에 응답한 청중을 합친 수다.
     * 강연자 화면의 접속 중인 청중 수와 같은 기준이라, 떠난 청중이 미응답으로 쌓이지 않는다.
     * 응답한 뒤 나간 청중은 넣어서 응답 인원이 전체를 넘지 않게 한다.
     */
    private long activeParticipants(Poll poll) {
        Set<Long> ids = new HashSet<>(subscriptions.connectedParticipants(poll.getLectureRoomId()));
        ids.addAll(rooms.findRespondentIds(poll.getId()));
        return ids.size();
    }

    /** 시간 만료 마감의 분모. 마감 예정 시각 뒤에 입장한 청중은 참여할 수 없었으므로 뺀다. 응답자는 그대로 넣는다. */
    private long participantsAtTimeout(Poll poll) {
        Set<Long> ids = new HashSet<>(subscriptions.connectedParticipants(poll.getLectureRoomId()));
        ids.retainAll(rooms.findParticipantIdsJoinedBefore(poll.getLectureRoomId(), poll.getClosesAt()));
        ids.addAll(rooms.findRespondentIds(poll.getId()));
        return ids.size();
    }

    private PollListView listOf(long roomId, PollStatus status) {
        Instant now = now();
        List<PollView> views = polls.findByLectureRoomIdOrderByIdDesc(roomId).stream()
                .map(poll -> toView(poll, now))
                .filter(view -> status == null || view.status() == status)
                .toList();
        return new PollListView(views, now);
    }

    private static PollResponseView responseView(PollResponse response, boolean changed, Poll poll) {
        return new PollResponseView(poll.getId(), response.getParticipantId(), response.getPollOptionId(),
                changed, response.getRespondedAt(), poll.getClosesAt());
    }

    private static PollView toView(Poll poll, Instant now) {
        List<PollOptionView> options = poll.getOptions().stream()
                .map(option -> new PollOptionView(option.getId(), option.getContent(),
                        option.getDisplayOrder(), option.getUnderstandingStatus()))
                .toList();
        PollStatus status = poll.effectiveStatus(now);
        // 마감 시각이 지났지만 아직 갱신되지 않은 투표는 TIMEOUT 으로 마감된 것처럼 보여 준다.
        boolean expiredOnly = status != poll.getStatus();
        return new PollView(poll.getId(), poll.getLectureRoomId(), poll.getType(), poll.getQuestion(), status, options,
                (int) Duration.between(poll.getCreatedAt(), poll.getClosesAt()).getSeconds(),
                poll.getCreatedAt(), poll.getClosesAt(),
                expiredOnly ? poll.getClosesAt() : poll.getClosedAt(),
                expiredOnly ? PollCloseReason.TIMEOUT : poll.getCloseReason(), now);
    }

    private static String understandingQuestion(String question) {
        if (question == null || question.isBlank()) {
            return DEFAULT_UNDERSTANDING_QUESTION;
        }
        return text(question, MAX_QUESTION_LENGTH);
    }

    private static String generalQuestion(String question) {
        if (question == null || question.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }
        return text(question, MAX_QUESTION_LENGTH);
    }

    private static List<String> generalOptions(List<String> options) {
        if (options == null || options.size() < MIN_OPTIONS || options.size() > MAX_OPTIONS) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }
        List<String> contents = options.stream().map(option -> {
            if (option == null || option.isBlank()) {
                throw new BusinessException(ErrorCode.INVALID_INPUT);
            }
            return text(option, MAX_OPTION_LENGTH);
        }).toList();
        if (contents.stream().distinct().count() != contents.size()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }
        return contents;
    }

    private static String text(String value, int maxLength) {
        String stripped = value.strip();
        if (stripped.length() > maxLength) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }
        return stripped;
    }

    private static void requireOwner(PollQueryRepository.RoomInfo room, String hostEmail) {
        if (hostEmail == null || !room.hostEmail().equalsIgnoreCase(hostEmail)) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }
    }

    // 투표는 LIVE 강연방에서만 만든다.
    private static void requireLive(String status) {
        if ("ENDED".equals(status)) {
            throw new BusinessException(ErrorCode.ROOM_ENDED);
        }
        if (!"LIVE".equals(status)) {
            throw new BusinessException(ErrorCode.ROOM_NOT_LIVE);
        }
    }

    // DATETIME 은 초 단위라 DB 가 반올림하지 않도록 미리 초로 자른다.
    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.SECONDS);
    }
}

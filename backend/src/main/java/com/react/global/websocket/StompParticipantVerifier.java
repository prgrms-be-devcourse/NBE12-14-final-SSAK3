package com.react.global.websocket;

import com.react.global.exception.BusinessException;
import com.react.global.exception.ErrorCode;
import com.react.room.dto.ParticipantMeResponse;
import com.react.room.event.RoomDeletedEvent;
import com.react.room.service.LectureParticipantService;
import com.react.room.service.ParticipantSessionPolicy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * STOMP 연결의 청중 참여 쿠키를 확인한다. 한 연결에서 확인한 결과는 그 연결이 끝날 때까지 다시 쓴다.
 *
 * 청중 채팅 한 건은 세션 검사, 전송 권한 검사, 채팅 컨트롤러에서 같은 참여자를 확인한다. 매번 DB 를 보면 채팅마다
 * 커넥션을 한 번 더 빌리게 되어, 부하 때 커넥션 대기가 대부분 이 확인에서 생겼다. 그래서 처음 확인한 결과를 STOMP
 * 세션 속성에 두고 재사용한다.
 *
 * 확인 결과가 바뀌는 경우는 세 가지이고, 모두 DB 를 다시 보지 않고 알 수 있다.
 * 만료는 저장한 만료 시각(입장 시각 + 세션 TTL)으로 매번 비교한다. 참여자 삭제는 강연방 삭제 때만 일어나므로
 * {@link RoomDeletedEvent} 를 받은 방은 저장한 결과를 쓰지 않고 DB 로 다시 확인한다. 연결 중에 바뀐 쿠키는
 * 저장한 토큰과 달라 저장한 결과를 쓰지 않는다.
 * 확인에 실패한 쿠키는 그 연결에서 다시 유효해지지 않으므로(없는 토큰·만료·다른 방 토큰) 실패도 저장한다.
 */
@Component
public class StompParticipantVerifier {

    /** CONNECT 에서 만들어 두는 확인 결과 저장소의 세션 속성 이름. 키는 강연방 ID 다. */
    static final String VERIFIED_PARTICIPANTS = "stompVerifiedParticipants";

    private final LectureParticipantService participants;
    private final ParticipantSessionPolicy sessionPolicy;
    private final Clock clock;

    /** 삭제된 강연방 ID 와 삭제를 알게 된 시각. 이 방의 저장된 결과는 쓰지 않는다. */
    private final Map<Long, Instant> deletedRooms = new ConcurrentHashMap<>();

    @Autowired
    public StompParticipantVerifier(LectureParticipantService participants, ParticipantSessionPolicy sessionPolicy) {
        this(participants, sessionPolicy, Clock.systemUTC());
    }

    StompParticipantVerifier(LectureParticipantService participants, ParticipantSessionPolicy sessionPolicy,
                             Clock clock) {
        this.participants = participants;
        this.sessionPolicy = sessionPolicy;
        this.clock = clock;
    }

    /** 확인 결과를 담을 저장소를 연결 시작 때 세션 속성에 만든다. 저장소가 없으면 매번 DB 로 확인한다. */
    static void prepare(Map<String, Object> sessionAttributes) {
        sessionAttributes.putIfAbsent(VERIFIED_PARTICIPANTS, new ConcurrentHashMap<Long, Verified>());
    }

    /**
     * {@link LectureParticipantService#me} 와 같은 결과를 돌려준다. 실패하면 같은 오류 코드의 BusinessException 을 던진다.
     * 같은 연결·방·쿠키로 확인한 적이 있으면 DB 를 보지 않는다. 성공한 결과는 만료 시각 전까지만 쓴다.
     */
    public ParticipantMeResponse me(Map<String, Object> sessionAttributes, long roomId, String token) {
        Map<Long, Verified> cache = cache(sessionAttributes);
        if (cache == null) {
            return participants.me(roomId, token);
        }

        Verified cached = cache.get(roomId);
        if (cached != null && cached.sameToken(token) && !deletedRooms.containsKey(roomId)) {
            if (cached.failure() != null) {
                throw new BusinessException(cached.failure());
            }
            if (clock.instant().isBefore(cached.expiresAt())) {
                return cached.response();
            }
        }

        try {
            ParticipantMeResponse response = participants.me(roomId, token);
            cache.put(roomId, Verified.success(token, response, response.joinedAt().plus(sessionPolicy.ttl())));
            return response;
        } catch (BusinessException e) {
            cache.put(roomId, Verified.failure(token, e.getErrorCode()));
            throw e;
        }
    }

    /**
     * 강연방이 삭제되면 그 방의 참여자도 함께 삭제된다. 삭제 트랜잭션 안에서 바로 표시해, 커밋 전후에 읽어 저장한 결과도
     * 쓰지 않게 한다. 강연방 ID 는 다시 쓰이지 않고 저장한 결과는 세션 TTL 이 지나면 쓰지 않으므로, 그보다 오래된 표시는 지운다.
     */
    @EventListener
    public void onRoomDeleted(RoomDeletedEvent event) {
        Instant now = clock.instant();
        deletedRooms.values().removeIf(deletedAt -> !now.isBefore(deletedAt.plus(sessionPolicy.ttl())));
        deletedRooms.put(event.roomId(), now);
    }

    @SuppressWarnings("unchecked")
    private static Map<Long, Verified> cache(Map<String, Object> sessionAttributes) {
        Object stored = sessionAttributes == null ? null : sessionAttributes.get(VERIFIED_PARTICIPANTS);
        return stored instanceof ConcurrentHashMap<?, ?> map ? (Map<Long, Verified>) map : null;
    }

    private record Verified(String token, ParticipantMeResponse response, Instant expiresAt, ErrorCode failure) {
        static Verified success(String token, ParticipantMeResponse response, Instant expiresAt) {
            return new Verified(token, response, expiresAt, null);
        }

        static Verified failure(String token, ErrorCode failure) {
            return new Verified(token, null, null, failure);
        }

        boolean sameToken(String requestedToken) {
            return Objects.equals(token, requestedToken);
        }
    }
}

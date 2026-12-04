package com.react.global.websocket;

import com.react.global.exception.BusinessException;
import com.react.room.dto.ParticipantMeResponse;
import com.react.room.service.LectureParticipantService;
import com.react.room.service.ParticipantSessionPolicy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * STOMP 연결의 청중 참여 쿠키를 확인한다. 같은 연결에서 방금 확인한 결과는 잠깐 다시 쓴다.
 *
 * 청중 채팅 한 건은 세션 검사, 전송 권한 검사, 채팅 컨트롤러에서 같은 참여자를 세 번 확인한다.
 * 매번 DB 를 조회하면 부하 때 CPU 와 커넥션을 많이 쓰므로, 확인 결과를 STOMP 세션 속성에 두고
 * {@link #REVERIFY_AFTER} 동안만 재사용한다. 그 뒤에는 다시 DB 로 확인해 삭제된 참여자를 걸러 낸다.
 * 만료 시각(입장 시각 + 세션 TTL)은 재사용할 때도 매번 확인한다.
 */
@Component
public class StompParticipantVerifier {

    /** CONNECT 에서 만들어 두는 확인 결과 저장소의 세션 속성 이름. 키는 강연방 ID 다. */
    static final String VERIFIED_PARTICIPANTS = "stompVerifiedParticipants";

    /** 한 메시지가 인터셉터에서 컨트롤러까지 가는 동안 결과를 공유할 수 있을 만큼만 둔다. */
    static final Duration REVERIFY_AFTER = Duration.ofSeconds(5);

    private final LectureParticipantService participants;
    private final ParticipantSessionPolicy sessionPolicy;
    private final Clock clock;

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
     * {@link LectureParticipantService#me} 와 같은 결과를 돌려준다. 실패하면 같은 BusinessException 을 던진다.
     * 같은 연결·방·쿠키로 {@link #REVERIFY_AFTER} 안에 확인한 적이 있고 아직 만료 전이면 DB 를 보지 않는다.
     */
    public ParticipantMeResponse me(Map<String, Object> sessionAttributes, long roomId, String token) {
        Map<Long, Verified> cache = cache(sessionAttributes);
        if (cache == null) {
            return participants.me(roomId, token);
        }

        Instant now = clock.instant();
        Verified cached = cache.get(roomId);
        if (cached != null && cached.reusable(token, now)) {
            return cached.response();
        }

        try {
            ParticipantMeResponse response = participants.me(roomId, token);
            cache.put(roomId, new Verified(token, response, now.plus(REVERIFY_AFTER),
                    response.joinedAt().plus(sessionPolicy.ttl())));
            return response;
        } catch (BusinessException e) {
            cache.remove(roomId);
            throw e;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<Long, Verified> cache(Map<String, Object> sessionAttributes) {
        Object stored = sessionAttributes == null ? null : sessionAttributes.get(VERIFIED_PARTICIPANTS);
        return stored instanceof ConcurrentHashMap<?, ?> map ? (Map<Long, Verified>) map : null;
    }

    private record Verified(String token, ParticipantMeResponse response, Instant reverifyAt, Instant expiresAt) {
        boolean reusable(String requestedToken, Instant now) {
            return Objects.equals(token, requestedToken) && now.isBefore(reverifyAt) && now.isBefore(expiresAt);
        }
    }
}

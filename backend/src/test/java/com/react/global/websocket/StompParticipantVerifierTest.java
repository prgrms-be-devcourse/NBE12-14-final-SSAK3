package com.react.global.websocket;

import com.react.global.exception.BusinessException;
import com.react.global.exception.ErrorCode;
import com.react.room.dto.ParticipantMeResponse;
import com.react.room.event.RoomDeletedEvent;
import com.react.room.service.LectureParticipantService;
import com.react.room.service.ParticipantSessionPolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static com.react.room.RecordingNotice.CURRENT_VERSION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StompParticipantVerifierTest {
    private static final long ROOM = 10L;
    private static final Instant START = Instant.parse("2026-12-04T02:00:00Z");
    private static final Duration TTL = Duration.ofHours(24);

    private final LectureParticipantService participants = mock(LectureParticipantService.class);
    private final ParticipantSessionPolicy sessionPolicy = mock(ParticipantSessionPolicy.class);
    private final AtomicReference<Instant> now = new AtomicReference<>(START);
    private final Clock clock = new Clock() {
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now.get(); }
    };
    private final StompParticipantVerifier verifier = new StompParticipantVerifier(participants, sessionPolicy, clock);
    private final Map<String, Object> attributes = new HashMap<>();

    @BeforeEach
    void setUp() {
        when(sessionPolicy.ttl()).thenReturn(TTL);
        StompParticipantVerifier.prepare(attributes);
    }

    @Test
    void 같은_연결에서_확인한_청중은_DB를_다시_보지_않는다() {
        when(participants.me(ROOM, "token")).thenReturn(me(7L, START));

        // 세션 검사, 전송 권한 검사, 채팅 컨트롤러가 차례로 확인하는 상황
        verifier.me(attributes, ROOM, "token");
        verifier.me(attributes, ROOM, "token");
        ParticipantMeResponse third = verifier.me(attributes, ROOM, "token");

        assertThat(third.participantId()).isEqualTo(7L);
        verify(participants, times(1)).me(ROOM, "token");
    }

    @Test
    void 시간이_지나도_만료_전이면_DB를_다시_보지_않는다() {
        when(participants.me(ROOM, "token")).thenReturn(me(7L, START));

        verifier.me(attributes, ROOM, "token");
        now.set(START.plus(TTL).minusSeconds(1));
        verifier.me(attributes, ROOM, "token");

        verify(participants, times(1)).me(ROOM, "token");
    }

    @Test
    void 참여_쿠키가_만료되면_DB로_다시_확인하고_거절한다() {
        when(participants.me(ROOM, "token"))
                .thenReturn(me(7L, START))
                .thenThrow(new BusinessException(ErrorCode.UNAUTHENTICATED));

        verifier.me(attributes, ROOM, "token");
        now.set(START.plus(TTL));

        assertCode(ErrorCode.UNAUTHENTICATED, () -> verifier.me(attributes, ROOM, "token"));
        verify(participants, times(2)).me(ROOM, "token");
    }

    @Test
    void 강연방이_삭제되면_저장한_결과를_쓰지_않고_DB로_다시_확인한다() {
        when(participants.me(ROOM, "token"))
                .thenReturn(me(7L, START))
                .thenThrow(new BusinessException(ErrorCode.UNAUTHENTICATED));

        verifier.me(attributes, ROOM, "token");
        verifier.onRoomDeleted(new RoomDeletedEvent(ROOM));

        assertCode(ErrorCode.UNAUTHENTICATED, () -> verifier.me(attributes, ROOM, "token"));
        assertCode(ErrorCode.UNAUTHENTICATED, () -> verifier.me(attributes, ROOM, "token"));
        verify(participants, times(3)).me(ROOM, "token");
    }

    @Test
    void 다른_강연방이_삭제되어도_저장한_결과를_쓴다() {
        when(participants.me(ROOM, "token")).thenReturn(me(7L, START));

        verifier.me(attributes, ROOM, "token");
        verifier.onRoomDeleted(new RoomDeletedEvent(ROOM + 1));
        verifier.me(attributes, ROOM, "token");

        verify(participants, times(1)).me(ROOM, "token");
    }

    @Test
    void 삭제_표시는_세션_TTL이_지나면_지운다() {
        when(participants.me(ROOM, "token")).thenReturn(me(7L, START.plus(TTL)));
        verifier.onRoomDeleted(new RoomDeletedEvent(ROOM));

        now.set(START.plus(TTL));
        verifier.onRoomDeleted(new RoomDeletedEvent(ROOM + 1));
        verifier.me(attributes, ROOM, "token");
        verifier.me(attributes, ROOM, "token");

        verify(participants, times(1)).me(ROOM, "token");
    }

    @Test
    void 실패한_확인은_같은_연결에서_다시_DB로_보지_않고_같은_오류로_거절한다() {
        when(participants.me(ROOM, "forged")).thenThrow(new BusinessException(ErrorCode.FORBIDDEN));

        assertCode(ErrorCode.FORBIDDEN, () -> verifier.me(attributes, ROOM, "forged"));
        assertCode(ErrorCode.FORBIDDEN, () -> verifier.me(attributes, ROOM, "forged"));

        verify(participants, times(1)).me(ROOM, "forged");
    }

    @Test
    void 쿠키가_바뀌면_저장된_결과를_쓰지_않는다() {
        when(participants.me(ROOM, "token")).thenReturn(me(7L, START));
        when(participants.me(ROOM, "other")).thenReturn(me(8L, START));

        verifier.me(attributes, ROOM, "token");
        ParticipantMeResponse other = verifier.me(attributes, ROOM, "other");

        assertThat(other.participantId()).isEqualTo(8L);
        verify(participants, times(1)).me(ROOM, "other");
    }

    @Test
    void 연결_시작_때_만든_저장소가_없으면_매번_DB로_확인한다() {
        when(participants.me(ROOM, "token")).thenReturn(me(7L, START));
        Map<String, Object> notPrepared = new HashMap<>();

        verifier.me(notPrepared, ROOM, "token");
        verifier.me(notPrepared, ROOM, "token");
        verifier.me(null, ROOM, "token");

        verify(participants, times(3)).me(ROOM, "token");
    }

    private static void assertCode(ErrorCode expected, Runnable call) {
        assertThatThrownBy(call::run)
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(expected));
    }

    private static ParticipantMeResponse me(long participantId, Instant joinedAt) {
        return new ParticipantMeResponse(participantId, ROOM, "청중", joinedAt, CURRENT_VERSION);
    }
}

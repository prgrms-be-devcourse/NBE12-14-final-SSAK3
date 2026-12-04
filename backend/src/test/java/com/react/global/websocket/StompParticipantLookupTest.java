package com.react.global.websocket;

import com.react.room.entity.LectureRoom;
import com.react.room.service.LectureParticipantService;
import com.react.room.service.LectureRoomService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.Map;
import java.util.UUID;

import static com.react.room.RecordingNotice.CURRENT_VERSION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 청중 채팅 한 건은 세션 검사, 전송 권한 검사, 채팅 컨트롤러에서 같은 참여자를 확인한다.
 * CONNECT 에서 확인한 결과를 연결 동안 재사용하므로, 그 뒤의 SUBSCRIBE·SEND 는 참여자를 DB 에서 다시 찾지 않는다.
 * 강연방이 삭제되면 재사용하지 않고 다시 확인해 거절한다.
 */
class StompParticipantLookupTest extends StompIntegrationTestSupport {

    @MockitoSpyBean
    LectureParticipantService participantSpy;

    @Autowired
    LectureRoomService roomService;

    @Test
    void 연결_뒤의_구독과_채팅은_참여자를_DB에서_다시_찾지_않는다() throws Exception {
        String hostEmail = "host-" + UUID.randomUUID() + "@example.com";
        LectureRoom room = newRoom(newHost(hostEmail), "조회 횟수");
        jdbc.sql("UPDATE lecture_rooms SET status = 'LIVE' WHERE id = ?").param(room.getId()).update();
        StompSession session = client.connect(StompTestClient.ALLOWED_ORIGIN, participantCookie(room));
        clearInvocations(participantSpy);

        String topic = "/topic/rooms/" + room.getId() + "/chat";
        var queue = client.subscribe(session, topic);
        assertThat(StompTestClient.awaitBroadcast(queue, () -> broker.convertAndSend(topic, Map.of("type", "WARMUP"))))
                .as("구독이 등록되어야 한다").isNotNull();
        for (int i = 0; i < 3; i++) {
            session.send("/app/rooms/" + room.getId() + "/chat", Map.of("content", "질문 " + i));
            assertThat(StompTestClient.nextOfType(queue, "CHAT_BATCH", 5000)).isNotNull();
        }

        verify(participantSpy, never()).me(anyLong(), any());
        session.disconnect();
    }

    @Test
    void 강연방이_삭제되면_연결이_재사용하던_청중_확인을_버리고_거절한다() throws Exception {
        String hostEmail = "host-" + UUID.randomUUID() + "@example.com";
        LectureRoom room = newRoom(newHost(hostEmail), "삭제될 방");
        StompSession session = client.connect(StompTestClient.ALLOWED_ORIGIN, participantCookie(room));
        String status = "/topic/rooms/" + room.getId() + "/status";
        var received = client.subscribe(session, status);
        assertThat(StompTestClient.awaitBroadcast(received, () -> broker.convertAndSend(status, Map.of("type", "WARMUP"))))
                .as("구독이 등록되어야 한다").isNotNull();

        roomService.deleteReadyRoom(room.getId(), UsernamePasswordAuthenticationToken.authenticated(
                hostEmail, null, AuthorityUtils.createAuthorityList("ROLE_HOST")));
        client.subscribe(session, "/topic/rooms/" + room.getId() + "/chat");

        assertThat(StompTestClient.awaitClosed(session)).isTrue();
    }

    private String participantCookie(LectureRoom room) {
        var joined = participants.join(room.getJoinCode(), "청중A", UUID.randomUUID().toString(), Map.of(),
                CURRENT_VERSION);
        return "PARTICIPANT_SESSION_" + room.getId() + "=" + joined.rawToken();
    }
}

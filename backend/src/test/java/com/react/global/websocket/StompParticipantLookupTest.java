package com.react.global.websocket;

import com.react.room.entity.LectureRoom;
import com.react.room.service.LectureParticipantService;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.Map;
import java.util.UUID;

import static com.react.room.RecordingNotice.CURRENT_VERSION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;

/**
 * 청중 채팅 한 건은 세션 검사, 전송 권한 검사, 채팅 컨트롤러에서 같은 참여자를 확인한다.
 * 같은 연결에서 방금 확인한 결과를 재사용하므로 참여자 DB 조회는 한 번 이하여야 한다(전에는 세 번).
 */
class StompParticipantLookupTest extends StompIntegrationTestSupport {

    @MockitoSpyBean
    LectureParticipantService participantSpy;

    @Test
    void 청중_채팅_한_건에_참여자_조회는_한_번_이하다() throws Exception {
        LectureRoom room = newRoom(newHost("host-" + UUID.randomUUID() + "@example.com"), "조회 횟수");
        jdbc.sql("UPDATE lecture_rooms SET status = 'LIVE' WHERE id = ?").param(room.getId()).update();
        var joined = participants.join(room.getJoinCode(), "청중A", UUID.randomUUID().toString(), Map.of(),
                CURRENT_VERSION);
        String cookie = "PARTICIPANT_SESSION_" + room.getId() + "=" + joined.rawToken();

        StompSession session = client.connect(StompTestClient.ALLOWED_ORIGIN, cookie);
        String topic = "/topic/rooms/" + room.getId() + "/chat";
        var queue = client.subscribe(session, topic);
        assertThat(StompTestClient.awaitBroadcast(queue, () -> broker.convertAndSend(topic, Map.of("type", "WARMUP"))))
                .as("구독이 등록되어야 한다").isNotNull();

        clearInvocations(participantSpy);
        session.send("/app/rooms/" + room.getId() + "/chat", Map.of("content", "질문 있어요"));

        assertThat(StompTestClient.nextOfType(queue, "CHAT_BATCH", 5000)).isNotNull();
        verify(participantSpy, atMost(1)).me(anyLong(), any());
        session.disconnect();
    }
}

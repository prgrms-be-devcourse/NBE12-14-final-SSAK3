package com.react.global.websocket;

import com.react.auth.entity.User;
import com.react.global.exception.ErrorCode;
import com.react.room.entity.LectureRoom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.test.context.TestPropertySource;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

import static com.react.room.RecordingNotice.CURRENT_VERSION;
import static org.assertj.core.api.Assertions.assertThat;

/** 청중별 채팅 전송 제한: 넘으면 보낸 사람에게만 CHAT_SEND_RATE_LIMITED 를 알리고 저장하지 않는다. */
@TestPropertySource(properties = {
        "app.chat.send-rate-limit.enabled=true",
        "app.chat.send-rate-limit.key-prefix=test:chat:send:${random.uuid}",
        "app.chat.send-rate-limit.capacity=2",
        "app.chat.send-rate-limit.refill-interval=1h"
})
class StompChatSendRateLimitTest extends StompIntegrationTestSupport {
    private String hostEmail;
    private LectureRoom room;
    private LectureRoom otherRoom;

    @BeforeEach
    void prepare() {
        hostEmail = "host-" + UUID.randomUUID() + "@example.com";
        User host = newHost(hostEmail);
        room = newRoom(host, "전송 제한 테스트");
        otherRoom = newRoom(host, "입장하지 않은 방");
        jdbc.sql("UPDATE lecture_rooms SET status = 'LIVE' WHERE id = ?").param(room.getId()).update();
    }

    @Test
    void 한도를_넘긴_청중의_메시지는_거절되고_저장되지_않는다() throws Exception {
        StompSession session = client.connect(StompTestClient.ALLOWED_ORIGIN, join("청중A"));
        var errors = subscribeErrors(session);
        try {
            session.send(destination(), Map.of("content", "첫 번째"));
            session.send(destination(), Map.of("content", "두 번째"));
            session.send(destination(), Map.of("content", "세 번째"));

            Map<String, Object> error = StompTestClient.nextOfType(errors, "ERROR", 5000);
            assertThat(error).isNotNull()
                    .containsEntry("code", ErrorCode.CHAT_SEND_RATE_LIMITED.name())
                    .containsEntry("message", ErrorCode.CHAT_SEND_RATE_LIMITED.getMessage());
            awaitSavedCount(2);
            assertThat(StompTestClient.nextOfType(errors, "ERROR", 300)).isNull();
            assertThat(savedCount()).isEqualTo(2);
        } finally {
            session.disconnect();
        }
    }

    @Test
    void 한도는_청중마다_따로_센다() throws Exception {
        StompSession sessionA = client.connect(StompTestClient.ALLOWED_ORIGIN, join("청중A"));
        StompSession sessionB = client.connect(StompTestClient.ALLOWED_ORIGIN, join("청중B"));
        var errorsB = subscribeErrors(sessionB);
        try {
            sessionA.send(destination(), Map.of("content", "A 1"));
            sessionA.send(destination(), Map.of("content", "A 2"));
            awaitSavedCount(2);

            sessionB.send(destination(), Map.of("content", "B 1"));
            awaitSavedCount(3);
            assertThat(StompTestClient.nextOfType(errorsB, "ERROR", 300)).isNull();
        } finally {
            sessionA.disconnect();
            sessionB.disconnect();
        }
    }

    @Test
    void 강연자는_제한하지_않는다() throws Exception {
        StompSession session = client.connect(StompTestClient.ALLOWED_ORIGIN, loginCookies(hostEmail));
        var errors = subscribeErrors(session);
        try {
            for (int i = 1; i <= 4; i++) {
                session.send(destination(), Map.of("content", "안내 " + i));
            }
            awaitSavedCount(4);
            assertThat(StompTestClient.nextOfType(errors, "ERROR", 300)).isNull();
        } finally {
            session.disconnect();
        }
    }

    /**
     * 오류 우편함을 구독하고, 등록되었는지는 전송 제한을 쓰지 않는 오류(입장하지 않은 방으로 전송)를 받아 보는 것으로 확인한다.
     * 확인용 오류는 비우고 큐를 돌려준다.
     */
    private BlockingQueue<Map<String, Object>> subscribeErrors(StompSession session) throws InterruptedException {
        var errors = client.subscribe(session, "/user/queue/errors");
        String notJoined = "/app/rooms/" + otherRoom.getId() + "/chat";
        assertThat(StompTestClient.awaitBroadcast(errors, () -> session.send(notJoined, Map.of("content", "확인"))))
                .as("오류 우편함이 등록되어야 한다").isNotNull();
        Thread.sleep(300);
        errors.clear();
        return errors;
    }

    private String join(String nickname) {
        var joined = participants.join(room.getJoinCode(), nickname, UUID.randomUUID().toString(), Map.of(), CURRENT_VERSION);
        return "PARTICIPANT_SESSION_" + room.getId() + "=" + joined.rawToken();
    }

    private String destination() {
        return "/app/rooms/" + room.getId() + "/chat";
    }

    private long savedCount() {
        return jdbc.sql("SELECT COUNT(*) FROM chat_messages WHERE lecture_room_id = ?")
                .param(room.getId()).query(Long.class).single();
    }

    private void awaitSavedCount(long expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (savedCount() >= expected) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("5초 안에 채팅 메시지 " + expected + "건이 저장되지 않았다");
    }
}

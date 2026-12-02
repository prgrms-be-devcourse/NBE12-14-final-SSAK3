package com.react.global.websocket;

import com.react.auth.event.AccountWithdrawn;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class RoomSubscriptionsTest {
    private final MutableClock clock = new MutableClock();
    private final RoomSubscriptions subscriptions = new RoomSubscriptions(clock);
    private final HttpSessionWebSocketLinks links = new HttpSessionWebSocketLinks();

    @Test
    void 탈퇴한_강연자의_방을_아직_구독하는_소켓만_종료한다() throws Exception {
        var waiting = socket("waiting");
        var left = socket("left");
        var unaffected = socket("unrelated");
        subscriptions.track(headers(waiting, "a"), 10);
        subscriptions.track(headers(waiting, "b"), 11);
        var previous = headers(left, "a");
        subscriptions.track(previous, 10);
        subscriptions.unsubscribe(previous);
        subscriptions.track(headers(unaffected, "a"), 12);

        subscriptions.revoke(new AccountWithdrawn(1, List.of(10L)));
        verify(waiting).close(CloseStatus.POLICY_VIOLATION);
        verify(left, never()).close(any());
        verify(unaffected, never()).close(any());
    }

    @Test
    void 강연방을_구독_중인_청중만_접속_중으로_센다() throws Exception {
        var phone = socket("phone");
        var laptop = socket("laptop");
        var other = socket("other");
        var host = socket("host");
        var left = socket("left");
        var phoneChat = headers(phone, "chat");
        subscriptions.track(phoneChat, 10);
        subscriptions.identifyParticipant(phoneChat, 1);
        var phoneStatus = headers(phone, "status");
        subscriptions.track(phoneStatus, 10);
        subscriptions.identifyParticipant(phoneStatus, 1);
        var laptopChat = headers(laptop, "chat");
        subscriptions.track(laptopChat, 10);
        subscriptions.identifyParticipant(laptopChat, 2);
        var otherRoom = headers(other, "chat");
        subscriptions.track(otherRoom, 11);
        subscriptions.identifyParticipant(otherRoom, 3);
        subscriptions.track(headers(host, "chat"), 10);
        var leftChat = headers(left, "chat");
        subscriptions.track(leftChat, 10);
        subscriptions.identifyParticipant(leftChat, 4);
        subscriptions.unsubscribe(leftChat);
        // 떠난 청중은 재연결 유예 시간이 지나야 빠진다.
        clock.advance(RoomSubscriptions.RECONNECT_GRACE);

        assertThat(subscriptions.connectedParticipants(10)).containsExactlyInAnyOrder(1L, 2L);

        subscriptions.disconnected("laptop");
        clock.advance(RoomSubscriptions.RECONNECT_GRACE);
        assertThat(subscriptions.connectedParticipants(10)).containsExactly(1L);
    }

    @Test
    void 연결이_끊긴_청중은_유예_시간_동안_접속_중으로_센다() throws Exception {
        var phone = socket("phone");
        var chat = headers(phone, "chat");
        subscriptions.track(chat, 10);
        subscriptions.identifyParticipant(chat, 1);

        subscriptions.disconnected("phone");
        clock.advance(RoomSubscriptions.RECONNECT_GRACE.minusSeconds(1));
        assertThat(subscriptions.connectedParticipants(10)).containsExactly(1L);

        clock.advance(Duration.ofSeconds(1));
        assertThat(subscriptions.connectedParticipants(10)).isEmpty();
    }

    @Test
    void 유예_시간_안에_다시_연결하면_끊긴_기록이_지워진다() throws Exception {
        var before = socket("before");
        var chat = headers(before, "chat");
        subscriptions.track(chat, 10);
        subscriptions.identifyParticipant(chat, 1);
        subscriptions.disconnected("before");

        clock.advance(Duration.ofSeconds(10));
        var after = socket("after");
        var again = headers(after, "chat");
        subscriptions.track(again, 10);
        subscriptions.identifyParticipant(again, 1);

        // 다시 연결한 뒤에는 처음 끊긴 시각부터 유예 시간이 지나도 빠지지 않는다.
        clock.advance(RoomSubscriptions.RECONNECT_GRACE);
        assertThat(subscriptions.connectedParticipants(10)).containsExactly(1L);
    }

    @Test
    void 같은_방에_다른_연결이_남아_있으면_떠난_것으로_보지_않는다() throws Exception {
        var phone = socket("phone");
        var laptop = socket("laptop");
        var phoneChat = headers(phone, "chat");
        subscriptions.track(phoneChat, 10);
        subscriptions.identifyParticipant(phoneChat, 1);
        var laptopChat = headers(laptop, "chat");
        subscriptions.track(laptopChat, 10);
        subscriptions.identifyParticipant(laptopChat, 1);

        subscriptions.disconnected("phone");
        subscriptions.disconnected("laptop");
        clock.advance(Duration.ofSeconds(20));
        var tablet = socket("tablet");
        var tabletChat = headers(tablet, "chat");
        subscriptions.track(tabletChat, 10);
        subscriptions.identifyParticipant(tabletChat, 1);
        subscriptions.unsubscribe(tabletChat);

        // 마지막 연결이 끊긴 시각부터 유예 시간을 센다.
        clock.advance(Duration.ofSeconds(20));
        assertThat(subscriptions.connectedParticipants(10)).containsExactly(1L);
    }

    @Test
    void 유예_시간이_지나면_인원이_줄었다고_다시_알린다() throws Exception {
        var phone = socket("phone");
        var chat = headers(phone, "chat");
        subscriptions.track(chat, 10);
        subscriptions.identifyParticipant(chat, 1);
        subscriptions.drainChangedAudienceCounts();

        subscriptions.disconnected("phone");
        assertThat(subscriptions.drainChangedAudienceCounts()).isEqualTo(Map.of(10L, 1));
        assertThat(subscriptions.drainChangedAudienceCounts()).isEmpty();

        clock.advance(RoomSubscriptions.RECONNECT_GRACE);
        assertThat(subscriptions.drainChangedAudienceCounts()).isEqualTo(Map.of(10L, 0));
        assertThat(subscriptions.drainChangedAudienceCounts()).isEmpty();
    }

    @Test
    void 구독이_해제된_뒤에는_청중_ID를_붙이지_않는다() throws Exception {
        var phone = socket("phone");
        var chat = headers(phone, "chat");
        subscriptions.track(chat, 10);
        subscriptions.track(headers(phone, "status"), 10);
        subscriptions.unsubscribe(chat);

        subscriptions.identifyParticipant(chat, 1);

        assertThat(subscriptions.connectedParticipants(10)).isEmpty();
    }

    @Test
    void 구독이_바뀐_강연방의_접속_청중_수를_한_번씩_알린다() throws Exception {
        var phone = socket("phone");
        var host = socket("host");
        var phoneChat = headers(phone, "chat");
        subscriptions.track(phoneChat, 10);
        subscriptions.identifyParticipant(phoneChat, 1);
        // 강연자가 구독해도 현재 인원을 받을 수 있게 알린다.
        subscriptions.track(headers(host, "status"), 11);

        assertThat(subscriptions.drainChangedAudienceCounts()).isEqualTo(Map.of(10L, 1, 11L, 0));
        assertThat(subscriptions.drainChangedAudienceCounts()).isEmpty();

        subscriptions.disconnected("phone");
        clock.advance(RoomSubscriptions.RECONNECT_GRACE);
        assertThat(subscriptions.drainChangedAudienceCounts()).isEqualTo(Map.of(10L, 0));

        // 청중이 없는 연결이 끊겨도 인원은 그대로라 알리지 않는다.
        subscriptions.disconnected("host");
        assertThat(subscriptions.drainChangedAudienceCounts()).isEmpty();
    }

    @Test
    void 청중이_구독을_해제하면_인원이_바뀐_것으로_본다() throws Exception {
        var phone = socket("phone");
        var chat = headers(phone, "chat");
        subscriptions.track(chat, 10);
        subscriptions.identifyParticipant(chat, 1);
        subscriptions.track(headers(phone, "status"), 10);
        subscriptions.drainChangedAudienceCounts();

        subscriptions.unsubscribe(chat);
        clock.advance(RoomSubscriptions.RECONNECT_GRACE);

        assertThat(subscriptions.drainChangedAudienceCounts()).isEqualTo(Map.of(10L, 0));
    }

    /** 테스트에서 시간을 직접 움직이는 시계. */
    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-12-02T03:00:00Z");

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private WebSocketSession socket(String id) {
        var socket = mock(WebSocketSession.class);
        when(socket.getId()).thenReturn(id);
        when(socket.isOpen()).thenReturn(true);
        links.register(socket);
        return socket;
    }

    private StompHeaderAccessor headers(WebSocketSession socket, String subscription) {
        var headers = StompHeaderAccessor.create(StompCommand.SUBSCRIBE);
        headers.setSessionId(socket.getId());
        headers.setSubscriptionId(subscription);
        headers.setSessionAttributes(Map.of(HttpSessionWebSocketLinks.HANDSHAKE_ATTRIBUTE, links));
        return headers;
    }
}

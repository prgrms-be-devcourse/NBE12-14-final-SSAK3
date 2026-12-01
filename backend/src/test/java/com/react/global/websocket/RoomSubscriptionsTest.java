package com.react.global.websocket;

import com.react.auth.event.AccountWithdrawn;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class RoomSubscriptionsTest {
    private final RoomSubscriptions subscriptions = new RoomSubscriptions();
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

        assertThat(subscriptions.connectedParticipants(10)).containsExactlyInAnyOrder(1L, 2L);

        subscriptions.disconnected("laptop");
        assertThat(subscriptions.connectedParticipants(10)).containsExactly(1L);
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

        assertThat(subscriptions.drainChangedAudienceCounts()).isEqualTo(Map.of(10L, 0));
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

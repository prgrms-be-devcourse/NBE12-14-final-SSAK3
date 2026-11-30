package com.react.global.websocket;

import com.react.auth.event.AccountWithdrawn;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

import java.util.List;
import java.util.Map;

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

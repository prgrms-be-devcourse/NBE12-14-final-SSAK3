package com.react.room.event;

import com.react.global.websocket.RoomSubscriptions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class AudienceCountPublisherTest {

    private final RoomSubscriptions subscriptions = mock(RoomSubscriptions.class);
    private final SimpMessagingTemplate template = mock(SimpMessagingTemplate.class);

    @SuppressWarnings("unchecked")
    private final ObjectProvider<SimpMessagingTemplate> provider = mock(ObjectProvider.class);

    private final AudienceCountPublisher publisher = new AudienceCountPublisher(subscriptions, provider);

    @Test
    void 구독이_바뀐_강연방마다_상태_채널로_접속_청중_수를_보낸다() {
        when(provider.getIfAvailable()).thenReturn(template);
        when(subscriptions.drainChangedAudienceCounts()).thenReturn(Map.of(10L, 3, 11L, 0));

        publisher.publishChangedCounts();

        verify(template).convertAndSend("/topic/rooms/10/status", (Object) Map.of(
                "type", "AUDIENCE_COUNT_UPDATED",
                "data", Map.of("roomId", 10L, "count", 3)
        ));
        verify(template).convertAndSend("/topic/rooms/11/status", (Object) Map.of(
                "type", "AUDIENCE_COUNT_UPDATED",
                "data", Map.of("roomId", 11L, "count", 0)
        ));
    }

    @Test
    void 한_강연방의_전송이_실패해도_다른_강연방에는_보낸다() {
        when(provider.getIfAvailable()).thenReturn(template);
        when(subscriptions.drainChangedAudienceCounts()).thenReturn(Map.of(10L, 3, 11L, 0));
        doThrow(new IllegalStateException("broker down"))
                .when(template).convertAndSend(eq("/topic/rooms/10/status"), any(Object.class));

        publisher.publishChangedCounts();

        verify(template).convertAndSend(eq("/topic/rooms/11/status"), any(Object.class));
    }

    @Test
    void WebSocket이_꺼져_있으면_인원을_꺼내지_않는다() {
        when(provider.getIfAvailable()).thenReturn(null);

        publisher.publishChangedCounts();

        verify(subscriptions, never()).drainChangedAudienceCounts();
    }
}

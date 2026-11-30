package com.react.global.config;

import com.react.global.websocket.StompSessionAuthInterceptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.TaskExecutorRegistration;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.security.access.AccessDeniedException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WebSocketConfigTest {

    private static final int INBOUND_THREADS = 16;

    private ChannelInterceptor interceptor;
    private MessageChannel channel;
    private TaskExecutorRegistration inboundExecutor;

    @BeforeEach
    void setUp() {
        StompSessionAuthInterceptor authInterceptor =
                mock(StompSessionAuthInterceptor.class);

        WebSocketConfig config =
                new WebSocketConfig("http://localhost:5173", authInterceptor, INBOUND_THREADS);

        ChannelRegistration registration =
                mock(ChannelRegistration.class);

        inboundExecutor = mock(TaskExecutorRegistration.class, RETURNS_SELF);
        when(registration.taskExecutor()).thenReturn(inboundExecutor);

        config.configureClientInboundChannel(registration);

        ArgumentCaptor<ChannelInterceptor> captor =
                ArgumentCaptor.forClass(ChannelInterceptor.class);

        verify(registration, times(2)).interceptors(captor.capture());

        List<ChannelInterceptor> registered = captor.getAllValues();

        assertEquals(2, registered.size());
        assertSame(authInterceptor, registered.get(0));

        interceptor = registered.get(1);
        channel = mock(MessageChannel.class);
    }

    @Test
    void 수신_스레드_수를_설정값으로_고정한다() {
        verify(inboundExecutor).corePoolSize(INBOUND_THREADS);
        verify(inboundExecutor).maxPoolSize(INBOUND_THREADS);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/topic/rooms/1/chat",
            "/queue/test",
            "/user/queue/errors"
    })
    void 브로커_주소로_직접_SEND하면_차단한다(String destination) {
        Message<byte[]> message =
                stompMessage(StompCommand.SEND, destination);

        assertThrows(
                AccessDeniedException.class,
                () -> interceptor.preSend(message, channel)
        );
    }

    @Test
    void 앱_주소로_SEND하면_통과한다() {
        Message<byte[]> message =
                stompMessage(StompCommand.SEND, "/app/rooms/1/chat");

        assertSame(message, interceptor.preSend(message, channel));
    }

    @Test
    void SUBSCRIBE는_직접_SEND_차단_규칙의_대상이_아니다() {
        Message<byte[]> message =
                stompMessage(StompCommand.SUBSCRIBE, "/topic/rooms/1/chat");

        assertSame(message, interceptor.preSend(message, channel));
    }

    private Message<byte[]> stompMessage(
            StompCommand command,
            String destination
    ) {
        StompHeaderAccessor accessor =
                StompHeaderAccessor.create(command);

        accessor.setDestination(destination);
        accessor.setLeaveMutable(true);

        return MessageBuilder.createMessage(
                new byte[0],
                accessor.getMessageHeaders()
        );
    }
}
package com.react.room.event;

import com.react.global.websocket.RoomSubscriptions;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 강연방에 접속 중인 청중 수를 강연자·청중 화면에 알린다. 입장·퇴장마다 바로 보내면 한꺼번에 들어올 때
 * 방송이 몰리므로, 1초마다 구독이 바뀐 강연방만 모아 한 번씩 보낸다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AudienceCountPublisher {

    private final RoomSubscriptions subscriptions;
    private final ObjectProvider<SimpMessagingTemplate> messagingTemplate;

    @Scheduled(fixedDelay = 1000, scheduler = "stompExpiryScheduler")
    public void publishChangedCounts() {
        SimpMessagingTemplate template = messagingTemplate.getIfAvailable();

        // 현재 운영 환경에서 WebSocket 설정이 비활성화된 경우
        if (template == null) {
            return;
        }

        subscriptions.drainChangedAudienceCounts().forEach((roomId, count) -> {
            try {
                template.convertAndSend("/topic/rooms/" + roomId + "/status", Map.of(
                        "type", "AUDIENCE_COUNT_UPDATED",
                        "data", Map.of("roomId", roomId, "count", count)
                ));
            } catch (RuntimeException e) {
                log.warn("접속 청중 수 WebSocket 이벤트 발행 실패. roomId={}", roomId, e);
            }
        });
    }
}

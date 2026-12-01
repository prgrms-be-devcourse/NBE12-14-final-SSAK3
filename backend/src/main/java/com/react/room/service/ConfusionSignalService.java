package com.react.room.service;

import com.react.global.exception.BusinessException;
import com.react.global.exception.ErrorCode;
import com.react.room.dto.ConfusionSignalCount;
import com.react.room.dto.MyConfusionSignal;
import com.react.room.entity.LectureRoomStatus;
import com.react.room.repository.LectureRoomRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class ConfusionSignalService {
    private static final int HIGHLIGHT_COUNT = 3;
    private final LectureRoomRepository rooms;
    private final LectureRoomService roomService;
    private final SimpMessagingTemplate broker;
    private final ConfusionSignalWindow window = new ConfusionSignalWindow(Clock.systemUTC());

    @Transactional
    public MyConfusionSignal submit(long roomId, long participantId) {
        // 방 종료와 신호 접수 순서를 보장하고, 서로 다른 청중의 접수는 함께 진행한다.
        var room = rooms.findForShare(roomId).orElseThrow(() -> new BusinessException(ErrorCode.ROOM_NOT_FOUND));
        if (room.getStatus() != LectureRoomStatus.LIVE) {
            throw new BusinessException(ErrorCode.ROOM_NOT_LIVE);
        }
        var submission = window.submit(roomId, participantId);
        if (submission.update() != null) {
            broadcast(submission.update(), submission.update().count() == HIGHLIGHT_COUNT);
        }
        return submission.receipt();
    }

    public MyConfusionSignal mine(long roomId, long participantId) {
        return window.mine(roomId, participantId);
    }

    @Transactional(readOnly = true)
    public ConfusionSignalCount snapshot(long roomId, Authentication authentication) {
        roomService.findOwnedRoom(roomId, authentication);
        return window.snapshot(roomId);
    }

    @Scheduled(fixedDelay = 1000, scheduler = "stompExpiryScheduler")
    public void expire() {
        window.expire().forEach(count -> broadcast(count, false));
    }

    private void broadcast(ConfusionSignalCount count, boolean thresholdReached) {
        try {
            broker.convertAndSend("/topic/rooms/" + count.roomId() + "/confusion-signals",
                    Map.of("type", "CONFUSION_SIGNALS_UPDATED", "data", count, "thresholdReached", thresholdReached));
        } catch (RuntimeException e) {
            log.warn("헷갈림 신호 인원 방송 실패. roomId={}", count.roomId(), e);
        }
    }
}

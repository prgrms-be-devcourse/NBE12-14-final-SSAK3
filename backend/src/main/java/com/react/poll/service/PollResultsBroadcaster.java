package com.react.poll.service;

import com.react.poll.dto.PollResultsUpdatedEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * 응답 저장이 커밋된 뒤에 방 주인 강연자에게 갱신된 결과를 방송한다. 커밋 전에 보내면 롤백된 응답이
 * 화면에 남거나, 방송을 받고 바로 조회한 쪽이 새 응답을 못 볼 수 있다. 롤백되면 이 메서드는 실행되지 않는다.
 * 집계는 별도 스레드에서 읽는다. 커밋 직후에도 응답 저장 스레드는 DB 커넥션을 쥐고 있어, 같은 스레드에서 집계하면
 * 동시 응답이 커넥션 풀 크기에 닿을 때 모두 두 번째 커넥션을 기다리며 멈춘다.
 * 방송 스레드가 여럿이면 먼저 읽은 오래된 집계가 나중에 나가 화면에 남을 수 있어, 같은 투표는 한 번에 한 곳에서만 읽고 보낸다.
 */
@Slf4j
@Component
public class PollResultsBroadcaster {
    private final PollService polls;
    private final SimpMessagingTemplate broker;
    private final Executor executor;
    // pending은 마지막 집계 시작 이후 변경된 투표, submitted는 실행기에 등록되어 대기 또는 방송 중인 투표다.
    // 두 집합은 같은 모니터로 보호한다. DB 조회와 방송은 모니터 밖에서 수행한다.
    private final Set<PollResponseSavedEvent> pending = new LinkedHashSet<>();
    private final Set<PollResponseSavedEvent> submitted = new HashSet<>();

    public PollResultsBroadcaster(PollService polls, SimpMessagingTemplate broker,
                                  @Qualifier("pollResultsBroadcastExecutor") Executor executor) {
        this.polls = polls;
        this.broker = broker;
        this.executor = executor;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public synchronized void onResponseSaved(PollResponseSavedEvent event) {
        if (pending.add(event) && !submitted.contains(event)) {
            submitPending();
        }
    }

    // 모니터를 잡은 상태에서 호출한다. 거절된 투표는 원래 순서를 유지해 다음 빈자리를 먼저 받는다.
    private void submitPending() {
        for (var event : pending) {
            if (!submitted.add(event)) {
                continue;
            }
            try {
                executor.execute(() -> broadcast(event));
            } catch (RejectedExecutionException full) {
                submitted.remove(event);
                return;
            }
        }
    }

    private void broadcast(PollResponseSavedEvent event) {
        synchronized (this) {
            pending.remove(event);
            // 전용 실행기가 대기 작업을 꺼낸 시점에 빈자리가 생긴다. 새 응답 없이도 밀린 투표를 등록한다.
            submitPending();
        }
        try {
            send(event);
        } finally {
            synchronized (this) {
                submitted.remove(event);
                // 집계 도중 응답이 바뀌었다면 pending에 다시 들어 있다.
                submitPending();
            }
        }
    }

    private void send(PollResponseSavedEvent event) {
        try {
            var result = polls.currentResults(event.roomId(), event.pollId());
            broker.convertAndSend("/topic/rooms/" + event.roomId() + "/polls/results",
                    PollResultsUpdatedEvent.of(result));
        } catch (Exception e) {
            log.warn("투표 결과 방송 실패: roomId={}, pollId={}", event.roomId(), event.pollId(), e);
        }
    }
}

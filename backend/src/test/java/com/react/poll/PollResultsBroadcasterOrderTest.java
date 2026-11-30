package com.react.poll;

import com.react.poll.dto.PollOptionResultView;
import com.react.poll.dto.PollResultView;
import com.react.poll.dto.PollResultsUpdatedEvent;
import com.react.poll.entity.PollStatus;
import com.react.poll.entity.PollType;
import com.react.poll.entity.UnderstandingStatus;
import com.react.poll.service.PollResponseSavedEvent;
import com.react.poll.service.PollResultsBroadcaster;
import com.react.poll.service.PollService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 같은 투표의 응답이 연달아 커밋돼도 호스트가 마지막에 받는 결과 방송은 가장 최근 집계여야 한다. */
class PollResultsBroadcasterOrderTest {
    private static final long ROOM_ID = 1L;
    private static final long POLL_ID = 10L;

    private final ThreadPoolTaskExecutor executor = executor();

    @AfterEach
    void shutdown() {
        executor.shutdown();
    }

    @Test
    void 먼저_읽은_오래된_집계가_나중에_방송돼도_마지막_방송은_최신_집계다() throws Exception {
        var polls = mock(PollService.class);
        var broker = mock(SimpMessagingTemplate.class);
        var firstReadStarted = new CountDownLatch(1);
        var releaseFirstRead = new CountDownLatch(1);
        var reads = new AtomicInteger();
        // 첫 번째 읽기는 49 표를 읽은 뒤 멈춰 있고, 그 사이 두 번째 응답이 커밋돼 50 표가 된 상황을 만든다.
        when(polls.currentResults(eq(ROOM_ID), eq(POLL_ID))).thenAnswer(invocation -> {
            if (reads.incrementAndGet() == 1) {
                var stale = result(49);
                firstReadStarted.countDown();
                releaseFirstRead.await(5, TimeUnit.SECONDS);
                return stale;
            }
            return result(50);
        });

        var broadcaster = new PollResultsBroadcaster(polls, broker, executor);
        broadcaster.onResponseSaved(new PollResponseSavedEvent(ROOM_ID, POLL_ID));
        assertThat(firstReadStarted.await(5, TimeUnit.SECONDS)).isTrue();
        broadcaster.onResponseSaved(new PollResponseSavedEvent(ROOM_ID, POLL_ID));
        // 두 번째 방송 작업이 먼저 끝날 기회를 준 뒤 첫 번째 읽기를 풀어 준다.
        Thread.sleep(300);
        releaseFirstRead.countDown();

        waitUntilIdle();
        var sent = ArgumentCaptor.forClass(Object.class);
        verify(broker, atLeastOnce()).convertAndSend(eq("/topic/rooms/" + ROOM_ID + "/polls/results"), sent.capture());
        var last = (PollResultsUpdatedEvent) sent.getAllValues().get(sent.getAllValues().size() - 1);
        assertThat(last.data().respondedParticipants()).isEqualTo(50);
    }

    private void waitUntilIdle() throws InterruptedException {
        for (int i = 0; i < 100 && (executor.getActiveCount() > 0 || executor.getThreadPoolExecutor().getQueue().size() > 0); i++) {
            Thread.sleep(50);
        }
    }

    private static PollResultView result(long responded) {
        var option = new PollOptionResultView(100L, "이해됨", UnderstandingStatus.UNDERSTOOD, responded, 100.0, 100.0);
        return new PollResultView(POLL_ID, PollType.UNDERSTANDING, PollStatus.OPEN, Instant.now().plusSeconds(60),
                50, responded, 50 - responded, 100.0, List.of(option), Instant.now());
    }

    private static ThreadPoolTaskExecutor executor() {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(256);
        executor.initialize();
        return executor;
    }
}

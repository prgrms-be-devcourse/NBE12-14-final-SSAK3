package com.react.poll;

import com.react.poll.dto.PollOptionResultView;
import com.react.poll.dto.PollResultView;
import com.react.poll.dto.PollResultsUpdatedEvent;
import com.react.poll.entity.PollStatus;
import com.react.poll.entity.PollType;
import com.react.poll.service.PollResponseSavedEvent;
import com.react.poll.service.PollResultsBroadcaster;
import com.react.poll.service.PollService;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PollResultsBroadcasterBacklogTest {
    private final PollService polls = mock(PollService.class);
    private final SimpMessagingTemplate broker = mock(SimpMessagingTemplate.class);

    @Test
    void 대기열이_찬_동안_거절된_마지막_응답도_추가_투표_없이_방송한다() throws Exception {
        var firstRead = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var delivered = new CompletableFuture<PollResultsUpdatedEvent>();
        var count = new AtomicInteger(47);
        when(polls.currentResults(1L, 10L)).thenAnswer(call -> {
            firstRead.countDown();
            assertThat(releaseFirst.await(5, SECONDS)).isTrue();
            return result(10, 1, 0);
        });
        when(polls.currentResults(2L, 20L)).thenReturn(result(20, 1, 0));
        when(polls.currentResults(3L, 30L)).thenAnswer(call -> result(30, 25, count.get() - 25));
        doAnswer(call -> {
            delivered.complete(call.getArgument(1));
            return null;
        }).when(broker).convertAndSend(eq(topic(3)), any(PollResultsUpdatedEvent.class));

        try (var executor = new ThreadPoolExecutor(1, 1, 0, SECONDS, new ArrayBlockingQueue<>(1))) {
            var broadcaster = new PollResultsBroadcaster(polls, broker, executor);
            broadcaster.onResponseSaved(new PollResponseSavedEvent(1, 10));
            try {
                assertThat(firstRead.await(5, SECONDS)).isTrue();
                broadcaster.onResponseSaved(new PollResponseSavedEvent(2, 20));
                assertThat(executor.getQueue().remainingCapacity()).isZero();
                for (int i = 0; i < 3; i++) {
                    count.incrementAndGet();
                    broadcaster.onResponseSaved(new PollResponseSavedEvent(3, 30));
                }
                verify(polls, never()).currentResults(3L, 30L);
            } finally {
                releaseFirst.countDown();
            }

            assertThat(delivered.get(5, SECONDS)).isEqualTo(PollResultsUpdatedEvent.of(result(30, 25, 25)));
        }
    }

    @Test
    void 같은_투표의_대기_요청을_합치고_집계_중_들어온_선택_변경까지_다시_방송한다() {
        var tasks = new ArrayDeque<Runnable>();
        var broadcaster = new PollResultsBroadcaster(polls, broker, tasks::addLast);
        var vote = new PollResponseSavedEvent(1, 10);
        var beforeChange = result(10, 25, 25);
        var afterChange = result(10, 24, 26);
        when(polls.currentResults(1L, 10L)).thenAnswer(call -> {
            // 첫 집계를 읽은 직후 기존 응답자 한 명이 선택을 바꾼다.
            broadcaster.onResponseSaved(vote);
            return beforeChange;
        }).thenReturn(afterChange);

        for (int i = 0; i < 50; i++) {
            broadcaster.onResponseSaved(vote);
        }
        assertThat(tasks).hasSize(1);
        while (!tasks.isEmpty()) {
            tasks.removeFirst().run();
        }

        var sent = inOrder(broker);
        sent.verify(broker).convertAndSend(topic(1), PollResultsUpdatedEvent.of(beforeChange));
        sent.verify(broker).convertAndSend(topic(1), PollResultsUpdatedEvent.of(afterChange));
        sent.verifyNoMoreInteractions();
    }

    @Test
    void 계속_응답이_들어오는_방이_이미_기다리는_다른_방보다_먼저_반복_방송하지_않는다() {
        var tasks = new ArrayDeque<Runnable>();
        var broadcaster = new PollResultsBroadcaster(polls, broker, tasks::addLast);
        var busy = new PollResponseSavedEvent(1, 10);
        var quiet = new PollResponseSavedEvent(2, 20);
        var reads = new AtomicInteger();
        when(polls.currentResults(1L, 10L)).thenAnswer(call -> {
            int count = reads.incrementAndGet();
            if (count == 1) {
                broadcaster.onResponseSaved(quiet);
            }
            if (count < 4) {
                broadcaster.onResponseSaved(busy);
            }
            return result(10, count, 0);
        });
        when(polls.currentResults(2L, 20L)).thenReturn(result(20, 0, 1));

        broadcaster.onResponseSaved(busy);
        while (!tasks.isEmpty()) {
            tasks.removeFirst().run();
        }

        var sent = inOrder(broker);
        sent.verify(broker).convertAndSend(topic(2), PollResultsUpdatedEvent.of(result(20, 0, 1)));
        sent.verify(broker).convertAndSend(topic(1), PollResultsUpdatedEvent.of(result(10, 2, 0)));
        sent.verify(broker).convertAndSend(topic(1), PollResultsUpdatedEvent.of(result(10, 4, 0)));
    }

    private static PollResultView result(long pollId, long yes, long no) {
        long total = yes + no;
        var options = List.of(
                new PollOptionResultView(100L, "예", null, yes, 100.0 * yes / total, 2.0 * yes),
                new PollOptionResultView(101L, "아니오", null, no, 100.0 * no / total, 2.0 * no));
        return new PollResultView(pollId, PollType.GENERAL, PollStatus.OPEN, Instant.EPOCH.plusSeconds(60),
                50, total, 50 - total, 2.0 * total, options, Instant.EPOCH);
    }

    private static String topic(long roomId) {
        return "/topic/rooms/" + roomId + "/polls/results";
    }
}

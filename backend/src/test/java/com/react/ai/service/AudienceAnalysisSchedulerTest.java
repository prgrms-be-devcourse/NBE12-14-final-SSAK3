package com.react.ai.service;

import com.react.ai.repository.AiAnalysisRepository;
import com.react.ai.repository.AiAnalysisTargetRoomRepository;
import com.react.ai.config.AiAnalysisSchedulerProperties;
import com.react.ai.domain.AiAnalysisStatus;
import com.react.ai.dto.AiAnalysisProcessResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.awaitility.Awaitility.await;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class AudienceAnalysisSchedulerTest {
    private final AiAnalysisTargetRoomRepository rooms = mock(AiAnalysisTargetRoomRepository.class);
    private final AiAnalysisRepository analyses = mock(AiAnalysisRepository.class);
    private final AudienceAnalysisService service = mock(AudienceAnalysisService.class);
    private final AiAnalysisWindowCalculator calculator = new AiAnalysisWindowCalculator();
    private final LocalDateTime startedAt = LocalDateTime.of(2026, 11, 18, 10, 0);
    private final LocalDateTime now = LocalDateTime.of(2026, 11, 18, 10, 2, 5);
    private SimpleMeterRegistry meterRegistry;
    private AudienceAnalysisScheduler scheduler;
    private ThreadPoolTaskExecutor liveRoomExecutor;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(now.atZone(ZoneId.of("Asia/Seoul")).toInstant(), ZoneId.of("Asia/Seoul"));
        meterRegistry = new SimpleMeterRegistry();
        liveRoomExecutor = liveRoomExecutor(2);
        scheduler = new AudienceAnalysisScheduler(rooms, analyses, service, calculator, clock, properties(3),
                new AiAnalysisSchedulerMetrics(meterRegistry), liveRoomExecutor);
    }

    @AfterEach
    void tearDown() {
        liveRoomExecutor.shutdown();
    }

    @Test
    void 재시작_후_기록되지_않은_완료_구간을_시간순으로_처리한다() {
        when(rooms.findLiveRoomsWithStartedAt()).thenReturn(List.of(room(10L, startedAt)));
        when(analyses.findRecordedWindowStarts(10L, startedAt, now)).thenReturn(Set.of(startedAt));

        scheduler.processCompletedRegularWindows();

        InOrder order = inOrder(service);
        order.verify(service, timeout(1000)).process(eq(10L), eq(startedAt.plusSeconds(30)), eq(startedAt.plusSeconds(60)), any());
        order.verify(service, timeout(1000)).process(eq(10L), eq(startedAt.plusSeconds(60)), eq(startedAt.plusSeconds(90)), any());
        order.verify(service, timeout(1000)).process(eq(10L), eq(startedAt.plusSeconds(90)), eq(startedAt.plusSeconds(120)), any());
        verifyNoMoreInteractions(service);
    }

    @Test
    void 기본_2초_유예가_지나기_전에는_완료된_window를_분석하지_않는다() {
        LocalDateTime windowEnd = startedAt.plusSeconds(30);
        Clock clock = Clock.fixed(windowEnd.plusSeconds(1).atZone(ZoneId.of("Asia/Seoul")).toInstant(),
                ZoneId.of("Asia/Seoul"));
        scheduler = new AudienceAnalysisScheduler(rooms, analyses, service, calculator, clock,
                new AiAnalysisSchedulerProperties(3), new AiAnalysisSchedulerMetrics(meterRegistry), liveRoomExecutor);
        when(rooms.findLiveRoomsWithStartedAt()).thenReturn(List.of(room(10L, startedAt)));

        scheduler.processCompletedRegularWindows();

        verifyNoInteractions(analyses, service);
    }

    @Test
    void 기본_2초_유예가_지난_완료_window만_분석하고_유예중_window는_적체로_집계하지_않는다() {
        LocalDateTime windowEnd = startedAt.plusSeconds(30);
        LocalDateTime nowAfterFirstWindow = windowEnd.plusSeconds(2);
        LocalDateTime eligibleUntil = windowEnd;
        Clock clock = Clock.fixed(nowAfterFirstWindow.atZone(ZoneId.of("Asia/Seoul")).toInstant(),
                ZoneId.of("Asia/Seoul"));
        scheduler = new AudienceAnalysisScheduler(rooms, analyses, service, calculator, clock,
                new AiAnalysisSchedulerProperties(3), new AiAnalysisSchedulerMetrics(meterRegistry), liveRoomExecutor);
        when(rooms.findLiveRoomsWithStartedAt()).thenReturn(List.of(room(10L, startedAt)));
        when(analyses.findRecordedWindowStarts(10L, startedAt, eligibleUntil))
                .thenReturn(Set.of(), Set.of(startedAt));
        when(service.process(eq(10L), eq(startedAt), eq(windowEnd), any()))
                .thenReturn(new AiAnalysisProcessResult(101L, AiAnalysisStatus.COMPLETED, true, 0));

        scheduler.processCompletedRegularWindows();

        verify(service, timeout(1000)).process(eq(10L), eq(startedAt), eq(windowEnd), any());
        verify(service, never()).process(eq(10L), eq(windowEnd), any(), any());
        await().atMost(java.time.Duration.ofSeconds(2)).untilAsserted(() ->
                assertThat(meterRegistry.get("react.ai.scheduler.live.remaining.windows").summary().totalAmount()).isZero());
    }

    @Test
    void PROCESSING_배치_재개는_다음_window_시각까지_미루지_않는다() {
        LocalDateTime windowEnd = startedAt.plusSeconds(30);
        Clock clock = Clock.fixed(windowEnd.atZone(ZoneId.of("Asia/Seoul")).toInstant(), ZoneId.of("Asia/Seoul"));
        scheduler = new AudienceAnalysisScheduler(rooms, analyses, service, calculator, clock, properties(1),
                new AiAnalysisSchedulerMetrics(meterRegistry), liveRoomExecutor);
        when(rooms.findLiveRoomsWithStartedAt()).thenReturn(List.of(room(10L, startedAt)));
        when(analyses.findRecordedWindowStarts(10L, startedAt, windowEnd)).thenReturn(Set.of(startedAt));
        when(analyses.findResumableBatchWindowStarts(10L, startedAt, windowEnd)).thenReturn(Set.of(startedAt));
        when(service.process(eq(10L), eq(startedAt), eq(windowEnd), any()))
                .thenReturn(new AiAnalysisProcessResult(101L, AiAnalysisStatus.PROCESSING, false, 0));

        scheduler.processCompletedRegularWindows();
        verify(service, timeout(1000)).process(eq(10L), eq(startedAt), eq(windowEnd), any());
        awaitLiveRunCount(1);
        scheduler.processCompletedRegularWindows();
        verify(service, timeout(1000).times(2)).process(eq(10L), eq(startedAt), eq(windowEnd), any());
    }

    @Test
    void 새로_생성된_PROCESSING_배치도_다음_window_전_회차에서_재개한다() {
        LocalDateTime windowEnd = startedAt.plusSeconds(30);
        Clock clock = Clock.fixed(windowEnd.atZone(ZoneId.of("Asia/Seoul")).toInstant(),
                ZoneId.of("Asia/Seoul"));
        scheduler = new AudienceAnalysisScheduler(rooms, analyses, service, calculator, clock, properties(1),
                new AiAnalysisSchedulerMetrics(meterRegistry), liveRoomExecutor);
        when(rooms.findLiveRoomsWithStartedAt()).thenReturn(List.of(room(10L, startedAt)));
        when(analyses.findRecordedWindowStarts(10L, startedAt, windowEnd))
                .thenReturn(Set.of(), Set.of(startedAt), Set.of(startedAt), Set.of(startedAt));
        when(analyses.findResumableBatchWindowStarts(10L, startedAt, windowEnd))
                .thenReturn(Set.of(), Set.of(startedAt));
        when(service.process(eq(10L), eq(startedAt), eq(windowEnd), any()))
                .thenReturn(new AiAnalysisProcessResult(101L, AiAnalysisStatus.PROCESSING, true, 0))
                .thenReturn(new AiAnalysisProcessResult(101L, AiAnalysisStatus.COMPLETED, false, 1));

        scheduler.processCompletedRegularWindows();
        awaitLiveRunCount(1);
        scheduler.processCompletedRegularWindows();

        verify(service, timeout(1000).times(2)).process(eq(10L), eq(startedAt), eq(windowEnd), any());
    }

    @Test
    void Worker의_예상밖_Error에도_in_flight를_해제하고_다음_회차에_재시도한다() {
        LocalDateTime windowEnd = startedAt.plusSeconds(30);
        Clock clock = Clock.fixed(windowEnd.atZone(ZoneId.of("Asia/Seoul")).toInstant(), ZoneId.of("Asia/Seoul"));
        scheduler = new AudienceAnalysisScheduler(rooms, analyses, service, calculator, clock, properties(1),
                new AiAnalysisSchedulerMetrics(meterRegistry), liveRoomExecutor);
        when(rooms.findLiveRoomsWithStartedAt()).thenReturn(List.of(room(10L, startedAt)));
        when(analyses.findRecordedWindowStarts(10L, startedAt, windowEnd)).thenReturn(Set.of());
        when(service.process(eq(10L), eq(startedAt), eq(windowEnd), any()))
                .thenThrow(new AssertionError("fake worker failure"))
                .thenReturn(new AiAnalysisProcessResult(101L, AiAnalysisStatus.COMPLETED, true, 1));

        scheduler.processCompletedRegularWindows();
        awaitLiveRunCount(1);
        scheduler.processCompletedRegularWindows();
        verify(service, timeout(1000).times(2)).process(eq(10L), eq(startedAt), eq(windowEnd), any());
        await().atMost(java.time.Duration.ofSeconds(2)).untilAsserted(() ->
                assertThat(meterRegistry.get("react.ai.scheduler.live.errors").counter().count()).isEqualTo(1));
    }

    @Test
    void 정규_구간_처리는_stale_복구_SQL을_실행하지_않는다() {
        when(rooms.findLiveRoomsWithStartedAt()).thenReturn(List.of());

        scheduler.processCompletedRegularWindows();

        verify(analyses, never()).abortStaleInFlight(any());
        for (String metric : List.of("processed", "completed", "failed", "empty", "remaining")) {
            assertThat(meterRegistry.get("react.ai.scheduler.live." + metric + ".windows").summary().count())
                    .isEqualTo(1);
        }
        assertThat(meterRegistry.get("react.ai.scheduler.live.duration").timer().count()).isEqualTo(1);
    }

    @Test
    void 종료_gate가_활성화되면_LIVE_강연방을_조회하거나_submit하지_않는다() {
        AiAnalysisShutdownGate gate = stoppedGate();
        scheduler = scheduler(gate, liveRoomExecutor);

        scheduler.processCompletedRegularWindows();

        verifyNoInteractions(rooms, service);
        assertThat(meterRegistry.get("react.ai.scheduler.live.executions").counter().count()).isEqualTo(1);
    }

    @Test
    void 이미_기록된_구간은_서비스와_LLM을_다시_호출하지_않는다() {
        when(rooms.findLiveRoomsWithStartedAt()).thenReturn(List.of(room(10L, startedAt)));
        when(analyses.findRecordedWindowStarts(10L, startedAt, now)).thenReturn(Set.of(
                startedAt, startedAt.plusSeconds(30), startedAt.plusSeconds(60), startedAt.plusSeconds(90)));

        scheduler.processCompletedRegularWindows();

        verifyNoInteractions(service);
    }

    @Test
    void 한_강연방_구간_오류가_다른_강연방_처리를_막지_않는다() {
        LocalDateTime oneWindowNow = startedAt.plusSeconds(30);
        Clock clock = Clock.fixed(oneWindowNow.atZone(ZoneId.of("Asia/Seoul")).toInstant(), ZoneId.of("Asia/Seoul"));
        scheduler = new AudienceAnalysisScheduler(rooms, analyses, service, calculator, clock, properties(3),
                new AiAnalysisSchedulerMetrics(meterRegistry), liveRoomExecutor);
        when(rooms.findLiveRoomsWithStartedAt()).thenReturn(List.of(room(10L, startedAt), room(20L, startedAt)));
        when(analyses.findRecordedWindowStarts(anyLong(), eq(startedAt), eq(oneWindowNow))).thenReturn(Set.of());
        doThrow(new IllegalStateException("failure")).when(service)
                .process(eq(10L), eq(startedAt), eq(oneWindowNow), any());

        scheduler.processCompletedRegularWindows();

        verify(service, timeout(1000)).process(eq(10L), eq(startedAt), eq(oneWindowNow), any());
        verify(service, timeout(1000)).process(eq(20L), eq(startedAt), eq(oneWindowNow), any());
    }

    @Test
    void 한_구간_오류가_같은_강연방의_다음_구간을_막지_않는다() {
        when(rooms.findLiveRoomsWithStartedAt()).thenReturn(List.of(room(10L, startedAt)));
        when(analyses.findRecordedWindowStarts(10L, startedAt, now)).thenReturn(Set.of());
        doThrow(new IllegalStateException("failure")).when(service)
                .process(eq(10L), eq(startedAt), eq(startedAt.plusSeconds(30)), any());

        scheduler.processCompletedRegularWindows();

        verify(service, timeout(1000)).process(eq(10L), eq(startedAt), eq(startedAt.plusSeconds(30)), any());
        verify(service, timeout(1000)).process(eq(10L), eq(startedAt.plusSeconds(30)), eq(startedAt.plusSeconds(60)), any());
        verify(service, timeout(1000)).process(eq(10L), eq(startedAt.plusSeconds(60)), eq(startedAt.plusSeconds(90)), any());
    }

    @Test
    void 강연방별_최대_구간_수만_처리하고_다음_실행에서_남은_구간을_이어서_처리한다() {
        when(rooms.findLiveRoomsWithStartedAt()).thenReturn(List.of(room(10L, startedAt)));
        doReturn(Set.of())
                .doReturn(Set.of(startedAt, startedAt.plusSeconds(30), startedAt.plusSeconds(60)))
                .doReturn(Set.of(startedAt, startedAt.plusSeconds(30), startedAt.plusSeconds(60)))
                .doReturn(Set.of(startedAt, startedAt.plusSeconds(30), startedAt.plusSeconds(60),
                        startedAt.plusSeconds(90)))
                .when(analyses).findRecordedWindowStarts(10L, startedAt, now);

        scheduler.processCompletedRegularWindows();
        verify(service, timeout(1000).times(3)).process(eq(10L), any(), any(), any());
        awaitLiveRunCount(1);
        scheduler.processCompletedRegularWindows();
        awaitLiveRunCount(2);

        InOrder order = inOrder(service);
        order.verify(service).process(eq(10L), eq(startedAt), eq(startedAt.plusSeconds(30)), any());
        order.verify(service).process(eq(10L), eq(startedAt.plusSeconds(30)), eq(startedAt.plusSeconds(60)), any());
        order.verify(service).process(eq(10L), eq(startedAt.plusSeconds(60)), eq(startedAt.plusSeconds(90)), any());
        order.verify(service).process(eq(10L), eq(startedAt.plusSeconds(90)), eq(startedAt.plusSeconds(120)), any());
        verifyNoMoreInteractions(service);
    }

    @Test
    void 최대_처리_구간_수는_각_강연방에_독립적으로_적용된다() {
        when(rooms.findLiveRoomsWithStartedAt()).thenReturn(List.of(room(10L, startedAt), room(20L, startedAt)));
        when(analyses.findRecordedWindowStarts(anyLong(), eq(startedAt), eq(now))).thenReturn(Set.of());

        scheduler.processCompletedRegularWindows();

        verify(service, timeout(1000).times(3)).process(eq(10L), any(), any(), any());
        verify(service, timeout(1000).times(3)).process(eq(20L), any(), any(), any());
    }

    @Test
    void LIVE_실행의_완료_실패_빈_구간과_남은_구간을_실제_처리_결과로_기록한다() {
        LocalDateTime oneWindowNow = startedAt.plusSeconds(30);
        Clock clock = Clock.fixed(oneWindowNow.atZone(ZoneId.of("Asia/Seoul")).toInstant(), ZoneId.of("Asia/Seoul"));
        scheduler = new AudienceAnalysisScheduler(rooms, analyses, service, calculator, clock, properties(3),
                new AiAnalysisSchedulerMetrics(meterRegistry), liveRoomExecutor);
        when(rooms.findLiveRoomsWithStartedAt()).thenReturn(List.of(room(10L, startedAt), room(20L, startedAt)));
        when(analyses.findRecordedWindowStarts(10L, startedAt, oneWindowNow))
                .thenReturn(Set.of(), Set.of(startedAt));
        when(analyses.findRecordedWindowStarts(20L, startedAt, oneWindowNow))
                .thenReturn(Set.of(), Set.of(startedAt));
        when(service.process(eq(10L), eq(startedAt), eq(oneWindowNow), any()))
                .thenReturn(new AiAnalysisProcessResult(101L, AiAnalysisStatus.COMPLETED, true, 0));
        when(service.process(eq(20L), eq(startedAt), eq(oneWindowNow), any()))
                .thenReturn(new AiAnalysisProcessResult(201L, AiAnalysisStatus.FAILED, true, 0));
        when(analyses.isCompletedEmpty(101L)).thenReturn(true);

        scheduler.processCompletedRegularWindows();

        assertThat(meterRegistry.get("react.ai.scheduler.live.executions").counter().count()).isEqualTo(1);
        assertThat(meterRegistry.get("react.ai.scheduler.live.target.rooms").summary().totalAmount()).isEqualTo(2);
        await().atMost(java.time.Duration.ofSeconds(2)).untilAsserted(() ->
                assertThat(meterRegistry.get("react.ai.scheduler.live.processed.windows").summary().totalAmount()).isEqualTo(2));
        assertThat(meterRegistry.get("react.ai.scheduler.live.completed.windows").summary().totalAmount()).isEqualTo(1);
        assertThat(meterRegistry.get("react.ai.scheduler.live.failed.windows").summary().totalAmount()).isEqualTo(1);
        assertThat(meterRegistry.get("react.ai.scheduler.live.empty.windows").summary().totalAmount()).isEqualTo(1);
        assertThat(meterRegistry.get("react.ai.scheduler.live.remaining.windows").summary().totalAmount()).isZero();
        for (String metric : List.of("processed", "completed", "failed", "empty", "remaining")) {
            assertThat(meterRegistry.get("react.ai.scheduler.live." + metric + ".windows").summary().count())
                    .as("%s is recorded once per scheduler round", metric).isEqualTo(1);
        }
        awaitLiveRunCount(1);
    }

    @Test
    void 서로_다른_LIVE_강연방은_전용_executor에_제출되어_동시에_처리된다() throws InterruptedException {
        LocalDateTime oneWindowNow = startedAt.plusSeconds(30);
        Clock clock = Clock.fixed(oneWindowNow.atZone(ZoneId.of("Asia/Seoul")).toInstant(), ZoneId.of("Asia/Seoul"));
        scheduler = new AudienceAnalysisScheduler(rooms, analyses, service, calculator, clock, properties(3),
                new AiAnalysisSchedulerMetrics(meterRegistry), liveRoomExecutor);
        when(rooms.findLiveRoomsWithStartedAt()).thenReturn(List.of(room(10L, startedAt), room(20L, startedAt)));
        when(analyses.findRecordedWindowStarts(anyLong(), eq(startedAt), eq(oneWindowNow))).thenReturn(Set.of());

        CountDownLatch bothRoomsStarted = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            bothRoomsStarted.countDown();
            assertThat(release.await(1, TimeUnit.SECONDS)).isTrue();
            return new AiAnalysisProcessResult(invocation.getArgument(0), AiAnalysisStatus.COMPLETED, true, 0);
        }).when(service).process(anyLong(), eq(startedAt), eq(oneWindowNow), any());

        Thread schedulerThread = new Thread(scheduler::processCompletedRegularWindows);
        schedulerThread.start();
        try {
            assertThat(bothRoomsStarted.await(1, TimeUnit.SECONDS)).isTrue();
        } finally {
            release.countDown();
        }
        schedulerThread.join(1_000);

        assertThat(schedulerThread.isAlive()).isFalse();
        verify(service).process(eq(10L), eq(startedAt), eq(oneWindowNow), any());
        verify(service).process(eq(20L), eq(startedAt), eq(oneWindowNow), any());
    }

    @Test
    void 종료_gate가_활성화되면_큐에서_대기하던_강연방은_분석을_시작하지_않는다() throws Exception {
        LocalDateTime oneWindowNow = startedAt.plusSeconds(30);
        Clock clock = Clock.fixed(oneWindowNow.atZone(ZoneId.of("Asia/Seoul")).toInstant(), ZoneId.of("Asia/Seoul"));
        ThreadPoolTaskExecutor oneWorker = liveRoomExecutor(1);
        AiAnalysisShutdownGate gate = new AiAnalysisShutdownGate();
        scheduler = new AudienceAnalysisScheduler(rooms, analyses, service, calculator, clock, properties(3),
                new AiAnalysisSchedulerMetrics(meterRegistry), oneWorker, gate);
        when(rooms.findLiveRoomsWithStartedAt()).thenReturn(List.of(room(10L, startedAt), room(20L, startedAt)));
        when(analyses.findRecordedWindowStarts(anyLong(), eq(startedAt), eq(oneWindowNow))).thenReturn(Set.of());

        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        doAnswer(invocation -> {
            firstStarted.countDown();
            assertThat(releaseFirst.await(1, TimeUnit.SECONDS)).isTrue();
            return new AiAnalysisProcessResult(101L, AiAnalysisStatus.COMPLETED, true, 0);
        }).when(service).process(eq(10L), eq(startedAt), eq(oneWindowNow), any());

        Thread schedulerThread = new Thread(scheduler::processCompletedRegularWindows);
        schedulerThread.start();
        try {
            assertThat(firstStarted.await(1, TimeUnit.SECONDS)).isTrue();
            gate.onContextClosed(new ContextClosedEvent(new org.springframework.context.support.StaticApplicationContext()));
        } finally {
            releaseFirst.countDown();
        }
        schedulerThread.join(1_000);
        oneWorker.shutdown();

        assertThat(schedulerThread.isAlive()).isFalse();
        verify(service).process(eq(10L), eq(startedAt), eq(oneWindowNow), any());
        verify(service, never()).process(eq(20L), any(), any(), any());
    }

    @Test
    void 종료_gate가_첫_구간_완료_후_활성화되면_다음_구간을_시작하지_않는다() {
        AiAnalysisShutdownGate gate = new AiAnalysisShutdownGate();
        scheduler = scheduler(gate, liveRoomExecutor);
        when(rooms.findLiveRoomsWithStartedAt()).thenReturn(List.of(room(10L, startedAt)));
        when(analyses.findRecordedWindowStarts(10L, startedAt, now)).thenReturn(Set.of());
        when(service.process(eq(10L), eq(startedAt), eq(startedAt.plusSeconds(30)), any()))
                .thenAnswer(invocation -> {
                    gate.onContextClosed(new ContextClosedEvent(
                            new org.springframework.context.support.StaticApplicationContext()));
                    return new AiAnalysisProcessResult(101L, AiAnalysisStatus.COMPLETED, true, 0);
                });

        scheduler.processCompletedRegularWindows();

        verify(service, timeout(1000)).process(eq(10L), eq(startedAt), eq(startedAt.plusSeconds(30)), any());
        verify(service, never()).process(eq(10L), eq(startedAt.plusSeconds(30)), any(), any());
        verify(service, never()).process(eq(10L), eq(startedAt.plusSeconds(60)), any(), any());
    }

    @Test
    void 특정_강연방_작업_제출이_거부돼도_이미_제출된_작업을_집계하고_다음_실행에서_재시도한다() throws Exception {
        LocalDateTime oneWindowNow = startedAt.plusSeconds(30);
        Clock clock = Clock.fixed(oneWindowNow.atZone(ZoneId.of("Asia/Seoul")).toInstant(), ZoneId.of("Asia/Seoul"));
        AsyncTaskExecutor executor = mock(AsyncTaskExecutor.class);
        AtomicInteger submissions = new AtomicInteger();
        when(executor.submit(any(Callable.class))).thenAnswer(invocation -> {
            if (submissions.incrementAndGet() == 2) {
                throw new TaskRejectedException("executor is saturated");
            }
            Callable<?> task = invocation.getArgument(0);
            FutureTask<Object> future = new FutureTask<>(task::call);
            future.run();
            return future;
        });
        scheduler = new AudienceAnalysisScheduler(rooms, analyses, service, calculator, clock, properties(3),
                new AiAnalysisSchedulerMetrics(meterRegistry), executor);
        when(rooms.findLiveRoomsWithStartedAt()).thenReturn(List.of(room(10L, startedAt), room(20L, startedAt)));
        when(analyses.findRecordedWindowStarts(anyLong(), eq(startedAt), eq(oneWindowNow))).thenReturn(Set.of());
        when(service.process(anyLong(), eq(startedAt), eq(oneWindowNow), any()))
                .thenAnswer(invocation -> new AiAnalysisProcessResult(invocation.getArgument(0),
                        AiAnalysisStatus.COMPLETED, true, 0));

        scheduler.processCompletedRegularWindows();

        verify(service).process(eq(10L), eq(startedAt), eq(oneWindowNow), any());
        verify(service, never()).process(eq(20L), eq(startedAt), eq(oneWindowNow), any());
        assertThat(meterRegistry.get("react.ai.scheduler.live.completed.windows").summary().totalAmount())
                .isEqualTo(1);
        assertThat(meterRegistry.get("react.ai.scheduler.live.errors").counter().count()).isEqualTo(1);
        assertThat(meterRegistry.get("react.ai.scheduler.live.processed.windows").summary().count()).isEqualTo(1);
        assertThat(meterRegistry.get("react.ai.scheduler.live.completed.windows").summary().count()).isEqualTo(1);

        scheduler.processCompletedRegularWindows();

        verify(service).process(eq(20L), eq(startedAt), eq(oneWindowNow), any());
        assertThat(meterRegistry.get("react.ai.scheduler.live.completed.windows").summary().totalAmount())
                .isEqualTo(3);
        assertThat(meterRegistry.get("react.ai.scheduler.live.completed.windows").summary().count()).isEqualTo(2);
    }

    @Test
    void LIVE_방_10개가_포화되면_첫_거절_방부터_다음_회차에_제출한다() {
        LocalDateTime oneWindowNow = startedAt.plusSeconds(30);
        Clock clock = Clock.fixed(oneWindowNow.atZone(ZoneId.of("Asia/Seoul")).toInstant(), ZoneId.of("Asia/Seoul"));
        AsyncTaskExecutor executor = mock(AsyncTaskExecutor.class);
        AtomicInteger submissions = new AtomicInteger();
        List<Long> processedRoomIds = new ArrayList<>();
        Set<Long> completedRoomIds = new HashSet<>();
        when(executor.submit(any(Callable.class))).thenAnswer(invocation -> {
            int submission = submissions.getAndIncrement();
            if (submission >= 8 && submission < 10) {
                throw new TaskRejectedException("executor is saturated");
            }
            Callable<?> task = invocation.getArgument(0);
            FutureTask<Object> future = new FutureTask<>(task::call);
            future.run();
            return future;
        });
        scheduler = new AudienceAnalysisScheduler(rooms, analyses, service, calculator, clock, properties(3),
                new AiAnalysisSchedulerMetrics(meterRegistry), executor);
        List<AiAnalysisTargetRoomRepository.LiveRoom> tenRooms = rooms(1, 10);
        when(rooms.findLiveRoomsWithStartedAt()).thenReturn(tenRooms);
        when(analyses.findRecordedWindowStarts(anyLong(), eq(startedAt), eq(oneWindowNow))).thenAnswer(invocation ->
                completedRoomIds.contains(invocation.getArgument(0, Long.class)) ? Set.of(startedAt) : Set.of());
        when(service.process(anyLong(), eq(startedAt), eq(oneWindowNow), any())).thenAnswer(invocation -> {
            long roomId = invocation.getArgument(0);
            processedRoomIds.add(roomId);
            completedRoomIds.add(roomId);
            return new AiAnalysisProcessResult(roomId, AiAnalysisStatus.COMPLETED, true, 0);
        });

        scheduler.processCompletedRegularWindows();

        assertThat(processedRoomIds).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L);
        assertThat(completedRoomIds).containsExactlyInAnyOrder(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L);

        scheduler.processCompletedRegularWindows();

        assertThat(processedRoomIds).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L);
        assertThat(completedRoomIds).containsExactlyInAnyOrder(
                1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L);
        for (long roomId = 1; roomId <= 10; roomId++) {
            verify(service, times(1)).process(eq(roomId), eq(startedAt), eq(oneWindowNow), any());
        }
    }

    @Test
    void 실제_2_worker_6_queue_executor_포화_후_거절된_방은_다음_회차에_재시도한다() throws Exception {
        LocalDateTime oneWindowNow = startedAt.plusSeconds(30);
        Clock clock = Clock.fixed(oneWindowNow.atZone(ZoneId.of("Asia/Seoul")).toInstant(), ZoneId.of("Asia/Seoul"));
        scheduler = new AudienceAnalysisScheduler(rooms, analyses, service, calculator, clock, properties(3),
                new AiAnalysisSchedulerMetrics(meterRegistry), liveRoomExecutor);
        when(rooms.findLiveRoomsWithStartedAt()).thenReturn(rooms(1, 10));
        Set<Long> completedRoomIds = ConcurrentHashMap.newKeySet();
        when(analyses.findRecordedWindowStarts(anyLong(), eq(startedAt), eq(oneWindowNow))).thenAnswer(invocation ->
                completedRoomIds.contains(invocation.getArgument(0, Long.class)) ? Set.of(startedAt) : Set.of());
        CountDownLatch firstTwoRoomsStarted = new CountDownLatch(2);
        CountDownLatch releaseFirstTwoRooms = new CountDownLatch(1);
        AtomicBoolean firstRun = new AtomicBoolean(true);
        doAnswer(invocation -> {
            long roomId = invocation.getArgument(0);
            if (firstRun.get() && roomId <= 2) {
                firstTwoRoomsStarted.countDown();
                assertThat(releaseFirstTwoRooms.await(1, TimeUnit.SECONDS)).isTrue();
            }
            completedRoomIds.add(roomId);
            return new AiAnalysisProcessResult(roomId, AiAnalysisStatus.COMPLETED, true, 0);
        }).when(service).process(anyLong(), eq(startedAt), eq(oneWindowNow), any());

        Thread schedulerThread = new Thread(scheduler::processCompletedRegularWindows);
        schedulerThread.start();
        try {
            assertThat(firstTwoRoomsStarted.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(liveRoomExecutor.getThreadPoolExecutor().getQueue().size()).isEqualTo(6);
            verify(service, never()).process(eq(9L), eq(startedAt), eq(oneWindowNow), any());
            verify(service, never()).process(eq(10L), eq(startedAt), eq(oneWindowNow), any());
        } finally {
            releaseFirstTwoRooms.countDown();
        }
        schedulerThread.join(2_000);
        assertThat(schedulerThread.isAlive()).isFalse();

        await().atMost(java.time.Duration.ofSeconds(2)).untilAsserted(() ->
                assertThat(completedRoomIds.size()).isGreaterThanOrEqualTo(8));
        firstRun.set(false);
        scheduler.processCompletedRegularWindows();

        await().atMost(java.time.Duration.ofSeconds(2)).untilAsserted(() ->
                assertThat(completedRoomIds).hasSize(10));
        for (long roomId = 1; roomId <= 10; roomId++) {
            verify(service, times(1)).process(eq(roomId), eq(startedAt), eq(oneWindowNow), any());
        }
    }

    @Test
    void LIVE_방_16개가_반복_포화돼도_두_회차마다_모든_방에_실행_기회를_준다() {
        LocalDateTime oneWindowNow = startedAt.plusSeconds(30);
        Clock clock = Clock.fixed(oneWindowNow.atZone(ZoneId.of("Asia/Seoul")).toInstant(), ZoneId.of("Asia/Seoul"));
        AsyncTaskExecutor executor = mock(AsyncTaskExecutor.class);
        AtomicInteger submissions = new AtomicInteger();
        List<Long> processedRoomIds = new ArrayList<>();
        when(executor.submit(any(Callable.class))).thenAnswer(invocation -> {
            if (submissions.getAndIncrement() % 16 >= 8) {
                throw new TaskRejectedException("executor is saturated");
            }
            Callable<?> task = invocation.getArgument(0);
            FutureTask<Object> future = new FutureTask<>(task::call);
            future.run();
            return future;
        });
        scheduler = new AudienceAnalysisScheduler(rooms, analyses, service, calculator, clock, properties(3),
                new AiAnalysisSchedulerMetrics(meterRegistry), executor);
        when(rooms.findLiveRoomsWithStartedAt()).thenReturn(rooms(1, 16));
        when(analyses.findRecordedWindowStarts(anyLong(), eq(startedAt), eq(oneWindowNow))).thenReturn(Set.of());
        when(service.process(anyLong(), eq(startedAt), eq(oneWindowNow), any())).thenAnswer(invocation -> {
            processedRoomIds.add(invocation.getArgument(0));
            return new AiAnalysisProcessResult(invocation.getArgument(0), AiAnalysisStatus.COMPLETED, true, 0);
        });

        scheduler.processCompletedRegularWindows();
        scheduler.processCompletedRegularWindows();
        scheduler.processCompletedRegularWindows();

        assertThat(processedRoomIds.subList(0, 8)).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L);
        assertThat(processedRoomIds.subList(8, 16)).containsExactly(9L, 10L, 11L, 12L, 13L, 14L, 15L, 16L);
        assertThat(processedRoomIds.subList(16, 24)).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L);
    }

    @Test
    void 커서_대상_방이_종료되고_새_LIVE_방이_추가돼도_다음_ID부터_순환한다() {
        LocalDateTime oneWindowNow = startedAt.plusSeconds(30);
        Clock clock = Clock.fixed(oneWindowNow.atZone(ZoneId.of("Asia/Seoul")).toInstant(), ZoneId.of("Asia/Seoul"));
        AsyncTaskExecutor executor = mock(AsyncTaskExecutor.class);
        AtomicInteger submissions = new AtomicInteger();
        List<Long> processedRoomIds = new ArrayList<>();
        when(executor.submit(any(Callable.class))).thenAnswer(invocation -> {
            int submission = submissions.getAndIncrement();
            if (submission >= 8 && submission < 10) {
                throw new TaskRejectedException("executor is saturated");
            }
            Callable<?> task = invocation.getArgument(0);
            FutureTask<Object> future = new FutureTask<>(task::call);
            future.run();
            return future;
        });
        scheduler = new AudienceAnalysisScheduler(rooms, analyses, service, calculator, clock, properties(3),
                new AiAnalysisSchedulerMetrics(meterRegistry), executor);
        when(rooms.findLiveRoomsWithStartedAt()).thenReturn(rooms(1, 10), List.of(
                room(1L, startedAt), room(2L, startedAt), room(3L, startedAt), room(4L, startedAt),
                room(5L, startedAt), room(6L, startedAt), room(7L, startedAt), room(8L, startedAt),
                room(10L, startedAt), room(11L, startedAt)));
        when(analyses.findRecordedWindowStarts(anyLong(), eq(startedAt), eq(oneWindowNow))).thenReturn(Set.of());
        when(service.process(anyLong(), eq(startedAt), eq(oneWindowNow), any())).thenAnswer(invocation -> {
            processedRoomIds.add(invocation.getArgument(0));
            return new AiAnalysisProcessResult(invocation.getArgument(0), AiAnalysisStatus.COMPLETED, true, 0);
        });

        scheduler.processCompletedRegularWindows();
        scheduler.processCompletedRegularWindows();

        assertThat(processedRoomIds.subList(8, 10)).containsExactly(10L, 11L);
    }

    @Test
    void 앞선_빈_분석_방이_executor_자리를_차지해도_거절된_높은_ID_방은_다음_회차에_실행된다() {
        LocalDateTime oneWindowNow = startedAt.plusSeconds(30);
        Clock clock = Clock.fixed(oneWindowNow.atZone(ZoneId.of("Asia/Seoul")).toInstant(), ZoneId.of("Asia/Seoul"));
        AsyncTaskExecutor executor = mock(AsyncTaskExecutor.class);
        AtomicInteger submissions = new AtomicInteger();
        List<Long> processedRoomIds = new ArrayList<>();
        when(executor.submit(any(Callable.class))).thenAnswer(invocation -> {
            int submission = submissions.getAndIncrement();
            if (submission >= 8 && submission < 10) {
                throw new TaskRejectedException("executor is saturated");
            }
            Callable<?> task = invocation.getArgument(0);
            FutureTask<Object> future = new FutureTask<>(task::call);
            future.run();
            return future;
        });
        scheduler = new AudienceAnalysisScheduler(rooms, analyses, service, calculator, clock, properties(3),
                new AiAnalysisSchedulerMetrics(meterRegistry), executor);
        when(rooms.findLiveRoomsWithStartedAt()).thenReturn(rooms(1, 10));
        when(analyses.findRecordedWindowStarts(anyLong(), eq(startedAt), eq(oneWindowNow))).thenReturn(Set.of());
        when(analyses.isCompletedEmpty(anyLong())).thenAnswer(invocation -> invocation.getArgument(0, Long.class) <= 8);
        when(service.process(anyLong(), eq(startedAt), eq(oneWindowNow), any())).thenAnswer(invocation -> {
            long roomId = invocation.getArgument(0);
            processedRoomIds.add(roomId);
            return new AiAnalysisProcessResult(roomId, AiAnalysisStatus.COMPLETED, true, 0);
        });

        scheduler.processCompletedRegularWindows();
        scheduler.processCompletedRegularWindows();

        assertThat(processedRoomIds.subList(8, 10)).containsExactly(9L, 10L);
        verify(service, times(1)).process(eq(9L), eq(startedAt), eq(oneWindowNow), any());
        verify(service, times(1)).process(eq(10L), eq(startedAt), eq(oneWindowNow), any());
    }

    @Test
    void Worker가_진행중이어도_제출_회차는_완료되고_기존_작업은_취소되지_않는다()
            throws InterruptedException {
        LocalDateTime oneWindowNow = startedAt.plusSeconds(30);
        Clock clock = Clock.fixed(oneWindowNow.atZone(ZoneId.of("Asia/Seoul")).toInstant(), ZoneId.of("Asia/Seoul"));
        scheduler = new AudienceAnalysisScheduler(rooms, analyses, service, calculator, clock, properties(3),
                new AiAnalysisSchedulerMetrics(meterRegistry), liveRoomExecutor);
        when(rooms.findLiveRoomsWithStartedAt()).thenReturn(List.of(room(10L, startedAt)));
        when(analyses.findRecordedWindowStarts(10L, startedAt, oneWindowNow)).thenReturn(Set.of());

        CountDownLatch roomStarted = new CountDownLatch(1);
        CountDownLatch allowCompletion = new CountDownLatch(1);
        CountDownLatch schedulerReturned = new CountDownLatch(1);
        AtomicBoolean interruptedAtReturn = new AtomicBoolean();
        doAnswer(invocation -> {
            roomStarted.countDown();
            assertThat(allowCompletion.await(1, TimeUnit.SECONDS)).isTrue();
            return new AiAnalysisProcessResult(101L, AiAnalysisStatus.COMPLETED, true, 0);
        }).when(service).process(eq(10L), eq(startedAt), eq(oneWindowNow), any());

        Thread schedulerThread = new Thread(() -> {
            scheduler.processCompletedRegularWindows();
            interruptedAtReturn.set(Thread.currentThread().isInterrupted());
            schedulerReturned.countDown();
        });
        schedulerThread.start();
        assertThat(roomStarted.await(1, TimeUnit.SECONDS)).isTrue();

        assertThat(schedulerReturned.await(100, TimeUnit.MILLISECONDS)).isTrue();
        assertThat(meterRegistry.get("react.ai.scheduler.live.dispatch.duration").timer().count()).isEqualTo(1);
        assertThat(meterRegistry.find("react.ai.scheduler.live.duration").timer()).isNull();
        allowCompletion.countDown();

        assertThat(interruptedAtReturn).isFalse();
        verify(service).process(eq(10L), eq(startedAt), eq(oneWindowNow), any());
        await().atMost(java.time.Duration.ofSeconds(2)).untilAsserted(() ->
                assertThat(meterRegistry.get("react.ai.scheduler.live.completed.windows").summary().totalAmount())
                        .isEqualTo(1));
        awaitLiveRunCount(1);
    }

    private AiAnalysisTargetRoomRepository.LiveRoom room(long roomId, LocalDateTime roomStartedAt) {
        return new AiAnalysisTargetRoomRepository.LiveRoom(roomId, roomStartedAt);
    }

    private void awaitLiveRunCount(long expected) {
        await().atMost(java.time.Duration.ofSeconds(2)).until(() -> {
            var timer = meterRegistry.find("react.ai.scheduler.live.duration").timer();
            return timer != null && timer.count() == expected;
        });
    }

    private List<AiAnalysisTargetRoomRepository.LiveRoom> rooms(long firstRoomId, long lastRoomId) {
        List<AiAnalysisTargetRoomRepository.LiveRoom> rooms = new ArrayList<>();
        for (long roomId = firstRoomId; roomId <= lastRoomId; roomId++) {
            rooms.add(room(roomId, startedAt));
        }
        return rooms;
    }

    private AiAnalysisSchedulerProperties properties(int maxWindowsPerRun) {
        return new AiAnalysisSchedulerProperties(maxWindowsPerRun, 5, java.time.Duration.ofSeconds(90),
                java.time.Duration.ofMinutes(2), 2, java.time.Duration.ZERO);
    }

    private ThreadPoolTaskExecutor liveRoomExecutor(int parallelism) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(parallelism);
        executor.setMaxPoolSize(parallelism);
        executor.setQueueCapacity(6);
        executor.setThreadNamePrefix("ai-live-room-test-");
        executor.initialize();
        return executor;
    }

    private AudienceAnalysisScheduler scheduler(AiAnalysisShutdownGate gate, AsyncTaskExecutor executor) {
        Clock clock = Clock.fixed(now.atZone(ZoneId.of("Asia/Seoul")).toInstant(), ZoneId.of("Asia/Seoul"));
        return new AudienceAnalysisScheduler(rooms, analyses, service, calculator, clock, properties(3),
                new AiAnalysisSchedulerMetrics(meterRegistry), executor, gate);
    }

    private AiAnalysisShutdownGate stoppedGate() {
        AiAnalysisShutdownGate gate = new AiAnalysisShutdownGate();
        gate.onContextClosed(new ContextClosedEvent(new org.springframework.context.support.StaticApplicationContext()));
        return gate;
    }
}

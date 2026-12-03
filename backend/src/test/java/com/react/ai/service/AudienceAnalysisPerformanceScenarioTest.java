package com.react.ai.service;

import com.react.ai.config.AiAnalysisSchedulerProperties;
import com.react.ai.config.AudienceAnalysisCostProperties;
import com.react.ai.config.AudienceAnalysisRetryProperties;
import com.react.ai.config.GeminiAudienceAnalysisProperties;
import com.react.ai.domain.AiAnalysisStatus;
import com.react.ai.dto.AudienceAnalysisInputMessage;
import com.react.ai.dto.AudienceAnalysisLlmResponse;
import com.react.ai.event.AiAnalysisCompletedDomainEvent;
import com.react.ai.exception.GeminiAudienceAnalysisErrorCode;
import com.react.ai.exception.GeminiAudienceAnalysisException;
import com.react.ai.repository.AiAnalysisBatchAttemptRepository;
import com.react.ai.repository.AiAnalysisBatchRepository;
import com.react.ai.repository.AiAnalysisRepository;
import com.react.ai.repository.AiAnalysisTargetRoomRepository;
import com.react.ai.repository.AiLlmCallUsageRepository;
import com.react.ai.repository.AudienceMessageRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 실제 MySQL과 LIVE 스케줄러 경로를 이용하되, 외부 Gemini는 호출하지 않는 opt-in 성능 시나리오다.
 * 실행 전용 DB는 react_ai_performance_verify_ 접두어를 강제한다.
 * 실행: RUN_AI_PERFORMANCE_SCENARIO=true AI_PERFORMANCE_JDBC_URL=... AI_PERFORMANCE_JDBC_USERNAME=...
 * AI_PERFORMANCE_JDBC_PASSWORD=... ./gradlew test --rerun-tasks --tests
 * com.react.ai.service.AudienceAnalysisPerformanceScenarioTest
 */
@SpringBootTest
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "RUN_AI_PERFORMANCE_SCENARIO", matches = "true")
class AudienceAnalysisPerformanceScenarioTest {
    private static final LocalDateTime START = LocalDateTime.of(2002, 1, 2, 10, 0);
    private static final Duration ANALYSIS_WINDOW = Duration.ofSeconds(30);
    private static final Duration THIRTY_SECONDS = Duration.ofSeconds(30);
    private static final AiAnalysisSchedulerProperties SCHEDULER = new AiAnalysisSchedulerProperties(
            3, 5, Duration.ofSeconds(90), Duration.ofMinutes(2), 2, Duration.ZERO);
    private static final AudienceAnalysisRetryProperties RETRY =
            new AudienceAnalysisRetryProperties(1, Duration.ZERO, Duration.ofSeconds(5));
    private static final AudienceAnalysisCostProperties COST = new AudienceAnalysisCostProperties(null, null);

    @Autowired JdbcClient jdbc;
    @Autowired DataSource dataSource;
    @Autowired AiAnalysisRepository analyses;
    @Autowired AiAnalysisBatchRepository batches;
    @Autowired AiAnalysisBatchAttemptRepository attempts;
    @Autowired AudienceMessageRepository messages;
    @Autowired AudienceMessagePreprocessor preprocessor;
    @Autowired AudienceAnalysisBatchSplitter splitter;
    @Autowired AudienceAnalysisBatchInputRestorer restorer;
    @Autowired AiAnalysisJsonParser parser;
    @Autowired AiLlmCallUsageRepository usages;

    @DynamicPropertySource
    static void performanceDataSource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> requiredPerformanceEnvironment("AI_PERFORMANCE_JDBC_URL"));
        registry.add("spring.datasource.username", () -> requiredPerformanceEnvironment("AI_PERFORMANCE_JDBC_USERNAME"));
        registry.add("spring.datasource.password", () -> requiredPerformanceEnvironment("AI_PERFORMANCE_JDBC_PASSWORD"));
    }

    @BeforeEach
    void verifyIsolatedTestDatabase() {
        assertThat(jdbc.sql("SELECT DATABASE()").query(String.class).single())
                .startsWith("react_ai_performance_verify_")
                .isNotIn("react", "react_test");
        Flyway.configure().dataSource(dataSource).load().migrate();
    }

    private static String requiredPerformanceEnvironment(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(key + " is required for opt-in AI performance scenarios");
        }
        return value;
    }

    @Test
    void LIVE_강연방_3개와_방당_채팅_100개를_순차_분석한다() {
        skipWhenOperatingScaleOnly();
        ScenarioResult result = runScenario("three-rooms-one-window", 3, 1, 100);

        assertScenarioCompleted(result, 3, 1, 100);
    }

    @Test
    void LIVE_강연방_5개와_방당_채팅_100개를_순차_분석한다() {
        skipWhenOperatingScaleOnly();
        ScenarioResult result = runScenario("five-rooms-one-window", 5, 1, 100);

        assertScenarioCompleted(result, 5, 1, 100);
    }

    /**
     * 첫 실행이 한 주기 늦었다고 가정해 방마다 두 정규 구간이 누적된 경우를 확인한다.
     * maxWindowsPerRun=3 이므로 이번 시나리오에서는 두 구간 모두 같은 LIVE 실행에서 처리된다.
     */
    @Test
    void LIVE_강연방_3개에서_두_정규_구간이_누적돼도_상태가_수렴한다() {
        skipWhenOperatingScaleOnly();
        ScenarioResult result = runScenario("three-rooms-two-windows", 3, 2, 100);

        assertScenarioCompleted(result, 3, 2, 100);
    }

    @Test
    void 운영규모_6개방_방당_채팅_10개_한구간을_순차_분석한다() {
        assertScenarioCompleted(runScenario("six-rooms-ten-messages-one-window", 6, 1, 10), 6, 1, 10);
    }

    @Test
    void 운영규모_6개방_방당_채팅_50개_한구간을_순차_분석한다() {
        assertScenarioCompleted(runScenario("six-rooms-fifty-messages-one-window", 6, 1, 50), 6, 1, 50);
    }

    @Test
    void 운영규모_6개방_방당_채팅_100개_한구간을_순차_분석한다() {
        assertScenarioCompleted(runScenario("six-rooms-one-hundred-messages-one-window", 6, 1, 100), 6, 1, 100);
    }

    @Test
    void 운영규모_6개방_방당_채팅_200개_한구간을_배치로_순차_분석한다() {
        assertScenarioCompleted(runScenario("six-rooms-two-hundred-messages-one-window", 6, 1, 200), 6, 1, 200);
    }

    @Test
    void 운영규모_6개방_방당_채팅_100개_두구간의_적체를_확인한다() {
        assertScenarioCompleted(runScenario("six-rooms-one-hundred-messages-two-windows", 6, 2, 100), 6, 2, 100);
    }

    /**
     * 실제 LIVE 스케줄러와 같은 방 단위 Executor를 사용해 순차 실행과 제한 병렬 실행을 비교한다.
     * 이 값은 로컬 MySQL과 Fake LLM의 관측값이며 운영 Gemini/EC2 성능을 뜻하지 않는다.
     */
    @Test
    void LIVE_강연방_3개와_6개에서_병렬도_1_2_3을_비교한다() {
        Duration delay = fakeDelay();
        List<ScenarioResult> results = new ArrayList<>();
        for (int roomCount : List.of(3, 6)) {
            for (int parallelism : List.of(1, 2, 3)) {
                ScenarioResult result = runScenario(
                        "parallelism-%d-%d-rooms".formatted(parallelism, roomCount),
                        roomCount, 1, 100, parallelism, delay);
                assertScenarioCompleted(result, roomCount, 1, 100);
                results.add(result);
            }
        }
        printComparison(results);
    }

    /**
     * 방별 maxWindowsPerRun을 넘는 누적 구간은 다음 LIVE 실행에서 이어 처리돼야 한다.
     * 두 방은 동시에 실행하되, 각 방의 구간은 시간순으로만 처리되는지 MySQL 상태를 확인한다.
     */
    @Test
    void LIVE_병렬_스케줄러가_방당_6개_누적_구간을_두번에_걸쳐_빠짐없이_처리한다() {
        int completedWindows = 6;
        List<Room> rooms = new ArrayList<>();
        for (int roomIndex = 0; roomIndex < 2; roomIndex++) {
            Room room = insertLiveRoom();
            rooms.add(room);
            insertMessages(room, roomIndex, completedWindows, 1);
        }

        FixedDelayFakeLlm llm = new FixedDelayFakeLlm(Duration.ofSeconds(1));
        Map<Long, Long> completionNanos = new ConcurrentHashMap<>();
        AudienceAnalysisService service = service(llm, completionNanos);
        AiAnalysisTargetRoomRepository liveRooms = mock(AiAnalysisTargetRoomRepository.class);
        when(liveRooms.findLiveRoomsWithStartedAt()).thenReturn(rooms.stream()
                .map(room -> new AiAnalysisTargetRoomRepository.LiveRoom(room.id(), START)).toList());
        LocalDateTime now = START.plus(ANALYSIS_WINDOW.multipliedBy(completedWindows)).plusSeconds(1);
        Clock clock = Clock.fixed(now.atZone(ZoneId.of("Asia/Seoul")).toInstant(), ZoneId.of("Asia/Seoul"));
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ThreadPoolTaskExecutor executor = liveRoomExecutor(2);
        AudienceAnalysisScheduler scheduler = new AudienceAnalysisScheduler(liveRooms, analyses, service,
                new AiAnalysisWindowCalculator(), clock, schedulerProperties(2),
                new AiAnalysisSchedulerMetrics(meterRegistry), executor);

        try {
            scheduler.processCompletedRegularWindows();

            for (Room room : rooms) {
                assertWindowStarts(room, 0, 1, 2);
                assertStatusCount(room, "COMPLETED", 3);
            }
            assertThat(llm.calls()).isEqualTo(6);
            assertThat(llm.maxConcurrentCalls()).isGreaterThanOrEqualTo(2);
            System.out.printf("[AI LIVE 누적 구간] firstRun: completed=%d, calls=%d, maxConcurrentCalls=%d%n",
                    completedAnalysisCount(rooms), llm.calls(), llm.maxConcurrentCalls());

            scheduler.processCompletedRegularWindows();

            for (Room room : rooms) {
                assertWindowStarts(room, 0, 1, 2, 3, 4, 5);
                assertStatusCount(room, "COMPLETED", 6);
                assertStatusCount(room, "FAILED", 0);
                assertStatusCount(room, "PENDING", 0);
                assertStatusCount(room, "PROCESSING", 0);
            }
        } finally {
            executor.shutdown();
        }

        assertThat(llm.calls()).isEqualTo(12);
        assertThat(completedAnalysisCount(rooms)).isEqualTo(12);
        assertThat(duplicateAnalysisCount(rooms)).isZero();
        assertThat(meterRegistry.get("react.ai.scheduler.live.duration").timer().count()).isEqualTo(2);
        assertThat(metricErrorCount(meterRegistry)).isZero();
        System.out.printf("[AI LIVE 누적 구간] secondRun: completed=%d, calls=%d, maxConcurrentCalls=%d, duplicates=%d%n",
                completedAnalysisCount(rooms), llm.calls(), llm.maxConcurrentCalls(), duplicateAnalysisCount(rooms));
    }

    @Test
    void LIVE_병렬_처리에서_한_방의_재시도_대기가_다른_방의_완료를_막지_않는다() {
        Room retriedRoom = insertLiveRoom();
        Room successfulRoom = insertLiveRoom();
        insertMessages(retriedRoom, 0, 1, 1);
        insertMessages(successfulRoom, 1, 1, 1);

        CountDownLatch successfulRoomCompleted = new CountDownLatch(1);
        RetryIsolatedFakeLlm llm = new RetryIsolatedFakeLlm(successfulRoomCompleted);
        Map<Long, Long> completionNanos = new ConcurrentHashMap<>();
        ApplicationEventPublisher events = event -> {
            if (event instanceof AiAnalysisCompletedDomainEvent completed) {
                completionNanos.put(completed.analysisId(), System.nanoTime());
                if (completed.roomId() == successfulRoom.id()) {
                    successfulRoomCompleted.countDown();
                }
            }
        };
        AudienceAnalysisRetryProperties retry =
                new AudienceAnalysisRetryProperties(1, Duration.ofMillis(500), Duration.ofSeconds(5));
        AudienceAnalysisService service = service(llm, completionNanos, retry, events);
        AiAnalysisTargetRoomRepository liveRooms = mock(AiAnalysisTargetRoomRepository.class);
        when(liveRooms.findLiveRoomsWithStartedAt()).thenReturn(List.of(
                new AiAnalysisTargetRoomRepository.LiveRoom(retriedRoom.id(), START),
                new AiAnalysisTargetRoomRepository.LiveRoom(successfulRoom.id(), START)));
        Clock clock = Clock.fixed(START.plusSeconds(31).atZone(ZoneId.of("Asia/Seoul")).toInstant(),
                ZoneId.of("Asia/Seoul"));
        ThreadPoolTaskExecutor executor = liveRoomExecutor(2);
        AudienceAnalysisScheduler scheduler = new AudienceAnalysisScheduler(liveRooms, analyses, service,
                new AiAnalysisWindowCalculator(), clock, schedulerProperties(2),
                new AiAnalysisSchedulerMetrics(new SimpleMeterRegistry()), executor);

        try {
            scheduler.processCompletedRegularWindows();
        } finally {
            executor.shutdown();
        }

        long retriedAnalysisId = analysisId(retriedRoom);
        long successfulAnalysisId = analysisId(successfulRoom);
        assertStatusCount(retriedRoom, "COMPLETED", 1);
        assertStatusCount(successfulRoom, "COMPLETED", 1);
        assertThat(llm.retriedRoomCalls()).isEqualTo(2);
        assertThat(llm.successfulRoomCalls()).isEqualTo(1);
        assertThat(llm.successfulRoomCompletedBeforeRetry()).isTrue();
        assertThat(usageCount(retriedAnalysisId)).isEqualTo(2);
        assertThat(usageCount(successfulAnalysisId)).isEqualTo(1);
        assertThat(firstUsageErrorCode(retriedAnalysisId)).isEqualTo("RATE_LIMIT");
        assertThat(crossRoomLinkedMessageCount(retriedAnalysisId, retriedRoom.id())).isZero();
        assertThat(crossRoomLinkedMessageCount(successfulAnalysisId, successfulRoom.id())).isZero();
        assertThat(analysisRowCount(retriedRoom)).isEqualTo(1);
        assertThat(analysisRowCount(successfulRoom)).isEqualTo(1);
        System.out.printf("[AI LIVE 재시도 격리] retriedRoomCalls=%d, successfulRoomCalls=%d, "
                        + "successfulRoomCompletedBeforeRetry=%s%n",
                llm.retriedRoomCalls(), llm.successfulRoomCalls(), llm.successfulRoomCompletedBeforeRetry());
    }

    @Test
    void LIVE_두_worker가_지연되면_나머지_네_방은_대기하고_이후_누락없이_처리한다() throws Exception {
        List<Room> rooms = new ArrayList<>();
        for (int roomIndex = 0; roomIndex < 6; roomIndex++) {
            Room room = insertLiveRoom();
            rooms.add(room);
            insertMessages(room, roomIndex, 1, 1);
        }

        CountDownLatch releaseSlowRooms = new CountDownLatch(1);
        SlowAndTimeoutFakeLlm llm = new SlowAndTimeoutFakeLlm(releaseSlowRooms);
        Map<Long, Long> completionNanos = new ConcurrentHashMap<>();
        AudienceAnalysisRetryProperties retry =
                new AudienceAnalysisRetryProperties(1, Duration.ofMillis(500), Duration.ofSeconds(5));
        AudienceAnalysisService service = service(llm, completionNanos, retry, completionEvents(completionNanos));
        AiAnalysisTargetRoomRepository liveRooms = mock(AiAnalysisTargetRoomRepository.class);
        when(liveRooms.findLiveRoomsWithStartedAt()).thenReturn(rooms.stream()
                .map(room -> new AiAnalysisTargetRoomRepository.LiveRoom(room.id(), START)).toList());
        Clock clock = Clock.fixed(START.plusSeconds(31).atZone(ZoneId.of("Asia/Seoul")).toInstant(),
                ZoneId.of("Asia/Seoul"));
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ThreadPoolTaskExecutor executor = liveRoomExecutor(2);
        AudienceAnalysisScheduler scheduler = new AudienceAnalysisScheduler(liveRooms, analyses, service,
                new AiAnalysisWindowCalculator(), clock, schedulerProperties(2),
                new AiAnalysisSchedulerMetrics(meterRegistry), executor);
        AtomicLong releaseNanos = new AtomicLong();
        long schedulerStartedNanos = System.nanoTime();
        AtomicReference<Throwable> schedulerFailure = new AtomicReference<>();
        Thread schedulerThread = new Thread(() -> {
            try {
                scheduler.processCompletedRegularWindows();
            } catch (Throwable throwable) {
                schedulerFailure.set(throwable);
            }
        }, "ai-slow-llm-scenario");

        try {
            try (ScheduledExecutorService releaseTimer = Executors.newSingleThreadScheduledExecutor()) {
                schedulerThread.start();
                assertThat(llm.slowRoomsStarted.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(llm.normalRoomsStarted.getCount()).isEqualTo(4);
                assertThat(llm.normalRoomStartCount()).isZero();
                assertThat(executor.getActiveCount()).isEqualTo(2);

                releaseTimer.schedule(() -> {
                    releaseNanos.set(System.nanoTime());
                    releaseSlowRooms.countDown();
                }, 6, TimeUnit.SECONDS);

                assertThat(llm.normalRoomsStarted.await(9, TimeUnit.SECONDS)).isTrue();
                schedulerThread.join(12_000);
                assertThat(schedulerThread.isAlive()).isFalse();
                assertThat(schedulerFailure.get()).isNull();
            }
            long elapsedNanos = System.nanoTime() - schedulerStartedNanos;

            assertThat(releaseNanos.get()).isPositive();
            assertThat(elapsedNanos).isGreaterThan(Duration.ofSeconds(5).toNanos());
            assertThat(llm.firstNormalStartNanos()).isGreaterThanOrEqualTo(releaseNanos.get());
            assertThat(llm.callsForRoom(0)).isEqualTo(1);
            assertThat(llm.callsForRoom(1)).isEqualTo(2);
            for (int roomIndex = 2; roomIndex < 6; roomIndex++) {
                assertThat(llm.callsForRoom(roomIndex)).isEqualTo(1);
            }
            assertStatusCount(rooms.get(0), "COMPLETED", 1);
            assertStatusCount(rooms.get(1), "FAILED", 1);
            for (int roomIndex = 2; roomIndex < 6; roomIndex++) {
                assertStatusCount(rooms.get(roomIndex), "COMPLETED", 1);
            }
            for (Room room : rooms) {
                assertStatusCount(room, "PENDING", 0);
                assertStatusCount(room, "PROCESSING", 0);
                assertThat(analysisRowCount(room)).isEqualTo(1);
            }
            assertThat(metricErrorCount(meterRegistry)).isZero();
            assertThat(metricDurationMillis(meterRegistry)).isGreaterThan(5_000);

            int callsBeforeSecondRun = llm.totalCalls();
            scheduler.processCompletedRegularWindows();
            assertThat(llm.totalCalls()).isEqualTo(callsBeforeSecondRun);
            assertThat(rooms.stream().mapToInt(this::analysisRowCount).sum()).isEqualTo(6);
            System.out.printf("[AI LIVE 지연 시나리오] elapsedMs=%d, metricDurationMs=%d, firstNormalStartAfterReleaseMs=%d, "
                            + "firstNormalStartAfterSchedulerMs=%d, calls={A:%d,B:%d,C-F:%d}, completed=%d, failed=%d%n",
                    TimeUnit.NANOSECONDS.toMillis(elapsedNanos), metricDurationMillis(meterRegistry),
                    TimeUnit.NANOSECONDS.toMillis(llm.firstNormalStartNanos() - releaseNanos.get()),
                    TimeUnit.NANOSECONDS.toMillis(llm.firstNormalStartNanos() - schedulerStartedNanos),
                    llm.callsForRoom(0), llm.callsForRoom(1), llm.normalRoomCallCount(),
                    completedAnalysisCount(rooms), failedAnalysisCount(rooms));
        } finally {
            releaseSlowRooms.countDown();
            awaitScenarioShutdown(schedulerThread, executor);
        }
    }

    /**
     * 현재 운영 설정(방 단위 worker 2개)에서 Fake Gemini 응답 지연과 방 수가 만드는 실제 대기열을 관측한다.
     * 직접 스케줄러 메서드를 호출하므로 @Scheduled fixedDelay의 다음 실행 대기 시간은 이 측정에 포함되지 않는다.
     */
    @Test
    void 운영규모에서_Gemini_지연_적체_및_배치_분석_처리시간을_관측한다() {
        List<ScenarioResult> delayResults = new ArrayList<>();
        for (Duration delay : List.of(Duration.ofSeconds(5), Duration.ofSeconds(15), Duration.ofSeconds(30))) {
            for (int roomCount : List.of(1, 6)) {
                ScenarioResult result = runScenario(
                        "delay-%ds-%d-rooms".formatted(delay.toSeconds(), roomCount),
                        roomCount, 1, 1, 2, delay);
                assertScenarioCompleted(result, roomCount, 1, 1);
                delayResults.add(result);
            }
        }
        printComparison(delayResults);

        SelectiveDelayResult selectiveDelay = runSelectiveDelayScenario();
        BacklogResult backlog = runBacklogScenario();
        BatchContentionResult batch = runBatchContentionScenario();

        System.out.printf("""

                [AI 운영 규모 종합 관측]
                selectiveSlow: firstNormalStartMs=%d, slowRoomCompletionMs=%d, normalMaxCompletionMs=%d, calls=%d
                backlog: firstRunMs=%d, secondRunMs=%d, totalMs=%d, completedAfterFirst=%d, completedAfterSecond=%d, calls=%d
                batchContention: normalFirstCompletionMs=%d, normalLastCompletionMs=%d, batchCompletionMs=%d, batches=%d, calls=%d
                """, selectiveDelay.firstNormalStartMillis(), selectiveDelay.slowRoomCompletionMillis(),
                selectiveDelay.normalMaxCompletionMillis(), selectiveDelay.calls(), backlog.firstRunMillis(),
                backlog.secondRunMillis(), backlog.totalMillis(), backlog.completedAfterFirst(),
                backlog.completedAfterSecond(), backlog.calls(), batch.normalFirstCompletionMillis(),
                batch.normalLastCompletionMillis(), batch.batchCompletionMillis(), batch.batchCount(), batch.calls());
    }

    private SelectiveDelayResult runSelectiveDelayScenario() {
        List<Room> rooms = new ArrayList<>();
        for (int roomIndex = 0; roomIndex < 6; roomIndex++) {
            Room room = insertLiveRoom();
            rooms.add(room);
            insertMessages(room, roomIndex, 1, 1);
        }

        SelectiveDelayFakeLlm llm = new SelectiveDelayFakeLlm(Duration.ofSeconds(15));
        Map<Long, Long> completionNanos = new ConcurrentHashMap<>();
        long started = System.nanoTime();
        runScheduler(rooms, llm, completionNanos, 2, 1);
        List<RoomResult> results = rooms.stream().map(room -> roomResult(room, completionNanos, started, 1)).toList();
        assertThat(results).allSatisfy(result -> {
            assertThat(result.completed()).isEqualTo(1);
            assertThat(result.failed() + result.pending() + result.processing()).isZero();
        });
        assertThat(llm.calls()).isEqualTo(6);
        long firstNormalStart = llm.firstNormalStartNanos() - started;
        long slowCompletion = results.stream().limit(2).mapToLong(RoomResult::completionElapsedNanos).max().orElseThrow();
        long normalMax = results.stream().skip(2).mapToLong(RoomResult::completionElapsedNanos).max().orElseThrow();
        assertThat(firstNormalStart).isGreaterThanOrEqualTo(Duration.ofSeconds(14).toNanos());
        System.out.printf("[AI 선택 지연] slow=2x15s, firstNormalStartMs=%d, slowCompletionMs=%d, normalMaxCompletionMs=%d, calls=%d%n",
                TimeUnit.NANOSECONDS.toMillis(firstNormalStart), TimeUnit.NANOSECONDS.toMillis(slowCompletion),
                TimeUnit.NANOSECONDS.toMillis(normalMax), llm.calls());
        return new SelectiveDelayResult(TimeUnit.NANOSECONDS.toMillis(firstNormalStart),
                TimeUnit.NANOSECONDS.toMillis(slowCompletion), TimeUnit.NANOSECONDS.toMillis(normalMax), llm.calls());
    }

    private BacklogResult runBacklogScenario() {
        Room room = insertLiveRoom();
        insertMessages(room, 0, 6, 1);
        FixedDelayFakeLlm llm = new FixedDelayFakeLlm(Duration.ofSeconds(3));
        Map<Long, Long> completionNanos = new ConcurrentHashMap<>();
        AiAnalysisTargetRoomRepository liveRooms = mock(AiAnalysisTargetRoomRepository.class);
        when(liveRooms.findLiveRoomsWithStartedAt()).thenReturn(List.of(
                new AiAnalysisTargetRoomRepository.LiveRoom(room.id(), START)));
        LocalDateTime now = START.plus(ANALYSIS_WINDOW.multipliedBy(6)).plusSeconds(1);
        Clock clock = Clock.fixed(now.atZone(ZoneId.of("Asia/Seoul")).toInstant(), ZoneId.of("Asia/Seoul"));
        ThreadPoolTaskExecutor executor = liveRoomExecutor(2);
        AudienceAnalysisScheduler scheduler = new AudienceAnalysisScheduler(liveRooms, analyses,
                service(llm, completionNanos), new AiAnalysisWindowCalculator(), clock, schedulerProperties(2),
                new AiAnalysisSchedulerMetrics(new SimpleMeterRegistry()), executor);
        long allStarted = System.nanoTime();
        try {
            long firstStarted = System.nanoTime();
            scheduler.processCompletedRegularWindows();
            long firstElapsed = System.nanoTime() - firstStarted;
            int completedAfterFirst = completedAnalysisCount(List.of(room));
            assertThat(completedAfterFirst).isEqualTo(3);
            assertThat(llm.calls()).isEqualTo(3);

            long secondStarted = System.nanoTime();
            scheduler.processCompletedRegularWindows();
            long secondElapsed = System.nanoTime() - secondStarted;
            int completedAfterSecond = completedAnalysisCount(List.of(room));
            assertThat(completedAfterSecond).isEqualTo(6);
            assertThat(llm.calls()).isEqualTo(6);
            assertWindowStarts(room, 0, 1, 2, 3, 4, 5);
            assertThat(duplicateAnalysisCount(List.of(room))).isZero();
            System.out.printf("[AI 적체] windows=6, maxWindowsPerRun=3, firstRunMs=%d, secondRunMs=%d, completed={%d,%d}, calls=%d%n",
                    TimeUnit.NANOSECONDS.toMillis(firstElapsed), TimeUnit.NANOSECONDS.toMillis(secondElapsed),
                    completedAfterFirst, completedAfterSecond, llm.calls());
            return new BacklogResult(TimeUnit.NANOSECONDS.toMillis(firstElapsed), TimeUnit.NANOSECONDS.toMillis(secondElapsed),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - allStarted), completedAfterFirst,
                    completedAfterSecond, llm.calls());
        } finally {
            executor.shutdown();
        }
    }

    private BatchContentionResult runBatchContentionScenario() {
        List<Room> rooms = new ArrayList<>();
        Room batchRoom = insertLiveRoom();
        rooms.add(batchRoom);
        insertMessages(batchRoom, 0, 1, 101);
        for (int roomIndex = 1; roomIndex < 6; roomIndex++) {
            Room room = insertLiveRoom();
            rooms.add(room);
            insertMessages(room, roomIndex, 1, 1);
        }
        FixedDelayFakeLlm llm = new FixedDelayFakeLlm(Duration.ofSeconds(5));
        Map<Long, Long> completionNanos = new ConcurrentHashMap<>();
        long started = System.nanoTime();
        runScheduler(rooms, llm, completionNanos, 2, 1);
        List<RoomResult> results = rooms.stream().map(room -> roomResult(room, completionNanos, started, 1)).toList();
        assertThat(results).allSatisfy(result -> assertThat(result.completed()).isEqualTo(1));
        assertThat(results.getFirst().batchCount()).isEqualTo(2);
        assertThat(llm.calls()).isEqualTo(7);
        long normalFirst = results.stream().skip(1).mapToLong(RoomResult::completionElapsedNanos).min().orElseThrow();
        long normalLast = results.stream().skip(1).mapToLong(RoomResult::completionElapsedNanos).max().orElseThrow();
        long batchCompletion = results.getFirst().completionElapsedNanos();
        assertThat(topicMessageLinkCountForRoom(batchRoom)).isEqualTo(101);
        assertThat(distinctTopicMessageLinkCountForRoom(batchRoom)).isEqualTo(101);
        System.out.printf("[AI 배치 경합] batchMessages=101, normalRooms=5, delay=5s, normalFirstMs=%d, normalLastMs=%d, batchCompletionMs=%d, batches=%d, calls=%d%n",
                TimeUnit.NANOSECONDS.toMillis(normalFirst), TimeUnit.NANOSECONDS.toMillis(normalLast),
                TimeUnit.NANOSECONDS.toMillis(batchCompletion), results.getFirst().batchCount(), llm.calls());
        return new BatchContentionResult(TimeUnit.NANOSECONDS.toMillis(normalFirst), TimeUnit.NANOSECONDS.toMillis(normalLast),
                TimeUnit.NANOSECONDS.toMillis(batchCompletion), results.getFirst().batchCount(), llm.calls());
    }

    private void runScheduler(List<Room> rooms, AudienceAnalysisLlmClient llm, Map<Long, Long> completionNanos,
                              int parallelism, int completedWindows) {
        AiAnalysisTargetRoomRepository liveRooms = mock(AiAnalysisTargetRoomRepository.class);
        when(liveRooms.findLiveRoomsWithStartedAt()).thenReturn(rooms.stream()
                .map(room -> new AiAnalysisTargetRoomRepository.LiveRoom(room.id(), START)).toList());
        LocalDateTime now = START.plus(ANALYSIS_WINDOW.multipliedBy(completedWindows)).plusSeconds(1);
        Clock clock = Clock.fixed(now.atZone(ZoneId.of("Asia/Seoul")).toInstant(), ZoneId.of("Asia/Seoul"));
        ThreadPoolTaskExecutor executor = liveRoomExecutor(parallelism);
        try {
            new AudienceAnalysisScheduler(liveRooms, analyses,
                    service(llm, completionNanos, RETRY, completionEvents(completionNanos)),
                    new AiAnalysisWindowCalculator(), clock, schedulerProperties(parallelism),
                    new AiAnalysisSchedulerMetrics(new SimpleMeterRegistry()), executor).processCompletedRegularWindows();
        } finally {
            executor.shutdown();
        }
    }

    private void awaitScenarioShutdown(Thread schedulerThread, ThreadPoolTaskExecutor executor) {
        boolean interrupted = false;
        try {
            schedulerThread.join(12_000);
        } catch (InterruptedException e) {
            interrupted = true;
        } finally {
            executor.shutdown();
        }

        boolean executorTerminated = false;
        try {
            executorTerminated = executor.getThreadPoolExecutor().awaitTermination(12, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            interrupted = true;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        assertThat(interrupted).as("시나리오 정리 대기 중 테스트 스레드 인터럽트").isFalse();
        assertThat(schedulerThread.isAlive()).as("스케줄러 스레드가 제한 시간 내 종료").isFalse();
        assertThat(executorTerminated).as("LIVE 강연방 Executor가 제한 시간 내 종료").isTrue();
    }

    private ScenarioResult runScenario(String name, int roomCount, int completedWindows, int messagesPerRoomPerWindow) {
        return runScenario(name, roomCount, completedWindows, messagesPerRoomPerWindow, 1, fakeDelay());
    }

    private ScenarioResult runScenario(String name, int roomCount, int completedWindows, int messagesPerRoomPerWindow,
                                       int parallelism, Duration delay) {
        List<Room> rooms = new ArrayList<>();
        for (int roomIndex = 0; roomIndex < roomCount; roomIndex++) {
            Room room = insertLiveRoom();
            rooms.add(room);
            insertMessages(room, roomIndex, completedWindows, messagesPerRoomPerWindow);
        }

        LocalDateTime now = START.plus(ANALYSIS_WINDOW.multipliedBy(completedWindows)).plusSeconds(1);
        FixedDelayFakeLlm llm = new FixedDelayFakeLlm(delay);
        Map<Long, Long> completionNanos = new ConcurrentHashMap<>();
        AudienceAnalysisService service = service(llm, completionNanos);
        AiAnalysisTargetRoomRepository liveRooms = mock(AiAnalysisTargetRoomRepository.class);
        when(liveRooms.findLiveRoomsWithStartedAt()).thenReturn(rooms.stream()
                .map(room -> new AiAnalysisTargetRoomRepository.LiveRoom(room.id(), START)).toList());
        Clock clock = Clock.fixed(now.atZone(ZoneId.of("Asia/Seoul")).toInstant(), ZoneId.of("Asia/Seoul"));
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ThreadPoolTaskExecutor executor = liveRoomExecutor(parallelism);
        long startedNanos = System.nanoTime();
        try {
            AudienceAnalysisScheduler scheduler = new AudienceAnalysisScheduler(liveRooms, analyses, service,
                    new AiAnalysisWindowCalculator(), clock, schedulerProperties(parallelism),
                    new AiAnalysisSchedulerMetrics(meterRegistry), executor);
            scheduler.processCompletedRegularWindows();
        } finally {
            executor.shutdown();
        }
        long elapsedNanos = System.nanoTime() - startedNanos;

        List<RoomResult> roomResults = rooms.stream()
                .map(room -> roomResult(room, completionNanos, startedNanos, completedWindows))
                .sorted(Comparator.comparingLong(RoomResult::roomId))
                .toList();
        ScenarioResult result = new ScenarioResult(name, roomCount, completedWindows, messagesPerRoomPerWindow,
                parallelism, llm.delay(), elapsedNanos, llm.calls(), roomResults,
                metricDurationMillis(meterRegistry), metricErrorCount(meterRegistry));
        print(result);
        return result;
    }

    private AiAnalysisSchedulerProperties schedulerProperties(int parallelism) {
        return new AiAnalysisSchedulerProperties(3, 5, Duration.ofSeconds(90), Duration.ofMinutes(2), parallelism,
                Duration.ZERO);
    }

    private ThreadPoolTaskExecutor liveRoomExecutor(int parallelism) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(parallelism);
        executor.setMaxPoolSize(parallelism);
        executor.setQueueCapacity(6);
        executor.setThreadNamePrefix("ai-live-room-performance-");
        executor.initialize();
        return executor;
    }

    private long metricDurationMillis(SimpleMeterRegistry meterRegistry) {
        return Math.round(meterRegistry.get("react.ai.scheduler.live.duration")
                .timer().totalTime(TimeUnit.MILLISECONDS));
    }

    private long metricErrorCount(SimpleMeterRegistry meterRegistry) {
        var counter = meterRegistry.find("react.ai.scheduler.live.errors").counter();
        return counter == null ? 0 : Math.round(counter.count());
    }

    private AudienceAnalysisService service(FixedDelayFakeLlm llm, Map<Long, Long> completionNanos) {
        return service(llm, completionNanos, RETRY, completionEvents(completionNanos));
    }

    private AudienceAnalysisService service(AudienceAnalysisLlmClient llm, Map<Long, Long> completionNanos,
                                            AudienceAnalysisRetryProperties retry,
                                            ApplicationEventPublisher events) {
        AiAnalysisCompletionService completions = new AiAnalysisCompletionService(analyses, events);
        AudienceAnalysisBatchService batchService = new AudienceAnalysisBatchService(analyses, batches, attempts,
                restorer, llm, parser, usages, retry, COST);
        AudienceAnalysisBatchCoordinator coordinator = new AudienceAnalysisBatchCoordinator(analyses, batches,
                splitter, batchService, restorer, parser, completions,
                new GeminiAudienceAnalysisProperties("", "performance-fake", "", null, null,
                        100, 32_000, 2_048, 128_000), SCHEDULER);
        return new AudienceAnalysisService(analyses, messages, llm, parser, retry, usages, COST,
                completions, preprocessor, coordinator);
    }

    private ApplicationEventPublisher completionEvents(Map<Long, Long> completionNanos) {
        ApplicationEventPublisher events = event -> {
            if (event instanceof AiAnalysisCompletedDomainEvent completed) {
                completionNanos.put(completed.analysisId(), System.nanoTime());
            }
        };
        return events;
    }

    private RoomResult roomResult(Room room, Map<Long, Long> completionNanos, long startedNanos,
                                  int completedWindows) {
        List<Long> analysisIds = jdbc.sql("""
                SELECT id FROM ai_analyses
                WHERE lecture_room_id = ? AND window_start_at >= ? AND window_start_at < ?
                ORDER BY window_start_at
                """).params(room.id(), START, START.plus(ANALYSIS_WINDOW.multipliedBy(completedWindows)))
                .query(Long.class).list();
        Map<AiAnalysisStatus, Integer> statuses = new EnumMap<>(AiAnalysisStatus.class);
        int batchCount = 0;
        long latestCompletionNanos = -1;
        for (long analysisId : analysisIds) {
            String statusName = jdbc.sql("SELECT status FROM ai_analyses WHERE id = ?")
                    .param(analysisId).query(String.class).single();
            AiAnalysisStatus status = AiAnalysisStatus.valueOf(statusName);
            statuses.merge(status, 1, Integer::sum);
            batchCount += jdbc.sql("SELECT COUNT(*) FROM ai_analysis_batches WHERE analysis_id = ?")
                    .param(analysisId).query(Integer.class).single();
            Long completedAtNanos = completionNanos.get(analysisId);
            if (completedAtNanos != null) {
                latestCompletionNanos = Math.max(latestCompletionNanos, completedAtNanos);
            }
        }
        long completionElapsedNanos = latestCompletionNanos < 0 ? -1 : latestCompletionNanos - startedNanos;
        return new RoomResult(room.id(), statuses.getOrDefault(AiAnalysisStatus.COMPLETED, 0),
                statuses.getOrDefault(AiAnalysisStatus.FAILED, 0),
                statuses.getOrDefault(AiAnalysisStatus.PENDING, 0),
                statuses.getOrDefault(AiAnalysisStatus.PROCESSING, 0), batchCount, completionElapsedNanos);
    }

    private void assertScenarioCompleted(ScenarioResult result, int expectedRooms, int expectedWindows,
                                         int messagesPerRoomPerWindow) {
        assertThat(result.roomResults()).hasSize(expectedRooms);
        int batchesPerAnalysis = (int) Math.ceil(messagesPerRoomPerWindow / 100.0);
        assertThat(result.calls()).isEqualTo(expectedRooms * expectedWindows * batchesPerAnalysis);
        assertThat(result.completed()).isEqualTo(expectedRooms * expectedWindows);
        assertThat(result.failed()).isZero();
        assertThat(result.pending() + result.processing()).isZero();
        assertThat(result.batchCount()).isEqualTo(messagesPerRoomPerWindow > 100
                ? expectedRooms * expectedWindows * batchesPerAnalysis : 0);
    }

    private void assertWindowStarts(Room room, int... windowIndexes) {
        List<LocalDateTime> starts = jdbc.sql("""
                SELECT window_start_at FROM ai_analyses
                WHERE lecture_room_id = ?
                ORDER BY window_start_at
                """).param(room.id()).query(LocalDateTime.class).list();
        assertThat(starts).containsExactly(java.util.Arrays.stream(windowIndexes)
                .mapToObj(index -> START.plus(ANALYSIS_WINDOW.multipliedBy(index)))
                .toArray(LocalDateTime[]::new));
    }

    private void assertStatusCount(Room room, String status, int expected) {
        int actual = jdbc.sql("SELECT COUNT(*) FROM ai_analyses WHERE lecture_room_id = ? AND status = ?")
                .params(room.id(), status).query(Integer.class).single();
        assertThat(actual).isEqualTo(expected);
    }

    private int completedAnalysisCount(List<Room> rooms) {
        return rooms.stream().mapToInt(room -> jdbc.sql("""
                        SELECT COUNT(*) FROM ai_analyses
                        WHERE lecture_room_id = ? AND status = 'COMPLETED'
                        """).param(room.id()).query(Integer.class).single()).sum();
    }

    private int failedAnalysisCount(List<Room> rooms) {
        return rooms.stream().mapToInt(room -> jdbc.sql("""
                        SELECT COUNT(*) FROM ai_analyses
                        WHERE lecture_room_id = ? AND status = 'FAILED'
                        """).param(room.id()).query(Integer.class).single()).sum();
    }

    private int duplicateAnalysisCount(List<Room> rooms) {
        return rooms.stream().mapToInt(room -> jdbc.sql("""
                SELECT COUNT(*) FROM (
                    SELECT window_start_at, window_end_at
                    FROM ai_analyses
                    WHERE lecture_room_id = ?
                    GROUP BY window_start_at, window_end_at
                    HAVING COUNT(*) > 1
                ) duplicate_windows
                """).param(room.id()).query(Integer.class).single()).sum();
    }

    private int topicMessageLinkCountForRoom(Room room) {
        return jdbc.sql("""
                SELECT COUNT(*)
                FROM ai_topic_group_messages links
                JOIN ai_topic_groups topic_groups ON topic_groups.id = links.topic_group_id
                JOIN ai_analyses analyses ON analyses.id = topic_groups.analysis_id
                WHERE analyses.lecture_room_id = ?
                """).param(room.id()).query(Integer.class).single();
    }

    private int distinctTopicMessageLinkCountForRoom(Room room) {
        return jdbc.sql("""
                SELECT COUNT(DISTINCT links.chat_message_id)
                FROM ai_topic_group_messages links
                JOIN ai_topic_groups topic_groups ON topic_groups.id = links.topic_group_id
                JOIN ai_analyses analyses ON analyses.id = topic_groups.analysis_id
                WHERE analyses.lecture_room_id = ?
                """).param(room.id()).query(Integer.class).single();
    }

    private long analysisId(Room room) {
        return jdbc.sql("""
                SELECT id FROM ai_analyses
                WHERE lecture_room_id = ? AND window_start_at = ? AND window_end_at = ?
                """).params(room.id(), START, START.plus(ANALYSIS_WINDOW)).query(Long.class).single();
    }

    private int usageCount(long analysisId) {
        return jdbc.sql("SELECT COUNT(*) FROM ai_llm_call_usages WHERE analysis_id = ?")
                .param(analysisId).query(Integer.class).single();
    }

    private String firstUsageErrorCode(long analysisId) {
        return jdbc.sql("""
                SELECT error_code FROM ai_llm_call_usages
                WHERE analysis_id = ? AND attempt_number = 1
                """).param(analysisId).query(String.class).single();
    }

    private int crossRoomLinkedMessageCount(long analysisId, long roomId) {
        return jdbc.sql("""
                SELECT COUNT(*)
                FROM ai_topic_group_messages links
                JOIN ai_topic_groups topic_groups ON topic_groups.id = links.topic_group_id
                JOIN chat_messages messages ON messages.id = links.chat_message_id
                WHERE topic_groups.analysis_id = ? AND messages.lecture_room_id <> ?
                """).params(analysisId, roomId).query(Integer.class).single();
    }

    private int analysisRowCount(Room room) {
        return jdbc.sql("SELECT COUNT(*) FROM ai_analyses WHERE lecture_room_id = ?")
                .param(room.id()).query(Integer.class).single();
    }

    private Room insertLiveRoom() {
        String key = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO users(email, password_hash, name, created_at) VALUES (?, 'hash', 'performance-host', NOW())")
                .param(key + "@example.com").update();
        long hostId = jdbc.sql("SELECT id FROM users WHERE email = ?").param(key + "@example.com")
                .query(Long.class).single();
        jdbc.sql("""
                INSERT INTO lecture_rooms(host_user_id, title, join_code, status, created_at, started_at)
                VALUES (?, 'AI 성능 시나리오', ?, 'LIVE', NOW(), ?)
                """).params(hostId, key, START).update();
        long roomId = jdbc.sql("SELECT id FROM lecture_rooms WHERE join_code = ?").param(key)
                .query(Long.class).single();
        jdbc.sql("""
                INSERT INTO lecture_participants(lecture_room_id, nickname, participant_token_hash, joined_at)
                VALUES (?, '성능 청중', ?, NOW())
                """).params(roomId, key + "-participant").update();
        long participantId = jdbc.sql("SELECT id FROM lecture_participants WHERE participant_token_hash = ?")
                .param(key + "-participant").query(Long.class).single();
        return new Room(roomId, participantId);
    }

    private void insertMessages(Room room, int roomIndex, int completedWindows, int messagesPerRoomPerWindow) {
        for (int window = 0; window < completedWindows; window++) {
            LocalDateTime receivedAt = START.plus(ANALYSIS_WINDOW.multipliedBy(window)).plusSeconds(1);
            for (int message = 0; message < messagesPerRoomPerWindow; message++) {
                jdbc.sql("""
                        INSERT INTO chat_messages(lecture_room_id, participant_id, content, received_at)
                        VALUES (?, ?, ?, ?)
                        """).params(room.id(), room.participantId(),
                        "성능 검증 질문 room=" + roomIndex + " window=" + window + " message=" + message + "?",
                        receivedAt).update();
            }
        }
    }

    private Duration fakeDelay() {
        String value = System.getenv("AI_PERFORMANCE_FAKE_DELAY_MS");
        if (value == null || value.isBlank()) {
            return Duration.ofSeconds(1);
        }
        try {
            long millis = Long.parseLong(value);
            if (millis < 0 || millis > 10_000) {
                throw new IllegalArgumentException();
            }
            return Duration.ofMillis(millis);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("AI_PERFORMANCE_FAKE_DELAY_MS는 0~10000 범위의 정수여야 합니다.");
        }
    }

    private void skipWhenOperatingScaleOnly() {
        Assumptions.assumeFalse("true".equalsIgnoreCase(System.getenv("AI_PERFORMANCE_OPERATING_SCALE_ONLY")),
                "운영 규모 시나리오만 실행하도록 요청되었습니다.");
    }

    private void print(ScenarioResult result) {
        System.out.printf("""

                [AI 성능 시나리오] %s
                rooms=%d, messagesPerRoomPerWindow=%d, completedWindowsPerRoom=%d, parallelism=%d, fakeLlmDelayMs=%d
                schedulerElapsedMs=%d, metricDurationMs=%d, errors=%d, calls=%d, completed=%d, failed=%d, pending=%d, processing=%d, batches=%d
                scheduledTriggerWaitMs=0 (public 메서드를 직접 호출하므로 실제 @Scheduled fixedDelay 대기는 포함하지 않음; Executor 대기 시간은 elapsed에 포함)
                30초 초과: scheduler=%s, room=%s
                """, result.name(), result.roomCount(), result.messagesPerRoomPerWindow(), result.completedWindowsPerRoom(),
                result.parallelism(), result.fakeDelay().toMillis(), result.schedulerElapsedMillis(), result.metricDurationMillis(),
                result.metricErrorCount(), result.calls(), result.completed(), result.failed(), result.pending(),
                result.processing(), result.batchCount(), result.schedulerExceededThirtySeconds(),
                result.anyRoomExceededThirtySeconds());
        for (RoomResult room : result.roomResults()) {
            System.out.printf("roomId=%d, completionMs=%d, completed=%d, failed=%d, pending=%d, processing=%d, batches=%d%n",
                    room.roomId(), room.completionElapsedMillis(), room.completed(), room.failed(), room.pending(),
                    room.processing(), room.batchCount());
        }
    }

    private void printComparison(List<ScenarioResult> results) {
        System.out.println("\n[AI LIVE 병렬도 비교] Fake LLM 및 로컬 MySQL 관측값이며 운영 성능을 보장하지 않습니다.");
        for (ScenarioResult result : results) {
            System.out.printf("rooms=%d, parallelism=%d, elapsedMs=%d, metricDurationMs=%d, completed=%d, errors=%d%n",
                    result.roomCount(), result.parallelism(), result.schedulerElapsedMillis(),
                    result.metricDurationMillis(), result.completed(), result.metricErrorCount());
        }
    }

    private record Room(long id, long participantId) {
    }

    private record RoomResult(long roomId, int completed, int failed, int pending, int processing, int batchCount,
                              long completionElapsedNanos) {
        long completionElapsedMillis() {
            return completionElapsedNanos < 0 ? -1 : TimeUnit.NANOSECONDS.toMillis(completionElapsedNanos);
        }

        boolean exceededThirtySeconds() {
            return completionElapsedNanos > THIRTY_SECONDS.toNanos();
        }
    }

    private record ScenarioResult(String name, int roomCount, int completedWindowsPerRoom,
                                  int messagesPerRoomPerWindow, int parallelism, Duration fakeDelay,
                                  long schedulerElapsedNanos, int calls, List<RoomResult> roomResults,
                                  long metricDurationMillis, long metricErrorCount) {
        long schedulerElapsedMillis() {
            return TimeUnit.NANOSECONDS.toMillis(schedulerElapsedNanos);
        }

        int completed() {
            return roomResults.stream().mapToInt(RoomResult::completed).sum();
        }

        int failed() {
            return roomResults.stream().mapToInt(RoomResult::failed).sum();
        }

        int pending() {
            return roomResults.stream().mapToInt(RoomResult::pending).sum();
        }

        int processing() {
            return roomResults.stream().mapToInt(RoomResult::processing).sum();
        }

        int batchCount() {
            return roomResults.stream().mapToInt(RoomResult::batchCount).sum();
        }

        boolean schedulerExceededThirtySeconds() {
            return schedulerElapsedNanos > THIRTY_SECONDS.toNanos();
        }

        boolean anyRoomExceededThirtySeconds() {
            return roomResults.stream().anyMatch(RoomResult::exceededThirtySeconds);
        }
    }

    private record SelectiveDelayResult(long firstNormalStartMillis, long slowRoomCompletionMillis,
                                        long normalMaxCompletionMillis, int calls) {
    }

    private record BacklogResult(long firstRunMillis, long secondRunMillis, long totalMillis,
                                 int completedAfterFirst, int completedAfterSecond, int calls) {
    }

    private record BatchContentionResult(long normalFirstCompletionMillis, long normalLastCompletionMillis,
                                         long batchCompletionMillis, int batchCount, int calls) {
    }

    private static final class FixedDelayFakeLlm implements AudienceAnalysisLlmClient {
        private final Duration delay;
        private final AtomicInteger calls = new AtomicInteger();
        private final AtomicInteger activeCalls = new AtomicInteger();
        private final AtomicInteger maxConcurrentCalls = new AtomicInteger();

        private FixedDelayFakeLlm(Duration delay) {
            this.delay = delay;
        }

        @Override
        public AudienceAnalysisLlmResponse analyze(List<AudienceAnalysisInputMessage> input) {
            int active = activeCalls.incrementAndGet();
            maxConcurrentCalls.accumulateAndGet(active, Math::max);
            try {
                Thread.sleep(delay.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("성능 Fake LLM 호출이 중단되었습니다.", e);
            } finally {
                activeCalls.decrementAndGet();
            }
            calls.incrementAndGet();
            String ids = input.stream().map(message -> Long.toString(message.messageId()))
                    .collect(java.util.stream.Collectors.joining(","));
            return new AudienceAnalysisLlmResponse("""
                    {"topics":[{"topic":"성능 테스트 질문","summary":"성능 테스트용 질문입니다.",
                    "category":"QUESTION","sourceMessageIds":[%s]}]}
                    """.formatted(ids), "performance-fake");
        }

        @Override
        public String modelName() {
            return "performance-fake";
        }

        private Duration delay() {
            return delay;
        }

        private int calls() {
            return calls.get();
        }

        private int maxConcurrentCalls() {
            return maxConcurrentCalls.get();
        }
    }

    private static final class SelectiveDelayFakeLlm implements AudienceAnalysisLlmClient {
        private final Duration slowDelay;
        private final AtomicInteger calls = new AtomicInteger();
        private final AtomicLong firstNormalStartNanos = new AtomicLong();

        private SelectiveDelayFakeLlm(Duration slowDelay) {
            this.slowDelay = slowDelay;
        }

        @Override
        public AudienceAnalysisLlmResponse analyze(List<AudienceAnalysisInputMessage> input) {
            int roomIndex = roomIndex(input.getFirst().content());
            calls.incrementAndGet();
            if (roomIndex < 2) {
                sleep(slowDelay);
            } else {
                firstNormalStartNanos.compareAndSet(0, System.nanoTime());
            }
            String ids = input.stream().map(message -> Long.toString(message.messageId()))
                    .collect(java.util.stream.Collectors.joining(","));
            return new AudienceAnalysisLlmResponse("""
                    {"topics":[{"topic":"선택 지연 테스트","summary":"지연 테스트용 질문입니다.",
                    "category":"QUESTION","sourceMessageIds":[%s]}]}
                    """.formatted(ids), modelName());
        }

        @Override
        public String modelName() {
            return "selective-delay-fake";
        }

        private int calls() {
            return calls.get();
        }

        private long firstNormalStartNanos() {
            return firstNormalStartNanos.get();
        }

        private static int roomIndex(String content) {
            int start = content.indexOf("room=") + "room=".length();
            int end = content.indexOf(" window=");
            if (start < "room=".length() || end <= start) {
                throw new IllegalArgumentException("성능 테스트 메시지 형식이 올바르지 않습니다.");
            }
            return Integer.parseInt(content.substring(start, end));
        }

        private static void sleep(Duration delay) {
            try {
                Thread.sleep(delay.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("선택 지연 Fake LLM 호출이 중단되었습니다.", e);
            }
        }
    }

    private static final class RetryIsolatedFakeLlm implements AudienceAnalysisLlmClient {
        private final CountDownLatch successfulRoomCompleted;
        private final CountDownLatch firstRetryableFailure = new CountDownLatch(1);
        private final AtomicInteger retriedRoomCalls = new AtomicInteger();
        private final AtomicInteger successfulRoomCalls = new AtomicInteger();
        private volatile boolean successfulRoomCompletedBeforeRetry;

        private RetryIsolatedFakeLlm(CountDownLatch successfulRoomCompleted) {
            this.successfulRoomCompleted = successfulRoomCompleted;
        }

        @Override
        public AudienceAnalysisLlmResponse analyze(List<AudienceAnalysisInputMessage> input) {
            long messageId = input.getFirst().messageId();
            String content = input.getFirst().content();
            if (content.contains("room=0")) {
                int call = retriedRoomCalls.incrementAndGet();
                if (call == 1) {
                    firstRetryableFailure.countDown();
                    throw new GeminiAudienceAnalysisException(GeminiAudienceAnalysisErrorCode.RATE_LIMIT, true,
                            null, "retryable test failure");
                }
                successfulRoomCompletedBeforeRetry = successfulRoomCompleted.getCount() == 0;
                if (!successfulRoomCompletedBeforeRetry) {
                    throw new IllegalStateException("다른 강연방이 재시도 호출 전에 완료되지 않았습니다.");
                }
                return response(messageId);
            }

            try {
                if (!firstRetryableFailure.await(1, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("재시도 가능한 오류가 먼저 발생하지 않았습니다.");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("재시도 격리 검증이 인터럽트되었습니다.", e);
            }
            successfulRoomCalls.incrementAndGet();
            return response(messageId);
        }

        @Override
        public String modelName() {
            return "retry-isolation-fake";
        }

        private AudienceAnalysisLlmResponse response(long messageId) {
            return new AudienceAnalysisLlmResponse("""
                    {"topics":[{"topic":"재시도 격리 테스트","summary":"재시도 격리 테스트용 질문입니다.",
                    "category":"QUESTION","sourceMessageIds":[%d]}]}
                    """.formatted(messageId), modelName());
        }

        private int retriedRoomCalls() {
            return retriedRoomCalls.get();
        }

        private int successfulRoomCalls() {
            return successfulRoomCalls.get();
        }

        private boolean successfulRoomCompletedBeforeRetry() {
            return successfulRoomCompletedBeforeRetry;
        }
    }

    private static final class SlowAndTimeoutFakeLlm implements AudienceAnalysisLlmClient {
        private final CountDownLatch releaseSlowRooms;
        private final CountDownLatch slowRoomsStarted = new CountDownLatch(2);
        private final CountDownLatch normalRoomsStarted = new CountDownLatch(4);
        private final Map<Integer, AtomicInteger> callsByRoom = new ConcurrentHashMap<>();
        private final AtomicLong firstNormalStartNanos = new AtomicLong();

        private SlowAndTimeoutFakeLlm(CountDownLatch releaseSlowRooms) {
            this.releaseSlowRooms = releaseSlowRooms;
        }

        @Override
        public AudienceAnalysisLlmResponse analyze(List<AudienceAnalysisInputMessage> input) {
            int roomIndex = roomIndex(input.getFirst().content());
            int call = callsByRoom.computeIfAbsent(roomIndex, ignored -> new AtomicInteger()).incrementAndGet();
            if (roomIndex == 0 || roomIndex == 1) {
                if (call == 1) {
                    slowRoomsStarted.countDown();
                    try {
                        if (!releaseSlowRooms.await(10, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("지연 LLM 호출 release 시간이 초과되었습니다.");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("지연 LLM 호출이 인터럽트되었습니다.", e);
                    }
                }
                if (roomIndex == 1) {
                    throw new GeminiAudienceAnalysisException(GeminiAudienceAnalysisErrorCode.TIMEOUT, true,
                            null, "retryable timeout test failure");
                }
            } else {
                firstNormalStartNanos.compareAndSet(0, System.nanoTime());
                normalRoomsStarted.countDown();
            }
            return response(input.getFirst().messageId());
        }

        @Override
        public String modelName() {
            return "slow-timeout-fake";
        }

        private int roomIndex(String content) {
            int start = content.indexOf("room=") + "room=".length();
            int end = content.indexOf(" window=");
            if (start < "room=".length() || end <= start) {
                throw new IllegalArgumentException("성능 테스트 메시지 형식이 올바르지 않습니다.");
            }
            return Integer.parseInt(content.substring(start, end));
        }

        private AudienceAnalysisLlmResponse response(long messageId) {
            return new AudienceAnalysisLlmResponse("""
                    {"topics":[{"topic":"지연 테스트 질문","summary":"지연 테스트용 질문입니다.",
                    "category":"QUESTION","sourceMessageIds":[%d]}]}
                    """.formatted(messageId), modelName());
        }

        private int callsForRoom(int roomIndex) {
            AtomicInteger calls = callsByRoom.get(roomIndex);
            return calls == null ? 0 : calls.get();
        }

        private int normalRoomCallCount() {
            return java.util.stream.IntStream.range(2, 6).map(this::callsForRoom).sum();
        }

        private int totalCalls() {
            return callsByRoom.values().stream().mapToInt(AtomicInteger::get).sum();
        }

        private long firstNormalStartNanos() {
            return firstNormalStartNanos.get();
        }

        private int normalRoomStartCount() {
            return (int) (4 - normalRoomsStarted.getCount());
        }
    }
}

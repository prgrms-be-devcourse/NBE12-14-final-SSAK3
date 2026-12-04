package com.react.ai.service;

import com.react.ai.repository.AiAnalysisRepository;
import com.react.ai.repository.AiAnalysisTargetRoomRepository;
import com.react.ai.config.AiAnalysisSchedulerProperties;
import com.react.ai.dto.AiAnalysisProcessResult;
import com.react.ai.observability.AiAnalysisLatencyProbe;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.ArrayList;
import java.util.concurrent.CancellationException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

@Component
@Profile("!test")
public class AudienceAnalysisScheduler {
    private static final Logger log = LoggerFactory.getLogger(AudienceAnalysisScheduler.class);

    private final AiAnalysisTargetRoomRepository rooms;
    private final AiAnalysisRepository analyses;
    private final AudienceAnalysisService service;
    private final AiAnalysisWindowCalculator calculator;
    private final Clock clock;
    private final AiAnalysisSchedulerProperties properties;
    private final AiAnalysisSchedulerMetrics metrics;
    private final AsyncTaskExecutor liveRoomExecutor;
    private final AiAnalysisShutdownGate shutdownGate;
    private final AiAnalysisLatencyProbe latencyProbe;
    /**
     * 다음 LIVE 실행에서 먼저 제출할 강연방 ID다. LIVE 조회는 ID 오름차순을 유지하고,
     * 이 커서부터 한 번만 순환해 Executor 포화 시 특정 높은 ID 방이 계속 뒤로 밀리는 일을 막는다.
     */
    private final AtomicLong nextLiveRoomIdCursor = new AtomicLong(Long.MIN_VALUE);

    public AudienceAnalysisScheduler(AiAnalysisTargetRoomRepository rooms, AiAnalysisRepository analyses,
                                     AudienceAnalysisService service, AiAnalysisWindowCalculator calculator,
                                     Clock clock, AiAnalysisSchedulerProperties properties,
                                     AiAnalysisSchedulerMetrics metrics,
                                     @Qualifier("aiLiveRoomAnalysisExecutor") AsyncTaskExecutor liveRoomExecutor) {
        this(rooms, analyses, service, calculator, clock, properties, metrics, liveRoomExecutor,
                new AiAnalysisShutdownGate(), AiAnalysisLatencyProbe.NO_OP);
    }

    public AudienceAnalysisScheduler(AiAnalysisTargetRoomRepository rooms, AiAnalysisRepository analyses,
                                     AudienceAnalysisService service, AiAnalysisWindowCalculator calculator,
                                     Clock clock, AiAnalysisSchedulerProperties properties,
                                     AiAnalysisSchedulerMetrics metrics,
                                     @Qualifier("aiLiveRoomAnalysisExecutor") AsyncTaskExecutor liveRoomExecutor,
                                     AiAnalysisShutdownGate shutdownGate) {
        this(rooms, analyses, service, calculator, clock, properties, metrics, liveRoomExecutor, shutdownGate,
                AiAnalysisLatencyProbe.NO_OP);
    }

    @Autowired
    public AudienceAnalysisScheduler(AiAnalysisTargetRoomRepository rooms, AiAnalysisRepository analyses,
                                     AudienceAnalysisService service, AiAnalysisWindowCalculator calculator,
                                     Clock clock, AiAnalysisSchedulerProperties properties,
                                     AiAnalysisSchedulerMetrics metrics,
                                     @Qualifier("aiLiveRoomAnalysisExecutor") AsyncTaskExecutor liveRoomExecutor,
                                     AiAnalysisShutdownGate shutdownGate,
                                     AiAnalysisLatencyProbe latencyProbe) {
        this.rooms = rooms;
        this.analyses = analyses;
        this.service = service;
        this.calculator = calculator;
        this.clock = clock;
        this.properties = properties;
        this.metrics = metrics;
        this.liveRoomExecutor = liveRoomExecutor;
        this.shutdownGate = shutdownGate;
        this.latencyProbe = latencyProbe == null ? AiAnalysisLatencyProbe.NO_OP : latencyProbe;
    }

    @Scheduled(fixedDelayString = "${app.ai.audience.scheduler.fixed-delay:1000}",
            scheduler = "aiLiveAnalysisTaskScheduler")
    public void processCompletedRegularWindows() {
        long startedAtNanos = System.nanoTime();
        LiveRunAccumulator run = new LiveRunAccumulator();
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDateTime eligibleUntil = now.minus(properties.windowSettleDelay());
        List<Future<RoomRun>> submitted = new ArrayList<>();
        try {
            if (shutdownGate.isStopping()) {
                log.info("AI 정규 분석 종료 드레인 중이므로 새 LIVE 강연방 작업을 제출하지 않습니다.");
                return;
            }
            var liveRooms = rooms.findLiveRoomsWithStartedAt();
            run.targetRooms = liveRooms.size();
            var roomsInSubmissionOrder = roomsInRoundRobinOrder(liveRooms);
            Long firstRejectedRoomId = null;
            int lastSubmittedIndex = -1;
            for (int index = 0; index < roomsInSubmissionOrder.size(); index++) {
                AiAnalysisTargetRoomRepository.LiveRoom room = roomsInSubmissionOrder.get(index);
                if (shutdownGate.isStopping()) {
                    log.info("AI 정규 분석 종료 드레인 중이므로 남은 LIVE 강연방 작업 제출을 중단합니다.");
                    break;
                }
                try {
                    latencyProbe.roomSubmitted(room.roomId());
                    submitted.add(liveRoomExecutor.submit(() -> processRoom(room, eligibleUntil)));
                    lastSubmittedIndex = index;
                } catch (TaskRejectedException e) {
                    // 부모 분석을 만들거나 상태를 바꾸지 않았으므로 다음 fixedDelay 실행에서 다시 선택된다.
                    run.errors++;
                    if (firstRejectedRoomId == null) {
                        firstRejectedRoomId = room.roomId();
                    }
                    log.warn("AI 정규 분석 강연방 작업 제출이 거부되었습니다. roomId={}, exceptionType={}",
                            room.roomId(), e.getClass().getSimpleName());
                }
            }
            advanceLiveRoomCursor(roomsInSubmissionOrder, lastSubmittedIndex, firstRejectedRoomId);
        } catch (RuntimeException e) {
            run.errors++;
            run.remainingKnown = false;
            log.warn("AI 정규 분석 스케줄러 실행에 실패했습니다.", e);
        } finally {
            awaitSubmittedRooms(submitted, run);
            metrics.recordLiveRun(run.toMetric(java.time.Duration.ofNanos(System.nanoTime() - startedAtNanos)));
        }
    }

    private List<AiAnalysisTargetRoomRepository.LiveRoom> roomsInRoundRobinOrder(
            List<AiAnalysisTargetRoomRepository.LiveRoom> liveRooms) {
        if (liveRooms.isEmpty()) {
            return liveRooms;
        }

        long cursor = nextLiveRoomIdCursor.get();
        int startIndex = 0;
        for (int index = 0; index < liveRooms.size(); index++) {
            if (liveRooms.get(index).roomId() >= cursor) {
                startIndex = index;
                break;
            }
        }
        if (startIndex == 0) {
            return liveRooms;
        }

        List<AiAnalysisTargetRoomRepository.LiveRoom> ordered = new ArrayList<>(liveRooms.size());
        ordered.addAll(liveRooms.subList(startIndex, liveRooms.size()));
        ordered.addAll(liveRooms.subList(0, startIndex));
        return ordered;
    }

    private void advanceLiveRoomCursor(List<AiAnalysisTargetRoomRepository.LiveRoom> roomsInSubmissionOrder,
                                       int lastSubmittedIndex, Long firstRejectedRoomId) {
        if (firstRejectedRoomId != null) {
            nextLiveRoomIdCursor.set(firstRejectedRoomId);
            return;
        }
        if (lastSubmittedIndex >= 0) {
            int nextIndex = (lastSubmittedIndex + 1) % roomsInSubmissionOrder.size();
            nextLiveRoomIdCursor.set(roomsInSubmissionOrder.get(nextIndex).roomId());
        }
    }

    /** fixedDelay 다음 실행이 현재 방 작업과 겹치지 않도록 모든 제출 작업을 수렴시킨다. */
    private void awaitSubmittedRooms(List<Future<RoomRun>> submitted, LiveRunAccumulator run) {
        boolean interrupted = false;
        for (Future<RoomRun> future : submitted) {
            while (true) {
                try {
                    run.add(future.get());
                    break;
                } catch (InterruptedException e) {
                    if (!interrupted) {
                        log.warn("AI 정규 분석 스케줄러가 인터럽트되었지만 이미 제출된 강연방 작업의 정합성을 위해 "
                                + "완료까지 대기합니다.");
                    }
                    interrupted = true;
                    run.errors++;
                    run.remainingKnown = false;
                } catch (CancellationException e) {
                    run.errors++;
                    run.remainingKnown = false;
                    log.warn("AI 정규 분석 강연방 작업이 취소되었습니다. exceptionType={}",
                            e.getClass().getSimpleName());
                    break;
                } catch (ExecutionException e) {
                    run.errors++;
                    run.remainingKnown = false;
                    Throwable cause = e.getCause();
                    log.warn("AI 정규 분석 강연방 작업이 예외로 종료되었습니다. exceptionType={}",
                            cause == null ? e.getClass().getSimpleName() : cause.getClass().getSimpleName());
                    break;
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private RoomRun processRoom(AiAnalysisTargetRoomRepository.LiveRoom room, LocalDateTime eligibleUntil) {
        RoomRun run = new RoomRun();
        try {
            if (shutdownGate.isStopping()) {
                return run;
            }
            var windows = calculator.completedWindows(room.startedAt(), eligibleUntil);
            if (windows.isEmpty()) {
                run.remainingWindows = 0;
                return run;
            }
            Set<LocalDateTime> recorded = analyses.findRecordedWindowStarts(room.roomId(), room.startedAt(), eligibleUntil);
            Set<LocalDateTime> resumable = analyses.findResumableBatchWindowStarts(room.roomId(), room.startedAt(),
                    eligibleUntil);
            int processedCount = 0;
            for (AiAnalysisWindowCalculator.AnalysisWindow window : windows) {
                if (shutdownGate.isStopping()) {
                    break;
                }
                boolean resuming = resumable.contains(window.startAt());
                if (recorded.contains(window.startAt()) && !resuming) {
                    continue;
                }
                if (processedCount >= properties.maxWindowsPerRun()) {
                    break;
                }
                AiAnalysisProcessResult result = processWindow(room.roomId(), window);
                processedCount++;
                if (result == null) {
                    run.errors++;
                    continue;
                }
                if (!result.created() && (!resuming
                        || result.status() == com.react.ai.domain.AiAnalysisStatus.PROCESSING)) {
                    continue;
                }
                run.processedWindows++;
                if (result.status() == com.react.ai.domain.AiAnalysisStatus.COMPLETED) {
                    run.completedWindows++;
                    if (isCompletedEmpty(result.analysisId())) {
                        run.emptyWindows++;
                    }
                } else if (result.status() == com.react.ai.domain.AiAnalysisStatus.FAILED) {
                    run.failedWindows++;
                }
            }
            run.remainingWindows = remainingWindowCount(room.roomId(), room.startedAt(), eligibleUntil, windows);
        } catch (RuntimeException e) {
            run.errors++;
            log.warn("AI 정규 분석 강연방 처리에 실패했습니다. roomId={}", room.roomId(), e);
        }
        return run;
    }

    private AiAnalysisProcessResult processWindow(long roomId, AiAnalysisWindowCalculator.AnalysisWindow window) {
        try {
            latencyProbe.windowStarted(roomId, window.startAt(), window.endAt());
            return service.process(roomId, window.startAt(), window.endAt(), shutdownGate::mayStartNewWork);
        } catch (RuntimeException e) {
            log.warn("AI 정규 분석 구간 처리에 실패했습니다. roomId={}, windowStartAt={}", roomId, window.startAt(), e);
            return null;
        }
    }

    private boolean isCompletedEmpty(long analysisId) {
        try {
            return analyses.isCompletedEmpty(analysisId);
        } catch (RuntimeException e) {
            log.debug("AI 빈 분석 구간 메트릭 확인에 실패했습니다. analysisId={}", analysisId, e);
            return false;
        }
    }

    private Integer remainingWindowCount(long roomId, LocalDateTime startedAt, LocalDateTime eligibleUntil,
                                         java.util.List<AiAnalysisWindowCalculator.AnalysisWindow> windows) {
        try {
            Set<LocalDateTime> recorded = analyses.findRecordedWindowStarts(roomId, startedAt, eligibleUntil);
            return (int) windows.stream().filter(window -> !recorded.contains(window.startAt())).count();
        } catch (RuntimeException e) {
            log.debug("AI 미처리 분석 구간 메트릭 확인에 실패했습니다. roomId={}", roomId, e);
            return null;
        }
    }

    private static final class RoomRun {
        private int processedWindows;
        private int completedWindows;
        private int failedWindows;
        private int emptyWindows;
        private Integer remainingWindows;
        private int errors;
    }

    private static final class LiveRunAccumulator {
        private int targetRooms;
        private int processedWindows;
        private int completedWindows;
        private int failedWindows;
        private int emptyWindows;
        private int remainingWindows;
        private boolean remainingKnown = true;
        private int errors;

        private void add(RoomRun room) {
            processedWindows += room.processedWindows;
            completedWindows += room.completedWindows;
            failedWindows += room.failedWindows;
            emptyWindows += room.emptyWindows;
            errors += room.errors;
            if (room.remainingWindows == null) {
                remainingKnown = false;
            } else {
                remainingWindows += room.remainingWindows;
            }
        }

        private AiAnalysisSchedulerMetrics.LiveRun toMetric(java.time.Duration duration) {
            return new AiAnalysisSchedulerMetrics.LiveRun(targetRooms, processedWindows, completedWindows,
                    failedWindows, emptyWindows, remainingKnown ? remainingWindows : null, errors, duration);
        }
    }
}

package com.react.ai.e2e;

import com.react.ai.observability.AiAnalysisLatencyProbe;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** ai-e2e-latency 프로파일에서만 사용하는 메모리 기반 지연 trace 저장소다. */
public final class AiE2eLatencyTraceStore implements AiAnalysisLatencyProbe {
    private static final ZoneId ZONE = ZoneId.of("Asia/Seoul");

    private final Map<Long, MutableRoomTrace> rooms = new ConcurrentHashMap<>();
    private final Map<Long, MutableAnalysisTrace> analyses = new ConcurrentHashMap<>();

    @Override
    public void roomSubmitted(long roomId) {
        room(roomId).roomSubmittedAtEpochMs = now();
    }

    @Override
    public void windowStarted(long roomId, LocalDateTime windowStartAt, LocalDateTime windowEndAt) {
        MutableRoomTrace trace = room(roomId);
        synchronized (trace) {
            trace.workerStartedAtEpochMs = now();
            trace.windowStartAtEpochMs = epoch(windowStartAt);
            trace.windowEndAtEpochMs = epoch(windowEndAt);
        }
    }

    @Override
    public void analysisAcquired(long roomId, long analysisId, LocalDateTime windowStartAt, LocalDateTime windowEndAt) {
        MutableRoomTrace roomTrace = room(roomId);
        synchronized (roomTrace) {
            roomTrace.analysisId = analysisId;
            roomTrace.windowStartAtEpochMs = epoch(windowStartAt);
            roomTrace.windowEndAtEpochMs = epoch(windowEndAt);
            // 같은 analysisId는 PENDING 복구 등으로 다시 획득될 수 있다. 이미 기록한 호출·입력 trace를
            // 새 객체로 바꾸면 유실되므로 최초 획득 시에만 생성한다.
            analyses.computeIfAbsent(analysisId, ignored -> new MutableAnalysisTrace(roomId, analysisId,
                    roomTrace.roomSubmittedAtEpochMs, roomTrace.workerStartedAtEpochMs,
                    roomTrace.windowStartAtEpochMs, roomTrace.windowEndAtEpochMs));
        }
    }

    @Override
    public void geminiRequestStarted(long analysisId, int attemptNumber) {
        MutableAnalysisTrace trace = analyses.get(analysisId);
        if (trace == null) return;
        synchronized (trace) {
            trace.attempts.add(new MutableAttempt(attemptNumber, now()));
        }
    }

    @Override
    public void analysisInputSelected(long analysisId, int sourceMessageCount) {
        MutableAnalysisTrace trace = analyses.get(analysisId);
        if (trace != null) synchronized (trace) { trace.sourceMessageCount = sourceMessageCount; }
    }

    @Override
    public void analysisInputSelected(long analysisId, List<Long> sourceMessageIds) {
        MutableAnalysisTrace trace = analyses.get(analysisId);
        if (trace == null) return;
        synchronized (trace) {
            trace.sourceMessageCount = sourceMessageIds.size();
            trace.sourceMessageIds = List.copyOf(sourceMessageIds);
        }
    }

    @Override
    public void geminiResponseReceived(long analysisId, int attemptNumber, boolean successful) {
        MutableAnalysisTrace trace = analyses.get(analysisId);
        if (trace == null) return;
        synchronized (trace) {
            trace.attempts.stream()
                    .filter(attempt -> attempt.attemptNumber == attemptNumber && attempt.finishedAtEpochMs == null)
                    .max(Comparator.comparingLong(attempt -> attempt.startedAtEpochMs))
                    .ifPresent(attempt -> {
                        attempt.finishedAtEpochMs = now();
                        attempt.successful = successful;
                    });
        }
    }

    @Override
    public void completedCommitted(long roomId, long analysisId) {
        MutableAnalysisTrace trace = analyses.get(analysisId);
        if (trace == null) return;
        synchronized (trace) {
            trace.finalStatus = "COMPLETED";
            trace.completedCommittedAtEpochMs = now();
        }
    }

    @Override
    public void analysisFailed(long analysisId, String errorCode) {
        MutableAnalysisTrace trace = analyses.get(analysisId);
        if (trace == null) return;
        synchronized (trace) {
            trace.finalStatus = "FAILED";
            trace.failureCode = errorCode;
        }
    }

    @Override
    public void analysisValidationFailed(long analysisId, String stage, String code) {
        MutableAnalysisTrace trace = analyses.get(analysisId);
        if (trace == null) return;
        synchronized (trace) {
            trace.validationFailureStage = stage;
            trace.validationFailureCode = code;
        }
    }

    @Override
    public void webSocketPublished(long roomId, long analysisId, int topicGroupCount) {
        MutableAnalysisTrace trace = analyses.get(analysisId);
        if (trace == null) return;
        synchronized (trace) {
            trace.topicGroupCount = topicGroupCount;
            trace.webSocketPublishedAtEpochMs = now();
        }
    }

    public TraceSnapshot snapshot(long roomId) {
        return snapshots(roomId).stream()
                .max(Comparator.comparing(TraceSnapshot::analysisId, Comparator.nullsLast(Long::compareTo)))
                .orElseGet(() -> TraceSnapshot.empty(roomId));
    }

    public List<TraceSnapshot> snapshots(long roomId) {
        return analyses.values().stream()
                .filter(trace -> trace.roomId == roomId)
                .map(this::snapshot)
                .sorted(Comparator.comparing(TraceSnapshot::analysisId))
                .toList();
    }

    private TraceSnapshot snapshot(MutableAnalysisTrace trace) {
        synchronized (trace) {
            return new TraceSnapshot(trace.roomId, trace.analysisId, trace.roomSubmittedAtEpochMs,
                    trace.workerStartedAtEpochMs, trace.windowStartAtEpochMs, trace.windowEndAtEpochMs,
                    List.copyOf(trace.attempts.stream().map(MutableAttempt::snapshot).toList()),
                    trace.sourceMessageCount, trace.sourceMessageIds, trace.finalStatus, trace.failureCode,
                    trace.validationFailureStage, trace.validationFailureCode, trace.topicGroupCount,
                    trace.completedCommittedAtEpochMs, trace.webSocketPublishedAtEpochMs);
        }
    }

    private MutableRoomTrace room(long roomId) {
        return rooms.computeIfAbsent(roomId, ignored -> new MutableRoomTrace());
    }

    private static long now() {
        return System.currentTimeMillis();
    }

    private static long epoch(LocalDateTime value) {
        return value.atZone(ZONE).toInstant().toEpochMilli();
    }

    public record TraceSnapshot(long roomId, Long analysisId, Long roomSubmittedAtEpochMs,
                                Long workerStartedAtEpochMs, Long windowStartAtEpochMs,
                                Long windowEndAtEpochMs, List<AttemptSnapshot> geminiAttempts,
                                Integer sourceMessageCount, List<Long> sourceMessageIds, String finalStatus,
                                String failureCode, String validationFailureStage, String validationFailureCode,
                                Integer topicGroupCount,
                                Long completedCommittedAtEpochMs, Long webSocketPublishedAtEpochMs) {
        static TraceSnapshot empty(long roomId) {
            return new TraceSnapshot(roomId, null, null, null, null, null, List.of(), null, List.of(), null, null,
                    null, null, null, null, null);
        }
    }

    public record AttemptSnapshot(int attemptNumber, long startedAtEpochMs, Long finishedAtEpochMs,
                                  Boolean successful) {
    }

    private static final class MutableRoomTrace {
        private Long analysisId;
        private Long roomSubmittedAtEpochMs;
        private Long workerStartedAtEpochMs;
        private Long windowStartAtEpochMs;
        private Long windowEndAtEpochMs;
    }

    private static final class MutableAnalysisTrace {
        private final long roomId;
        private final long analysisId;
        private final Long roomSubmittedAtEpochMs;
        private final Long workerStartedAtEpochMs;
        private final Long windowStartAtEpochMs;
        private final Long windowEndAtEpochMs;
        private final List<MutableAttempt> attempts = new ArrayList<>();
        private Integer sourceMessageCount;
        private List<Long> sourceMessageIds = List.of();
        private String finalStatus;
        private String failureCode;
        private String validationFailureStage;
        private String validationFailureCode;
        private Integer topicGroupCount;
        private Long completedCommittedAtEpochMs;
        private Long webSocketPublishedAtEpochMs;

        private MutableAnalysisTrace(long roomId, long analysisId, Long roomSubmittedAtEpochMs,
                                     Long workerStartedAtEpochMs, Long windowStartAtEpochMs,
                                     Long windowEndAtEpochMs) {
            this.roomId = roomId;
            this.analysisId = analysisId;
            this.roomSubmittedAtEpochMs = roomSubmittedAtEpochMs;
            this.workerStartedAtEpochMs = workerStartedAtEpochMs;
            this.windowStartAtEpochMs = windowStartAtEpochMs;
            this.windowEndAtEpochMs = windowEndAtEpochMs;
        }
    }

    private static final class MutableAttempt {
        private final int attemptNumber;
        private final long startedAtEpochMs;
        private Long finishedAtEpochMs;
        private Boolean successful;

        private MutableAttempt(int attemptNumber, long startedAtEpochMs) {
            this.attemptNumber = attemptNumber;
            this.startedAtEpochMs = startedAtEpochMs;
        }

        private AttemptSnapshot snapshot() {
            return new AttemptSnapshot(attemptNumber, startedAtEpochMs, finishedAtEpochMs, successful);
        }
    }
}

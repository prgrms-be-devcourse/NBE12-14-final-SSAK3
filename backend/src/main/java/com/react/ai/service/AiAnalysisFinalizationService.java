package com.react.ai.service;

import com.react.ai.domain.AiAnalysisStatus;
import com.react.ai.event.AiAnalysisFinalized;
import com.react.ai.repository.AiAnalysisFinalizationRepository;
import com.react.ai.repository.AiAnalysisRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@Profile("!test")
public class AiAnalysisFinalizationService {
    private static final Logger log = LoggerFactory.getLogger(AiAnalysisFinalizationService.class);

    private final AiAnalysisFinalizationRepository finalizations;
    private final AiAnalysisRepository analyses;
    private final AudienceAnalysisService audienceAnalysisService;
    private final AiAnalysisWindowCalculator calculator;
    private final ApplicationEventPublisher events;
    private final AiAnalysisShutdownGate shutdownGate;

    public AiAnalysisFinalizationService(AiAnalysisFinalizationRepository finalizations, AiAnalysisRepository analyses,
                                         AudienceAnalysisService audienceAnalysisService,
                                         AiAnalysisWindowCalculator calculator, ApplicationEventPublisher events) {
        this(finalizations, analyses, audienceAnalysisService, calculator, events, new AiAnalysisShutdownGate());
    }

    @Autowired
    public AiAnalysisFinalizationService(AiAnalysisFinalizationRepository finalizations, AiAnalysisRepository analyses,
                                         AudienceAnalysisService audienceAnalysisService,
                                         AiAnalysisWindowCalculator calculator, ApplicationEventPublisher events,
                                         AiAnalysisShutdownGate shutdownGate) {
        this.finalizations = finalizations;
        this.analyses = analyses;
        this.audienceAnalysisService = audienceAnalysisService;
        this.calculator = calculator;
        this.events = events;
        this.shutdownGate = shutdownGate;
    }

    public FinalizationRun processPendingRooms(int maxRooms, int maxWindowsPerRoom, Duration leaseDuration) {
        if (shutdownGate.isStopping()) {
            log.info("AI 종료 finalization 드레인 중이므로 새 강연방 claim을 시작하지 않습니다.");
            return new FinalizationRun(0, 0, 0, 0, 0, 0);
        }
        List<AiAnalysisFinalizationRepository.EndedRoom> candidates = finalizations.findCandidates(maxRooms);
        int completedRooms = 0;
        int failedRooms = 0;
        int deferredRooms = 0;
        int failedAnalysisWindows = 0;
        int errors = 0;
        for (AiAnalysisFinalizationRepository.EndedRoom room : candidates) {
            if (shutdownGate.isStopping()) {
                break;
            }
            try {
                FinalizationRoomResult result = processRoom(room, maxWindowsPerRoom, leaseDuration);
                if (result.outcome() == FinalizationOutcome.COMPLETED) {
                    completedRooms++;
                    failedAnalysisWindows += result.failedAnalysisWindows();
                } else if (result.outcome() == FinalizationOutcome.FAILED) {
                    failedRooms++;
                } else if (result.outcome() == FinalizationOutcome.DEFERRED) {
                    deferredRooms++;
                }
            } catch (RuntimeException e) {
                errors++;
                log.warn("AI 종료 finalization 처리에 실패했습니다. roomId={}", room.roomId(), e);
            }
        }
        return new FinalizationRun(candidates.size(), completedRooms, failedRooms, deferredRooms,
                failedAnalysisWindows, errors);
    }

    FinalizationRoomResult processRoom(AiAnalysisFinalizationRepository.EndedRoom room, int maxWindowsPerRoom,
                                       Duration leaseDuration) {
        if (shutdownGate.isStopping()) {
            return FinalizationRoomResult.skipped();
        }
        finalizations.ensurePending(room);
        if (shutdownGate.isStopping()) {
            return FinalizationRoomResult.skipped();
        }
        UUID claimToken = UUID.randomUUID();
        if (!finalizations.claim(room, claimToken, leaseDuration)) {
            return FinalizationRoomResult.skipped();
        }

        try {
            List<AiAnalysisWindowCalculator.AnalysisWindow> expected =
                    calculator.finalizationWindows(room.startedAt(), room.endedAt());
            Map<WindowKey, AiAnalysisStatus> statuses = statuses(room, expected);
            var resumable = analyses.findResumableBatchWindowStarts(room.roomId(), room.startedAt(), room.endedAt());
            int processed = 0;
            for (AiAnalysisWindowCalculator.AnalysisWindow window : expected) {
                if (shutdownGate.isStopping()) {
                    finalizations.release(room.roomId(), claimToken);
                    return FinalizationRoomResult.deferred();
                }
                AiAnalysisStatus existing = statuses.get(WindowKey.of(window));
                if (existing != null && !((existing == AiAnalysisStatus.PENDING
                        || existing == AiAnalysisStatus.PROCESSING)
                        && resumable.contains(window.startAt()))) {
                    continue;
                }
                if (processed >= maxWindowsPerRoom) {
                    break;
                }
                if (!mayContinue(room.roomId(), claimToken, leaseDuration)) {
                    if (shutdownGate.isStopping()) {
                        finalizations.release(room.roomId(), claimToken);
                        return FinalizationRoomResult.deferred();
                    }
                    return FinalizationRoomResult.skipped();
                }
                audienceAnalysisService.process(room.roomId(), window.startAt(), window.endAt(),
                        () -> mayContinue(room.roomId(), claimToken, leaseDuration));
                processed++;
                if (shutdownGate.isStopping()) {
                    finalizations.release(room.roomId(), claimToken);
                    return FinalizationRoomResult.deferred();
                }
                if (!finalizations.renewLease(room.roomId(), claimToken, leaseDuration)) {
                    return FinalizationRoomResult.skipped();
                }
            }

            Map<WindowKey, AiAnalysisStatus> latest = statuses(room, expected);
            if (allTerminal(expected, latest)) {
                int failedAnalysisCount = failedCount(expected, latest);
                if (finalizations.complete(room.roomId(), claimToken, failedAnalysisCount)) {
                    events.publishEvent(new AiAnalysisFinalized(room.roomId()));
                    return FinalizationRoomResult.completed(failedAnalysisCount);
                }
                return FinalizationRoomResult.skipped();
            } else {
                finalizations.release(room.roomId(), claimToken);
                return FinalizationRoomResult.deferred();
            }
        } catch (IllegalArgumentException e) {
            if (finalizations.markFailed(room.roomId(), claimToken, "INVALID_LECTURE_TIME")) {
                events.publishEvent(new AiAnalysisFinalized(room.roomId()));
                return FinalizationRoomResult.failed();
            }
            return FinalizationRoomResult.skipped();
        } catch (RuntimeException e) {
            finalizations.release(room.roomId(), claimToken);
            throw e;
        }
    }

    private boolean mayContinue(long roomId, UUID claimToken, Duration leaseDuration) {
        return !shutdownGate.isStopping() && finalizations.renewLease(roomId, claimToken, leaseDuration);
    }

    private Map<WindowKey, AiAnalysisStatus> statuses(AiAnalysisFinalizationRepository.EndedRoom room,
                                                       List<AiAnalysisWindowCalculator.AnalysisWindow> expected) {
        if (expected.isEmpty()) {
            return Map.of();
        }
        Map<WindowKey, AiAnalysisStatus> statuses = new HashMap<>();
        for (AiAnalysisRepository.Analysis analysis : analyses.findWithin(
                room.roomId(), room.startedAt(), room.endedAt())) {
            statuses.put(new WindowKey(analysis.windowStartAt(), analysis.windowEndAt()), analysis.status());
        }
        return statuses;
    }

    private boolean allTerminal(List<AiAnalysisWindowCalculator.AnalysisWindow> expected,
                                Map<WindowKey, AiAnalysisStatus> statuses) {
        return expected.stream().allMatch(window -> isTerminal(statuses.get(WindowKey.of(window))));
    }

    private int failedCount(List<AiAnalysisWindowCalculator.AnalysisWindow> expected,
                            Map<WindowKey, AiAnalysisStatus> statuses) {
        return (int) expected.stream()
                .filter(window -> statuses.get(WindowKey.of(window)) == AiAnalysisStatus.FAILED)
                .count();
    }

    private boolean isTerminal(AiAnalysisStatus status) {
        return status == AiAnalysisStatus.COMPLETED || status == AiAnalysisStatus.FAILED;
    }

    private record WindowKey(java.time.LocalDateTime startAt, java.time.LocalDateTime endAt) {
        static WindowKey of(AiAnalysisWindowCalculator.AnalysisWindow window) {
            return new WindowKey(window.startAt(), window.endAt());
        }
    }

    public record FinalizationRun(int targetRooms, int completedRooms, int failedRooms, int deferredRooms,
                                  int failedAnalysisWindows, int errors) {
    }

    private record FinalizationRoomResult(FinalizationOutcome outcome, int failedAnalysisWindows) {
        static FinalizationRoomResult completed(int failedAnalysisWindows) {
            return new FinalizationRoomResult(FinalizationOutcome.COMPLETED, failedAnalysisWindows);
        }

        static FinalizationRoomResult failed() {
            return new FinalizationRoomResult(FinalizationOutcome.FAILED, 0);
        }

        static FinalizationRoomResult deferred() {
            return new FinalizationRoomResult(FinalizationOutcome.DEFERRED, 0);
        }

        static FinalizationRoomResult skipped() {
            return new FinalizationRoomResult(FinalizationOutcome.SKIPPED, 0);
        }
    }

    private enum FinalizationOutcome {
        COMPLETED,
        FAILED,
        DEFERRED,
        SKIPPED
    }
}

package com.react.ai.observability;

import java.time.LocalDateTime;
import java.util.List;

/**
 * AI 분석 지연을 관측하기 위한 선택적 훅이다.
 *
 * <p>기본 구현은 아무 일도 하지 않는다. 실제 E2E 측정 프로파일에서만
 * 테스트 전용 구현으로 교체하며, 채팅 본문·Gemini 응답 같은 민감 데이터는 전달하지 않는다.</p>
 */
public interface AiAnalysisLatencyProbe {
    AiAnalysisLatencyProbe NO_OP = new AiAnalysisLatencyProbe() {
    };

    default long schedulerRunStarted() { return 0L; }
    default void liveRoomsLookupStarted(long runId) { }
    default void liveRoomsLookupFinished(long runId, int roomCount) { }
    default void roomTaskSubmitted(long runId, long roomId) { roomSubmitted(roomId); }
    default void roomTaskAccepted(long runId, long roomId) { }
    default void roomTaskRejected(long runId, long roomId) { }
    default void roomTaskStarted(long runId, long roomId) { }
    default void roomPreparationLookup(long runId, long roomId, String method) { }
    default void roomTaskFinished(long runId, long roomId, boolean noAnalysisTarget) { }
    default void futureWaitStarted(long runId) { }
    default void futureWaitFinished(long runId) { }
    default void schedulerRunFinished(long runId) { }

    default void roomSubmitted(long roomId) {
    }

    default void windowStarted(long roomId, LocalDateTime windowStartAt, LocalDateTime windowEndAt) {
    }

    default void analysisAcquired(long roomId, long analysisId, LocalDateTime windowStartAt,
                                  LocalDateTime windowEndAt) {
    }

    default void analysisInputSelected(long analysisId, int sourceMessageCount) {
    }

    default void analysisInputSelected(long analysisId, List<Long> sourceMessageIds) {
        analysisInputSelected(analysisId, sourceMessageIds.size());
    }

    default void geminiRequestStarted(long analysisId, int attemptNumber) {
    }

    default void geminiResponseReceived(long analysisId, int attemptNumber, boolean successful) {
    }
    default void geminiResultValidated(long analysisId, int attemptNumber, boolean successful, String errorCode) { }

    default void batchGeminiRequestStarted(long analysisId, long batchId, int attemptNumber) { }
    default void batchGeminiResponseReceived(long analysisId, long batchId, int attemptNumber, boolean successful) { }
    default void batchGeminiResultValidated(long analysisId, long batchId, int attemptNumber,
                                            boolean successful, String errorCode) { }
    default void batchValidationFailed(long analysisId, long batchId, int batchIndex, String stage, String code) { }
    default void sourceIdValidationRejected(long analysisId, List<Long> allowedRepresentativeIds,
                                            List<Long> returnedSourceMessageIds) { }

    default void completedCommitted(long roomId, long analysisId) {
    }

    default void analysisFailed(long analysisId, String errorCode) {
    }

    default void analysisValidationFailed(long analysisId, String stage, String code) {
    }

    default void webSocketPublished(long roomId, long analysisId, int topicGroupCount) {
    }
}

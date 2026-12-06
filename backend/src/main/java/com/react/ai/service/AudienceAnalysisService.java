package com.react.ai.service;

import com.react.ai.config.AudienceAnalysisRetryProperties;
import com.react.ai.config.AudienceAnalysisCostProperties;
import com.react.ai.domain.AiLlmCallStatus;
import com.react.ai.domain.AiAnalysisStatus;
import com.react.ai.dto.AiAnalysisProcessResult;
import com.react.ai.dto.AiAnalysisResult;
import com.react.ai.dto.AudienceAnalysisLlmResponse;
import com.react.ai.dto.AudienceAnalysisInputMessage;
import com.react.ai.dto.AudienceMessage;
import com.react.ai.dto.PreprocessedAudienceMessages;
import com.react.ai.dto.AiLlmCallUsage;
import com.react.ai.exception.InvalidAiAnalysisResultException;
import com.react.ai.exception.AiAnalysisValidationException;
import com.react.ai.exception.AiAnalysisCallLimitExceededException;
import com.react.ai.exception.GeminiAudienceAnalysisErrorCode;
import com.react.ai.exception.GeminiAudienceAnalysisException;
import com.react.ai.repository.AiAnalysisRepository;
import com.react.ai.repository.AiLlmCallUsageRepository;
import com.react.ai.repository.AudienceMessageRepository;
import com.react.ai.observability.AiAnalysisLatencyProbe;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * 스케줄러와 외부 LLM 제공자에 의존하지 않는 분석 처리 코어다.
 */
public class AudienceAnalysisService {
    private static final Logger log = LoggerFactory.getLogger(AudienceAnalysisService.class);
    private final AiAnalysisRepository analyses;
    private final AudienceMessageRepository messages;
    private final AudienceAnalysisLlmClient llmClient;
    private final AiAnalysisJsonParser jsonParser;
    private final AudienceAnalysisRetryProperties retryProperties;
    private final AiLlmCallUsageRepository usages;
    private final AudienceAnalysisCostProperties costProperties;
    private final AiLlmCostCalculator costCalculator;
    private final AiAnalysisCompletionService completions;
    private final AudienceMessagePreprocessor preprocessor;
    private final AudienceAnalysisBatchCoordinator batchCoordinator;
    private final AudienceAnalysisCallBudget callBudget;
    private final AiAnalysisLatencyProbe latencyProbe;
    private final AiAnalysisSourceValidator sourceValidator = new AiAnalysisSourceValidator();

    public AudienceAnalysisService(AiAnalysisRepository analyses, AudienceMessageRepository messages,
                                   AudienceAnalysisLlmClient llmClient, AiAnalysisJsonParser jsonParser) {
        this(analyses, messages, llmClient, jsonParser,
                new AudienceAnalysisRetryProperties(1, Duration.ZERO, Duration.ofSeconds(5)), null,
                new AudienceAnalysisCostProperties(null, null), noOpCompletions(analyses),
                new AudienceMessagePreprocessor());
    }

    public AudienceAnalysisService(AiAnalysisRepository analyses, AudienceMessageRepository messages,
                                   AudienceAnalysisLlmClient llmClient, AiAnalysisJsonParser jsonParser,
                                   AudienceAnalysisRetryProperties retryProperties) {
        this(analyses, messages, llmClient, jsonParser, retryProperties, null,
                new AudienceAnalysisCostProperties(null, null), noOpCompletions(analyses),
                new AudienceMessagePreprocessor());
    }

    public AudienceAnalysisService(AiAnalysisRepository analyses, AudienceMessageRepository messages,
                                   AudienceAnalysisLlmClient llmClient, AiAnalysisJsonParser jsonParser,
                                   AudienceAnalysisRetryProperties retryProperties,
                                   AiLlmCallUsageRepository usages,
                                   AudienceAnalysisCostProperties costProperties) {
        this(analyses, messages, llmClient, jsonParser, retryProperties, usages, costProperties,
                noOpCompletions(analyses), new AudienceMessagePreprocessor());
    }

    public AudienceAnalysisService(AiAnalysisRepository analyses, AudienceMessageRepository messages,
                                   AudienceAnalysisLlmClient llmClient, AiAnalysisJsonParser jsonParser,
                                   AudienceAnalysisRetryProperties retryProperties,
                                   AiLlmCallUsageRepository usages,
                                   AudienceAnalysisCostProperties costProperties,
                                   AiAnalysisCompletionService completions) {
        this(analyses, messages, llmClient, jsonParser, retryProperties, usages, costProperties, completions,
                new AudienceMessagePreprocessor());
    }

    public AudienceAnalysisService(AiAnalysisRepository analyses, AudienceMessageRepository messages,
                                   AudienceAnalysisLlmClient llmClient, AiAnalysisJsonParser jsonParser,
                                   AudienceAnalysisRetryProperties retryProperties,
                                   AiLlmCallUsageRepository usages,
                                   AudienceAnalysisCostProperties costProperties,
                                   AiAnalysisCompletionService completions,
                                   AudienceMessagePreprocessor preprocessor) {
        this(analyses, messages, llmClient, jsonParser, retryProperties, usages, costProperties,
                completions, preprocessor, null);
    }

    public AudienceAnalysisService(AiAnalysisRepository analyses, AudienceMessageRepository messages,
                                   AudienceAnalysisLlmClient llmClient, AiAnalysisJsonParser jsonParser,
                                   AudienceAnalysisRetryProperties retryProperties,
                                   AiLlmCallUsageRepository usages,
                                   AudienceAnalysisCostProperties costProperties,
                                   AiAnalysisCompletionService completions,
                                   AudienceMessagePreprocessor preprocessor,
                                   AudienceAnalysisBatchCoordinator batchCoordinator) {
        this(analyses, messages, llmClient, jsonParser, retryProperties, usages, costProperties,
                completions, preprocessor, batchCoordinator, AudienceAnalysisCallBudget.unlimited());
    }

    public AudienceAnalysisService(AiAnalysisRepository analyses, AudienceMessageRepository messages,
                                   AudienceAnalysisLlmClient llmClient, AiAnalysisJsonParser jsonParser,
                                   AudienceAnalysisRetryProperties retryProperties,
                                   AiLlmCallUsageRepository usages,
                                   AudienceAnalysisCostProperties costProperties,
                                   AiAnalysisCompletionService completions,
                                   AudienceMessagePreprocessor preprocessor,
                                   AudienceAnalysisBatchCoordinator batchCoordinator,
                                   AudienceAnalysisCallBudget callBudget) {
        this(analyses, messages, llmClient, jsonParser, retryProperties, usages, costProperties, completions,
                preprocessor, batchCoordinator, callBudget, AiAnalysisLatencyProbe.NO_OP);
    }

    public AudienceAnalysisService(AiAnalysisRepository analyses, AudienceMessageRepository messages,
                                   AudienceAnalysisLlmClient llmClient, AiAnalysisJsonParser jsonParser,
                                   AudienceAnalysisRetryProperties retryProperties,
                                   AiLlmCallUsageRepository usages,
                                   AudienceAnalysisCostProperties costProperties,
                                   AiAnalysisCompletionService completions,
                                   AudienceMessagePreprocessor preprocessor,
                                   AudienceAnalysisBatchCoordinator batchCoordinator,
                                   AudienceAnalysisCallBudget callBudget,
                                   AiAnalysisLatencyProbe latencyProbe) {
        this.analyses = analyses;
        this.messages = messages;
        this.llmClient = llmClient;
        this.jsonParser = jsonParser;
        this.retryProperties = retryProperties;
        this.usages = usages;
        this.costProperties = costProperties;
        this.costCalculator = new AiLlmCostCalculator();
        this.completions = completions;
        this.preprocessor = preprocessor;
        this.batchCoordinator = batchCoordinator;
        this.callBudget = callBudget == null ? AudienceAnalysisCallBudget.unlimited() : callBudget;
        this.latencyProbe = latencyProbe == null ? AiAnalysisLatencyProbe.NO_OP : latencyProbe;
    }

    public AiAnalysisProcessResult process(long roomId, LocalDateTime windowStartAt, LocalDateTime windowEndAt) {
        return process(roomId, windowStartAt, windowEndAt, () -> true);
    }

    public AiAnalysisProcessResult process(long roomId, LocalDateTime windowStartAt, LocalDateTime windowEndAt,
                                           BooleanSupplier mayContinue) {
        validateWindow(roomId, windowStartAt, windowEndAt);
        var acquired = analyses.acquire(roomId, windowStartAt, windowEndAt);
        latencyProbe.analysisAcquired(roomId, acquired.analysis().id(), windowStartAt, windowEndAt);
        if (!acquired.created()) {
            if (batchCoordinator != null && acquired.analysis().status() == AiAnalysisStatus.PENDING) {
                return recoverPendingAnalysis(roomId, acquired.analysis().id(), windowStartAt, windowEndAt,
                        mayContinue);
            }
            if (batchCoordinator != null && acquired.analysis().status() == AiAnalysisStatus.PROCESSING
                    && batchCoordinator.hasBatches(acquired.analysis().id())) {
                return batchCoordinator.resume(roomId, acquired.analysis().id(), false, mayContinue);
            }
            if (batchCoordinator != null && acquired.analysis().status() == AiAnalysisStatus.PROCESSING) {
                return recoverMissingBatchManifest(roomId, acquired.analysis().id(), windowStartAt, windowEndAt,
                        mayContinue);
            }
            return new AiAnalysisProcessResult(acquired.analysis().id(), acquired.analysis().status(), false, 0);
        }

        List<AudienceMessage> candidates;
        PreprocessedAudienceMessages preprocessed;
        try {
            candidates = messages.findAudienceMessages(roomId, windowStartAt, windowEndAt);
            latencyProbe.analysisInputSelected(acquired.analysis().id(),
                    candidates.stream().map(AudienceMessage::messageId).toList());
            preprocessed = preprocessor.preprocess(candidates);
        } catch (Exception e) {
            return failCreatedAnalysis(acquired.analysis().id(), e);
        }
        if (batchCoordinator != null && batchCoordinator.needsBatch(preprocessed)) {
            return batchCoordinator.start(roomId, acquired.analysis().id(), preprocessed, mayContinue);
        }
        return processSingleAnalysis(roomId, acquired.analysis().id(), candidates, preprocessed, true, mayContinue);
    }

    /** 새 분석과 PENDING 복구 분석은 같은 조건부 상태 전이 뒤에만 Gemini를 호출한다. */
    private AiAnalysisProcessResult processSingleAnalysis(long roomId, long analysisId,
                                                          List<AudienceMessage> candidates,
                                                          PreprocessedAudienceMessages preprocessed,
                                                          boolean created, BooleanSupplier mayContinue) {
        if (!analyses.markProcessing(analysisId)) {
            // 다른 작업자가 먼저 처리 권한을 얻었거나 stale recovery가 먼저 종결했다.
            // 조건부 UPDATE가 0건인 것은 DB 인프라 오류가 아니라 정상 경쟁 결과다.
            return currentAnalysis(analysisId);
        }
        try {
            if (preprocessed.inputMessages().isEmpty()) {
                if (!completions.completeEmpty(roomId, analysisId)) {
                    throw new IllegalStateException("빈 분석 구간을 완료 상태로 변경할 수 없습니다.");
                }
                return new AiAnalysisProcessResult(analysisId, AiAnalysisStatus.COMPLETED, created, 0);
            }
            ValidatedResponse validated = analyzeWithRetry(roomId, analysisId, preprocessed, candidates, mayContinue);
            AiAnalysisResult expandedResult = validated.result();
            completions.completeWithTopics(roomId, analysisId, expandedResult, validated.response().modelName());
            return new AiAnalysisProcessResult(analysisId, AiAnalysisStatus.COMPLETED, created,
                    expandedResult.topics().size());
        } catch (Exception e) {
            if (!analyses.markFailed(analysisId, safeErrorMessage(e))) {
                if (!created) {
                    return currentAnalysis(analysisId);
                }
                throw new IllegalStateException("분석 실패 상태로 변경할 수 없습니다.", e);
            }
            if (e instanceof AiAnalysisValidationException validation) {
                latencyProbe.analysisValidationFailed(analysisId, validation.stage().name(), validation.code().name());
            }
            latencyProbe.analysisFailed(analysisId, safeErrorMessage(e));
            return new AiAnalysisProcessResult(analysisId, AiAnalysisStatus.FAILED, created, 0);
        }
    }

    private AiAnalysisProcessResult failCreatedAnalysis(long analysisId, Exception e) {
        if (!analyses.markProcessing(analysisId)) {
            throw new IllegalStateException("분석 처리 상태로 변경할 수 없습니다.", e);
        }
        if (!analyses.markFailed(analysisId, safeErrorMessage(e))) {
            throw new IllegalStateException("분석 실패 상태로 변경할 수 없습니다.", e);
        }
        latencyProbe.analysisFailed(analysisId, safeErrorMessage(e));
        return new AiAnalysisProcessResult(analysisId, AiAnalysisStatus.FAILED, true, 0);
    }

    /**
     * markProcessing 직후 종료되어 manifest가 없는 경우에만 입력을 다시 읽는다.
     * 상한 이내의 기존 단일 호출 분석은 기존 stale 정책을 그대로 따른다.
     */
    private AiAnalysisProcessResult recoverMissingBatchManifest(long roomId, long analysisId,
                                                                 LocalDateTime windowStartAt,
                                                                 LocalDateTime windowEndAt,
                                                                 BooleanSupplier mayContinue) {
        List<AudienceMessage> candidates = messages.findAudienceMessages(roomId, windowStartAt, windowEndAt);
        PreprocessedAudienceMessages preprocessed = preprocessor.preprocess(candidates);
        if (!batchCoordinator.needsBatch(preprocessed)) {
            return new AiAnalysisProcessResult(analysisId, AiAnalysisStatus.PROCESSING, false, 0);
        }
        return batchCoordinator.recoverMissingManifest(roomId, analysisId, preprocessed, mayContinue);
    }

    /**
     * PENDING은 Gemini 호출 전에만 남을 수 있으므로 입력을 다시 읽어 안전하게 처리 권한을 획득한다.
     * 현재 입력이 batch 대상이면 기존 batch 초기화 복구를 사용한다.
     */
    private AiAnalysisProcessResult recoverPendingAnalysis(long roomId, long analysisId,
                                                           LocalDateTime windowStartAt,
                                                           LocalDateTime windowEndAt,
                                                           BooleanSupplier mayContinue) {
        List<AudienceMessage> candidates = messages.findAudienceMessages(roomId, windowStartAt, windowEndAt);
        latencyProbe.analysisInputSelected(analysisId, candidates.stream().map(AudienceMessage::messageId).toList());
        PreprocessedAudienceMessages preprocessed = preprocessor.preprocess(candidates);
        if (batchCoordinator.needsBatch(preprocessed)) {
            return batchCoordinator.recoverPending(roomId, analysisId, preprocessed, mayContinue);
        }
        return processSingleAnalysis(roomId, analysisId, candidates, preprocessed, false, mayContinue);
    }

    private AiAnalysisProcessResult currentAnalysis(long analysisId) {
        var analysis = analyses.findById(analysisId).orElseThrow();
        return new AiAnalysisProcessResult(analysis.id(), analysis.status(), false, 0);
    }

    private void validateWindow(long roomId, LocalDateTime windowStartAt, LocalDateTime windowEndAt) {
        if (roomId <= 0 || windowStartAt == null || windowEndAt == null || !windowStartAt.isBefore(windowEndAt)) {
            throw new IllegalArgumentException("분석 구간이 올바르지 않습니다.");
        }
    }

    private ValidatedResponse analyzeWithRetry(long roomId, long analysisId,
                                               PreprocessedAudienceMessages preprocessed,
                                               List<AudienceMessage> candidates, BooleanSupplier mayContinue) {
        int retryCount = 0;
        boolean correctDuplicateSourceIds = false;
        while (true) {
            if (retryCount > 0 && !mayContinue.getAsBoolean()) {
                throw new IllegalStateException("종료 드레인 중 Gemini 재호출을 중단합니다.");
            }
            if (retryCount > 0 && !analyses.isProcessing(analysisId)) {
                throw new IllegalStateException("분석이 더 이상 PROCESSING 상태가 아니므로 Gemini 재시도를 중단합니다.");
            }
            int attemptNumber = retryCount + 1;
            // 예산 저장소 오류나 상한 소진은 HTTP 호출이 아니므로 호출 이력에 기록하지 않는다.
            if (!callBudget.tryReserve(roomId)) {
                throw new AiAnalysisCallLimitExceededException();
            }
            long startedAtNanos = System.nanoTime();
            latencyProbe.geminiRequestStarted(analysisId, attemptNumber);
            AudienceAnalysisLlmResponse response;
            try {
                response = correctDuplicateSourceIds
                        ? llmClient.analyze(preprocessed.inputMessages(), true)
                        : llmClient.analyze(preprocessed.inputMessages());
                latencyProbe.geminiResponseReceived(analysisId, attemptNumber, true);
            } catch (GeminiAudienceAnalysisException e) {
                latencyProbe.geminiResponseReceived(analysisId, attemptNumber, false);
                recordFailedCall(analysisId, attemptNumber, e.errorCode().name(), e.usage(),
                        elapsedMillis(startedAtNanos));
                if (!e.retryable() || retryCount >= retryProperties.maxRetries()) {
                    throw e;
                }
                retryCount++;
                waitBeforeRetry(e);
                continue;
            } catch (RuntimeException e) {
                latencyProbe.geminiResponseReceived(analysisId, attemptNumber, false);
                recordFailedCall(analysisId, attemptNumber, "AI_ANALYSIS_PROCESSING_FAILED", null,
                        elapsedMillis(startedAtNanos));
                throw e;
            }
            try {
                ValidatedResponse validated = validateResponse(response, preprocessed, candidates);
                latencyProbe.geminiResultValidated(analysisId, attemptNumber, true,
                        null);
                recordSuccessfulCall(analysisId, attemptNumber, response, elapsedMillis(startedAtNanos));
                return validated;
            } catch (AiAnalysisValidationException e) {
                latencyProbe.geminiResultValidated(analysisId, attemptNumber, false, e.code().name());
                recordFailedCall(analysisId, attemptNumber, "INVALID_LLM_RESPONSE",
                        response == null ? null : response.usage(), elapsedMillis(startedAtNanos));
                if (e.stage() != AiAnalysisValidationException.Stage.SOURCE_ID_VALIDATION
                        || e.code() != AiAnalysisValidationException.Code.SOURCE_ID_DUPLICATED_ACROSS_TOPICS
                        || retryCount >= retryProperties.maxRetries()) {
                    throw e;
                }
                retryCount++;
                correctDuplicateSourceIds = true;
            } catch (RuntimeException e) {
                latencyProbe.geminiResultValidated(analysisId, attemptNumber, false,
                        "AI_ANALYSIS_PROCESSING_FAILED");
                recordFailedCall(analysisId, attemptNumber, "AI_ANALYSIS_PROCESSING_FAILED",
                        response == null ? null : response.usage(), elapsedMillis(startedAtNanos));
                throw e;
            }
        }
    }

    private ValidatedResponse validateResponse(AudienceAnalysisLlmResponse response,
                                               PreprocessedAudienceMessages preprocessed,
                                               List<AudienceMessage> candidates) {
        if (response == null || response.content() == null || response.modelName() == null
                || response.modelName().isBlank() || response.modelName().length() > 100) {
            throw new AiAnalysisValidationException(AiAnalysisValidationException.Stage.GEMINI_RESPONSE_VALIDATION,
                    AiAnalysisValidationException.Code.MISSING_RESPONSE_CONTENT_OR_MODEL,
                    "LLM 응답에 모델 정보 또는 결과가 없습니다.");
        }
        AiAnalysisResult result = jsonParser.parse(response.content());
        validateSourceMessageIds(preprocessed.originalMessageIdsByRepresentative().keySet(), result);
        AiAnalysisResult expanded;
        try {
            expanded = preprocessed.expandSourceMessageIds(result);
        } catch (IllegalArgumentException e) {
            throw new AiAnalysisValidationException(AiAnalysisValidationException.Stage.SOURCE_ID_EXPANSION,
                    AiAnalysisValidationException.Code.SOURCE_ID_EXPANSION_FAILED,
                    "대표 메시지 ID를 원본 메시지 ID로 확장할 수 없습니다.", e);
        }
        validateSourceMessages(candidates, expanded);
        return new ValidatedResponse(response, expanded);
    }

    private record ValidatedResponse(AudienceAnalysisLlmResponse response, AiAnalysisResult result) { }

    private long elapsedMillis(long startedAtNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos);
    }

    private void recordSuccessfulCall(long analysisId, int attemptNumber, AudienceAnalysisLlmResponse response,
                                      long durationMs) {
        try {
            AudienceAnalysisLlmResponse.Usage usage = response.usage();
            var estimate = costCalculator.estimate(usage, costProperties).orElse(null);
            saveUsage(new AiLlmCallUsage(
                    analysisId, attemptNumber, safeModelName(response.modelName()), AiLlmCallStatus.SUCCESS, null,
                    usage == null ? null : usage.promptTokenCount(),
                    usage == null ? null : usage.outputTokenCount(),
                    usage == null ? null : usage.totalTokenCount(),
                    durationMs,
                    estimate == null ? null : estimate.inputUsdPerMillionTokens(),
                    estimate == null ? null : estimate.outputUsdPerMillionTokens(),
                    estimate == null ? null : estimate.estimatedCostMicrousd()
            ));
        } catch (RuntimeException e) {
            log.warn("AI Gemini 성공 호출 이력 생성에 실패했습니다. analysisId={}, attemptNumber={}",
                    analysisId, attemptNumber, e);
        }
    }

    private void recordFailedCall(long analysisId, int attemptNumber, String errorCode,
                                  AudienceAnalysisLlmResponse.Usage usage, long durationMs) {
        try {
            var estimate = costCalculator.estimate(usage, costProperties).orElse(null);
            saveUsage(new AiLlmCallUsage(
                    analysisId, attemptNumber, safeModelName(llmClient.modelName()), AiLlmCallStatus.FAILED, errorCode,
                    usage == null ? null : usage.promptTokenCount(),
                    usage == null ? null : usage.outputTokenCount(),
                    usage == null ? null : usage.totalTokenCount(),
                    durationMs,
                    estimate == null ? null : estimate.inputUsdPerMillionTokens(),
                    estimate == null ? null : estimate.outputUsdPerMillionTokens(),
                    estimate == null ? null : estimate.estimatedCostMicrousd()
            ));
        } catch (RuntimeException e) {
            log.warn("AI Gemini 실패 호출 이력 생성에 실패했습니다. analysisId={}, attemptNumber={}",
                    analysisId, attemptNumber, e);
        }
    }

    /** 호출 이력은 관측용 부가 데이터다. 저장 장애가 분석 결과의 상태 전이를 방해하지 않는다. */
    private void saveUsage(AiLlmCallUsage usage) {
        if (usages == null) {
            return;
        }
        try {
            usages.save(usage);
        } catch (RuntimeException e) {
            log.warn("AI Gemini 호출 이력 저장에 실패했습니다. analysisId={}, attemptNumber={}",
                    usage.analysisId(), usage.attemptNumber(), e);
        }
    }

    private String safeModelName(String modelName) {
        return modelName == null || modelName.isBlank() || modelName.length() > 100 ? null : modelName;
    }

    private void waitBeforeRetry(GeminiAudienceAnalysisException failure) {
        Duration delay = retryDelay(failure);
        if (delay.isZero()) {
            return;
        }
        try {
            Thread.sleep(delay.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GeminiAudienceAnalysisException(GeminiAudienceAnalysisErrorCode.INTERRUPTED, false, null,
                    "Gemini 분석 재시도 대기 중 인터럽트되었습니다.");
        }
    }

    private Duration retryDelay(GeminiAudienceAnalysisException failure) {
        Duration retryAfter = failure.retryAfter();
        if (retryAfter != null && !retryAfter.isNegative()) {
            return retryAfter.compareTo(retryProperties.maxRetryAfter()) > 0
                    ? retryProperties.maxRetryAfter() : retryAfter;
        }
        return retryProperties.retryDelay();
    }

    private void validateSourceMessages(List<AudienceMessage> candidates, AiAnalysisResult result) {
        Set<Long> candidateIds = new HashSet<>();
        for (AudienceMessage message : candidates) {
            candidateIds.add(message.messageId());
        }
        sourceValidator.validate(candidateIds, result, AiAnalysisValidationException.Stage.EXPANDED_SOURCE_VALIDATION);
    }

    private void validateSourceMessageIds(Set<Long> candidateIds, AiAnalysisResult result) {
        sourceValidator.validate(candidateIds, result);
    }

    private String safeErrorMessage(Exception e) {
        if (e instanceof GeminiAudienceAnalysisException geminiException) {
            return geminiException.errorCode().name();
        }
        if (e instanceof InvalidAiAnalysisResultException) {
            return "INVALID_LLM_RESPONSE";
        }
        if (e instanceof AiAnalysisCallLimitExceededException) {
            return AiAnalysisCallLimitExceededException.ERROR_CODE;
        }
        return "AI_ANALYSIS_PROCESSING_FAILED";
    }

    private static AiAnalysisCompletionService noOpCompletions(AiAnalysisRepository analyses) {
        return new AiAnalysisCompletionService(analyses, event -> { });
    }
}

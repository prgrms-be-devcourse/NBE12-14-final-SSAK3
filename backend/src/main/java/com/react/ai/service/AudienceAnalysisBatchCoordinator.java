package com.react.ai.service;

import com.react.ai.config.AiAnalysisSchedulerProperties;
import com.react.ai.config.GeminiAudienceAnalysisProperties;
import com.react.ai.domain.AiAnalysisBatchStatus;
import com.react.ai.domain.AiAnalysisStatus;
import com.react.ai.dto.AiAnalysisProcessResult;
import com.react.ai.dto.AiAnalysisResult;
import com.react.ai.dto.AiTopicResult;
import com.react.ai.dto.PreprocessedAudienceMessages;
import com.react.ai.exception.GeminiAudienceAnalysisException;
import com.react.ai.exception.AiAnalysisValidationException;
import com.react.ai.exception.InvalidAiAnalysisResultException;
import com.react.ai.exception.InvalidStoredAiBatchDataException;
import com.react.ai.repository.AiAnalysisBatchRepository;
import com.react.ai.repository.AiAnalysisRepository;
import com.react.ai.observability.AiAnalysisLatencyProbe;
import org.springframework.beans.factory.annotation.Autowired;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** 배치 중간 결과는 내부에 보관하고, 모든 배치가 완료된 뒤에만 기존 분석 결과를 확정한다. */
@Component
public class AudienceAnalysisBatchCoordinator {
    private static final Logger log = LoggerFactory.getLogger(AudienceAnalysisBatchCoordinator.class);
    private final AiAnalysisRepository analyses;
    private final AiAnalysisBatchRepository batches;
    private final AudienceAnalysisBatchSplitter splitter;
    private final AudienceAnalysisBatchService batchService;
    private final AudienceAnalysisBatchInputRestorer restorer;
    private final AiAnalysisJsonParser parser;
    private final AiAnalysisCompletionService completions;
    private final GeminiAudienceAnalysisProperties gemini;
    private final AiAnalysisSchedulerProperties scheduler;
    private final AiAnalysisLatencyProbe latencyProbe;
    private final AiAnalysisSourceValidator sources = new AiAnalysisSourceValidator();

    public AudienceAnalysisBatchCoordinator(AiAnalysisRepository analyses, AiAnalysisBatchRepository batches,
                                            AudienceAnalysisBatchSplitter splitter, AudienceAnalysisBatchService batchService,
                                            AudienceAnalysisBatchInputRestorer restorer, AiAnalysisJsonParser parser,
                                            AiAnalysisCompletionService completions, GeminiAudienceAnalysisProperties gemini,
                                            AiAnalysisSchedulerProperties scheduler) {
        this(analyses, batches, splitter, batchService, restorer, parser, completions, gemini, scheduler,
                AiAnalysisLatencyProbe.NO_OP);
    }

    @Autowired
    public AudienceAnalysisBatchCoordinator(AiAnalysisRepository analyses, AiAnalysisBatchRepository batches,
                                            AudienceAnalysisBatchSplitter splitter, AudienceAnalysisBatchService batchService,
                                            AudienceAnalysisBatchInputRestorer restorer, AiAnalysisJsonParser parser,
                                            AiAnalysisCompletionService completions, GeminiAudienceAnalysisProperties gemini,
                                            AiAnalysisSchedulerProperties scheduler, AiAnalysisLatencyProbe latencyProbe) {

        this.analyses = analyses;
        this.batches = batches;
        this.splitter = splitter;
        this.batchService = batchService;
        this.restorer = restorer;
        this.parser = parser;
        this.completions = completions;
        this.gemini = gemini;
        this.scheduler = scheduler;
        this.latencyProbe = latencyProbe == null ? AiAnalysisLatencyProbe.NO_OP : latencyProbe;
    }

    public boolean needsBatch(PreprocessedAudienceMessages input) {
        return input.inputMessages().size() > gemini.maxMessages()
                || input.inputMessages().stream().mapToLong(message -> message.content().length()).sum()
                > gemini.maxInputCharacters();
    }

    public boolean hasBatches(long analysisId) {
        return batches.existsForAnalysis(analysisId);
    }

    public AiAnalysisProcessResult start(long roomId, long analysisId, PreprocessedAudienceMessages input,
                                         BooleanSupplier mayContinue) {
        return initializeAndResume(roomId, analysisId, input, true, false, mayContinue);
    }

    /** batch 초기화가 롤백되어 PENDING으로 남은 부모를 다시 초기화한다. */
    public AiAnalysisProcessResult recoverPending(long roomId, long analysisId, PreprocessedAudienceMessages input,
                                                  BooleanSupplier mayContinue) {
        return initializeAndResume(roomId, analysisId, input, false, false, mayContinue);
    }

    /** manifest 없이 남은 PROCESSING 부모를 재시작 후 같은 입력 규칙으로 복구한다. */
    public AiAnalysisProcessResult recoverMissingManifest(long roomId, long analysisId,
                                                           PreprocessedAudienceMessages input,
                                                           BooleanSupplier mayContinue) {
        return initializeAndResume(roomId, analysisId, input, false, true, mayContinue);
    }

    private AiAnalysisProcessResult initializeAndResume(long roomId, long analysisId,
                                                        PreprocessedAudienceMessages input,
                                                        boolean created, boolean allowProcessingParent,
                                                        BooleanSupplier mayContinue) {
        try {
            var pendingBatches = splitter.split(input, gemini.maxMessages(), gemini.maxInputCharacters());
            var initialized = allowProcessingParent
                    ? batches.initializeForProcessing(analysisId, pendingBatches)
                    : batches.initializePendingForProcessing(analysisId, pendingBatches);
            if (initialized.status() != AiAnalysisStatus.PROCESSING) {
                return new AiAnalysisProcessResult(analysisId, initialized.status(), false, 0);
            }
            if (!initialized.initialized() && !batches.existsForAnalysis(analysisId)) {
                return current(analysisId);
            }
        } catch (DuplicateKeyException ignored) {
            // 이전 배포 중 생성된 manifest와의 경쟁은 아래 resume의 claim으로 조정한다.
        } catch (GeminiAudienceAnalysisException e) {
            return fail(analysisId, created, e.errorCode().name());
        } catch (RuntimeException e) {
            warnRetry(analysisId, "INITIALIZE", e);
            // manifest 저장·조회 인프라 오류는 부모를 종결하지 않는다. 다음 스케줄러가 다시 시도한다.
            return current(analysisId);
        }
        return resume(roomId, analysisId, created, mayContinue);
    }

    public AiAnalysisProcessResult resume(long roomId, long analysisId, boolean created,
                                          BooleanSupplier mayContinue) {
        AudienceAnalysisBatchService.RunResult run;
        try {
            run = batchService.process(analysisId, scheduler.finalizationLeaseDuration(), mayContinue);
        } catch (InvalidStoredAiBatchDataException e) {
            return failTerminalStoredData(analysisId, created, "BATCH_RUN", e);
        } catch (RuntimeException e) {
            warnRetry(analysisId, "BATCH_RUN", e);
            // 다른 작업자의 DB 조회·연결 오류는 현재 claim을 보유한 작업자의 부모 상태를 바꾸면 안 된다.
            return current(analysisId);
        }
        if (run.outcome() == AudienceAnalysisBatchService.BatchOutcome.NOT_PROCESSING) {
            return current(analysisId);
        }
        if (run.outcome() == AudienceAnalysisBatchService.BatchOutcome.FAILED) {
            try {
                var failed = batches.findByAnalysis(analysisId).stream()
                        .filter(batch -> batch.status() == AiAnalysisBatchStatus.FAILED).findFirst().orElseThrow();
                return fail(analysisId, created, failed.errorCode());
            } catch (InvalidStoredAiBatchDataException e) {
                return failTerminalStoredData(analysisId, created, "FAILED_BATCH_LOOKUP", e);
            } catch (RuntimeException e) {
                warnRetry(analysisId, "FAILED_BATCH_LOOKUP", e);
                return current(analysisId);
            }
        }
        if (run.outcome() != AudienceAnalysisBatchService.BatchOutcome.ALL_BATCHES_COMPLETED) {
            return processing(analysisId, created);
        }
        try {
            return complete(roomId, analysisId, created);
        } catch (InvalidStoredAiBatchDataException e) {
            return failTerminalStoredData(analysisId, created, "FINALIZE", e);
        } catch (RuntimeException e) {
            if (e instanceof InvalidAiAnalysisResultException) {
                return fail(analysisId, created, "INVALID_LLM_RESPONSE",
                        e instanceof AiAnalysisValidationException validation ? validation : null);
            }
            warnRetry(analysisId, "FINALIZE", e);
            // 최종 저장 전의 DB 오류는 모든 배치 결과를 보존한 채 다음 실행에서 재확정한다.
            return current(analysisId);
        }
    }

    private AiAnalysisProcessResult failTerminalStoredData(long analysisId, boolean created, String stage,
                                                            InvalidStoredAiBatchDataException exception) {
        warnRetry(analysisId, stage, exception);
        return fail(analysisId, created, exception.errorCode());
    }

    private AiAnalysisProcessResult fail(long analysisId, boolean created, String errorCode) {
        return fail(analysisId, created, errorCode, null);
    }

    private AiAnalysisProcessResult fail(long analysisId, boolean created, String errorCode,
                                         AiAnalysisValidationException validation) {
        try {
            if (!analyses.markFailed(analysisId, errorCode)) {
                return current(analysisId);
            }
            recordFailedAfterCommit(analysisId, errorCode, validation);
            return new AiAnalysisProcessResult(analysisId, AiAnalysisStatus.FAILED, created, 0);
        } catch (RuntimeException e) {
            warnRetry(analysisId, "MARK_PARENT_FAILED", e);
            return current(analysisId);
        }
    }

    private void recordFailedAfterCommit(long analysisId, String errorCode,
                                         AiAnalysisValidationException validation) {
        Runnable record = () -> {
            if (validation != null) {
                log.warn("AI 배치 병합 검증 실패: analysisId={}, stage={}, code={}",
                        analysisId, validation.stage(), validation.code());
            }
            try {
                latencyProbe.analysisFailed(analysisId, errorCode);
                if (validation != null) {
                    latencyProbe.analysisValidationFailed(analysisId,
                            validation.stage().name(), validation.code().name());
                }
            } catch (RuntimeException e) {
                log.debug("AI 배치 실패 trace 기록에 실패했습니다. analysisId={}", analysisId);
            }
        };
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        record.run();
                    }
                });
            }
            // 커밋 콜백을 등록할 수 없다면 롤백 가능성이 있으므로 trace를 남기지 않는다.
            return;
        }
        // 현재 호출 경로에는 외부 트랜잭션이 없으므로 조건부 UPDATE 반환 시 이미 커밋된 상태다.
        record.run();
    }

    private void warnRetry(long analysisId, String stage, RuntimeException exception) {
        log.warn("AI 배치 분석 처리 예외: analysisId={}, stage={}, exceptionType={}",
                analysisId, stage, exception.getClass().getSimpleName());
    }

    private AiAnalysisProcessResult processing(long analysisId, boolean created) {
        return new AiAnalysisProcessResult(analysisId, AiAnalysisStatus.PROCESSING, created, 0);
    }

    private AiAnalysisProcessResult complete(long roomId, long analysisId, boolean created) {
        var analysis = analyses.findById(analysisId).orElseThrow();
        if (analysis.roomId() != roomId || analysis.status() != AiAnalysisStatus.PROCESSING) {
            return current(analysisId);
        }
        var stored = batches.findByAnalysis(analysisId);
        if (stored.isEmpty() || stored.stream().anyMatch(batch -> batch.status() != AiAnalysisBatchStatus.COMPLETED)) {
            return new AiAnalysisProcessResult(analysisId, AiAnalysisStatus.PROCESSING, created, 0);
        }
        List<AiTopicResult> topics = new ArrayList<>();
        String modelName = null;
        for (int index = 0; index < stored.size(); index++) {
            var batch = stored.get(index);
            if (batch.batchIndex() != index) {
                throw new AiAnalysisValidationException(AiAnalysisValidationException.Stage.BATCH_MERGE_VALIDATION,
                        AiAnalysisValidationException.Code.BATCH_INDEX_MISMATCH,
                        "저장된 AI 배치 정보가 올바르지 않습니다.");
            }
            if (batch.modelName() == null || batch.modelName().isBlank()) {
                throw new AiAnalysisValidationException(AiAnalysisValidationException.Stage.BATCH_MERGE_VALIDATION,
                        AiAnalysisValidationException.Code.BATCH_MODEL_MISSING,
                        "저장된 AI 배치 정보가 올바르지 않습니다.");
            }
            if (modelName == null) {
                modelName = batch.modelName();
            } else if (!modelName.equals(batch.modelName())) {
                throw new AiAnalysisValidationException(AiAnalysisValidationException.Stage.BATCH_MERGE_VALIDATION,
                        AiAnalysisValidationException.Code.BATCH_MODEL_MISMATCH,
                        "배치의 Gemini 모델이 서로 다릅니다.");
            }
            var input = restorer.restore(analysis, batch);
            AiAnalysisResult result = parser.parse(batches.findResultJson(batch.id()));
            Set<Long> representatives = new HashSet<>();
            input.inputMessages().forEach(message -> representatives.add(message.messageId()));
            sources.validate(representatives, result);
            var expanded = new PreprocessedAudienceMessages(input.inputMessages(),
                    input.originalMessageIdsByRepresentative()).expandSourceMessageIds(result);
            topics.addAll(expanded.topics());
        }
        AiAnalysisResult combined = new AiAnalysisResult(List.copyOf(topics));
        Set<Long> allowedOriginals = new HashSet<>();
        for (var batch : stored) {
            batch.inputManifest().messages().forEach(message -> allowedOriginals.addAll(message.originalMessageIds()));
        }
        sources.validate(allowedOriginals, combined,
                AiAnalysisValidationException.Stage.BATCH_MERGE_VALIDATION);
        completions.completeWithTopics(roomId, analysisId, combined, modelName);
        return new AiAnalysisProcessResult(analysisId, AiAnalysisStatus.COMPLETED, created, topics.size());
    }

    private AiAnalysisProcessResult current(long analysisId) {
        var analysis = analyses.findById(analysisId).orElseThrow();
        return new AiAnalysisProcessResult(analysisId, analysis.status(), false, 0);
    }
}

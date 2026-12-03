package com.react.ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.react.ai.config.AudienceAnalysisCostProperties;
import com.react.ai.config.AudienceAnalysisRetryProperties;
import com.react.ai.domain.AiAnalysisStatus;
import com.react.ai.dto.AudienceAnalysisInputMessage;
import com.react.ai.dto.AudienceAnalysisLlmResponse;
import com.react.ai.dto.AudienceMessage;
import com.react.ai.dto.PreprocessedAudienceMessages;
import com.react.ai.observability.AiAnalysisLatencyProbe;
import com.react.ai.repository.AiAnalysisRepository;
import com.react.ai.repository.AudienceMessageRepository;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AudienceAnalysisValidationObservationTest {
    private final AiAnalysisRepository analyses = mock(AiAnalysisRepository.class);
    private final AudienceMessageRepository messages = mock(AudienceMessageRepository.class);
    private final AudienceAnalysisLlmClient llm = mock(AudienceAnalysisLlmClient.class);
    private final AiAnalysisCompletionService completions = mock(AiAnalysisCompletionService.class);
    private final LocalDateTime start = LocalDateTime.of(2026, 12, 3, 10, 0);
    private final LocalDateTime end = start.plusSeconds(30);

    @Test
    void Gemini_응답_검증_실패_단계를_관측한다() {
        when(llm.analyze(org.mockito.ArgumentMatchers.any())).thenReturn(new AudienceAnalysisLlmResponse(null, "fake-model"));

        CapturingProbe probe = process(new AudienceMessagePreprocessor());

        assertThat(probe.stage.get()).isEqualTo("GEMINI_RESPONSE_VALIDATION");
        assertThat(probe.code.get()).isEqualTo("MISSING_RESPONSE_CONTENT_OR_MODEL");
    }

    @Test
    void JSON_파싱_실패_단계를_관측한다() {
        when(llm.analyze(org.mockito.ArgumentMatchers.any())).thenReturn(response("{topics:[]}"));

        CapturingProbe probe = process(new AudienceMessagePreprocessor());

        assertThat(probe.stage.get()).isEqualTo("JSON_PARSING");
        assertThat(probe.code.get()).isEqualTo("INVALID_JSON");
    }

    @Test
    void 대표_메시지_ID_검증_실패_단계를_관측한다() {
        when(llm.analyze(org.mockito.ArgumentMatchers.any())).thenReturn(response("""
                {"topics":[{"topic":"주제","summary":"요약","category":"QUESTION","sourceMessageIds":[999]}]}
                """));

        CapturingProbe probe = process(new AudienceMessagePreprocessor());

        assertThat(probe.stage.get()).isEqualTo("SOURCE_ID_VALIDATION");
        assertThat(probe.code.get()).isEqualTo("SOURCE_ID_NOT_IN_INPUT");
    }

    @Test
    void 원본_ID_확장_후_중복은_확장_검증_단계로_관측한다() {
        when(llm.analyze(org.mockito.ArgumentMatchers.any())).thenReturn(response("""
                {"topics":[
                  {"topic":"주제1","summary":"요약","category":"QUESTION","sourceMessageIds":[100]},
                  {"topic":"주제2","summary":"요약","category":"OPINION","sourceMessageIds":[101]}]}
                """));
        AudienceMessagePreprocessor inconsistentPreprocessor = new AudienceMessagePreprocessor() {
            @Override
            public PreprocessedAudienceMessages preprocess(List<AudienceMessage> ignored) {
                Map<Long, List<Long>> originals = new LinkedHashMap<>();
                originals.put(100L, List.of(100L));
                originals.put(101L, List.of(100L));
                return new PreprocessedAudienceMessages(List.of(
                        new AudienceAnalysisInputMessage(100L, "질문 하나", 1),
                        new AudienceAnalysisInputMessage(101L, "질문 둘", 1)), originals);
            }
        };

        CapturingProbe probe = process(inconsistentPreprocessor);

        assertThat(probe.stage.get()).isEqualTo("EXPANDED_SOURCE_VALIDATION");
        assertThat(probe.code.get()).isEqualTo("SOURCE_ID_DUPLICATED_ACROSS_TOPICS");
    }

    private CapturingProbe process(AudienceMessagePreprocessor preprocessor) {
        var analysis = new AiAnalysisRepository.Analysis(1L, 10L, start, end, AiAnalysisStatus.PENDING);
        when(analyses.acquire(10L, start, end)).thenReturn(new AiAnalysisRepository.AcquiredAnalysis(analysis, true));
        when(analyses.markProcessing(1L)).thenReturn(true);
        when(analyses.markFailed(anyLong(), org.mockito.ArgumentMatchers.any())).thenReturn(true);
        when(messages.findAudienceMessages(10L, start, end))
                .thenReturn(List.of(new AudienceMessage(100L, 10L, "질문", start),
                        new AudienceMessage(101L, 10L, "의견", start)));
        CapturingProbe probe = new CapturingProbe();
        AudienceAnalysisService service = new AudienceAnalysisService(analyses, messages, llm,
                new AiAnalysisJsonParser(new ObjectMapper()), new AudienceAnalysisRetryProperties(1, Duration.ZERO, Duration.ofSeconds(1)),
                null, new AudienceAnalysisCostProperties(null, null), completions, preprocessor, null,
                AudienceAnalysisCallBudget.unlimited(), probe);
        service.process(10L, start, end);
        return probe;
    }

    private AudienceAnalysisLlmResponse response(String content) {
        return new AudienceAnalysisLlmResponse(content, "fake-model");
    }

    private static final class CapturingProbe implements AiAnalysisLatencyProbe {
        private final AtomicReference<String> stage = new AtomicReference<>();
        private final AtomicReference<String> code = new AtomicReference<>();

        @Override
        public void analysisValidationFailed(long analysisId, String stage, String code) {
            this.stage.set(stage);
            this.code.set(code);
        }
    }
}

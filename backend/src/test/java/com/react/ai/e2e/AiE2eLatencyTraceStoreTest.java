package com.react.ai.e2e;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AiE2eLatencyTraceStoreTest {

    @Test
    void 완료된_분석의_호출_토픽수_및_발행시각을_보존한다() {
        AiE2eLatencyTraceStore store = new AiE2eLatencyTraceStore();
        LocalDateTime start = LocalDateTime.of(2030, 1, 1, 10, 0);
        LocalDateTime end = start.plusSeconds(30);

        store.roomSubmitted(10L);
        store.windowStarted(10L, start, end);
        store.analysisAcquired(10L, 99L, start, end);
        store.geminiRequestStarted(99L, 1);
        store.geminiResponseReceived(99L, 1, true);
        store.completedCommitted(10L, 99L);
        store.webSocketPublished(10L, 99L, 2);

        var snapshot = store.snapshot(10L);

        assertThat(snapshot.analysisId()).isEqualTo(99L);
        assertThat(snapshot.finalStatus()).isEqualTo("COMPLETED");
        assertThat(snapshot.topicGroupCount()).isEqualTo(2);
        assertThat(snapshot.geminiAttempts()).singleElement().satisfies(attempt -> {
            assertThat(attempt.successful()).isTrue();
            assertThat(attempt.finishedAtEpochMs()).isNotNull();
        });
        assertThat(snapshot.completedCommittedAtEpochMs()).isNotNull();
        assertThat(snapshot.webSocketPublishedAtEpochMs()).isNotNull();
    }

    @Test
    void 실패한_분석은_실패코드와_함께_구분한다() {
        AiE2eLatencyTraceStore store = new AiE2eLatencyTraceStore();
        LocalDateTime start = LocalDateTime.of(2030, 1, 1, 10, 0);

        store.analysisAcquired(10L, 99L, start, start.plusSeconds(30));
        store.analysisFailed(99L, "GEMINI_TIMEOUT");

        var snapshot = store.snapshot(10L);

        assertThat(snapshot.finalStatus()).isEqualTo("FAILED");
        assertThat(snapshot.failureCode()).isEqualTo("GEMINI_TIMEOUT");
        assertThat(snapshot.completedCommittedAtEpochMs()).isNull();
    }

    @Test
    void 같은_방의_분석_window별_trace를_각각_보존한다() {
        AiE2eLatencyTraceStore store = new AiE2eLatencyTraceStore();
        LocalDateTime start = LocalDateTime.of(2030, 1, 1, 10, 0);

        store.roomSubmitted(10L);
        store.windowStarted(10L, start, start.plusSeconds(30));
        store.analysisAcquired(10L, 99L, start, start.plusSeconds(30));
        store.analysisInputSelected(99L, 60);
        store.completedCommitted(10L, 99L);
        store.windowStarted(10L, start.plusSeconds(30), start.plusSeconds(60));
        store.analysisAcquired(10L, 100L, start.plusSeconds(30), start.plusSeconds(60));
        store.analysisInputSelected(100L, 1);

        assertThat(store.snapshots(10L)).extracting(AiE2eLatencyTraceStore.TraceSnapshot::analysisId)
                .containsExactly(99L, 100L);
        assertThat(store.snapshots(10L).getFirst().sourceMessageCount()).isEqualTo(60);
        assertThat(store.snapshots(10L).get(1).sourceMessageCount()).isEqualTo(1);
    }

    @Test
    void 같은_analysisId를_다시_획득해도_기존_입력과_호출_trace를_유지한다() {
        AiE2eLatencyTraceStore store = new AiE2eLatencyTraceStore();
        LocalDateTime start = LocalDateTime.of(2030, 1, 1, 10, 0);

        store.roomSubmitted(10L);
        store.windowStarted(10L, start, start.plusSeconds(30));
        store.analysisAcquired(10L, 99L, start, start.plusSeconds(30));
        store.analysisInputSelected(99L, List.of(1L, 2L));
        store.geminiRequestStarted(99L, 1);
        store.analysisAcquired(10L, 99L, start, start.plusSeconds(30));

        var snapshot = store.snapshot(10L);

        assertThat(snapshot.sourceMessageIds()).containsExactly(1L, 2L);
        assertThat(snapshot.geminiAttempts()).hasSize(1);
    }

    @Test
    void 검증_실패의_단계와_코드만_보존한다() {
        AiE2eLatencyTraceStore store = new AiE2eLatencyTraceStore();
        LocalDateTime start = LocalDateTime.of(2030, 1, 1, 10, 0);

        store.analysisAcquired(10L, 99L, start, start.plusSeconds(30));
        store.analysisValidationFailed(99L, "SOURCE_ID_VALIDATION", "SOURCE_ID_NOT_IN_INPUT");
        store.analysisFailed(99L, "INVALID_LLM_RESPONSE");

        var snapshot = store.snapshot(10L);

        assertThat(snapshot.validationFailureStage()).isEqualTo("SOURCE_ID_VALIDATION");
        assertThat(snapshot.validationFailureCode()).isEqualTo("SOURCE_ID_NOT_IN_INPUT");
        assertThat(snapshot.failureCode()).isEqualTo("INVALID_LLM_RESPONSE");
    }
}

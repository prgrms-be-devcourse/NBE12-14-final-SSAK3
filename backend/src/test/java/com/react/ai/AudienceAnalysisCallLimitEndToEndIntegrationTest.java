package com.react.ai;

import com.react.ai.config.AiAnalysisSchedulerProperties;
import com.react.ai.config.AudienceAnalysisCallLimitProperties;
import com.react.ai.config.AudienceAnalysisCostProperties;
import com.react.ai.config.AudienceAnalysisRetryProperties;
import com.react.ai.config.GeminiAudienceAnalysisProperties;
import com.react.ai.domain.AiAnalysisBatchStatus;
import com.react.ai.domain.AiAnalysisStatus;
import com.react.ai.domain.TopicCategory;
import com.react.ai.dto.AiTopicResult;
import com.react.ai.dto.AudienceAnalysisLlmResponse;
import com.react.ai.exception.GeminiAudienceAnalysisErrorCode;
import com.react.ai.exception.GeminiAudienceAnalysisException;
import com.react.ai.repository.AiAnalysisBatchAttemptRepository;
import com.react.ai.repository.AiAnalysisBatchRepository;
import com.react.ai.repository.AiAnalysisRepository;
import com.react.ai.repository.AiLectureRoomLlmCallBudgetRepository;
import com.react.ai.repository.AiLlmCallUsageRepository;
import com.react.ai.repository.AudienceMessageRepository;
import com.react.ai.service.AiAnalysisCompletionService;
import com.react.ai.service.AiAnalysisJsonParser;
import com.react.ai.service.AudienceAnalysisBatchCoordinator;
import com.react.ai.service.AudienceAnalysisBatchInputRestorer;
import com.react.ai.service.AudienceAnalysisBatchService;
import com.react.ai.service.AudienceAnalysisBatchSplitter;
import com.react.ai.service.AudienceAnalysisCallBudget;
import com.react.ai.service.AudienceAnalysisCallBudgetService;
import com.react.ai.service.AudienceAnalysisLlmClient;
import com.react.ai.service.AudienceAnalysisService;
import com.react.ai.service.AudienceMessagePreprocessor;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.ActiveProfiles;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
class AudienceAnalysisCallLimitEndToEndIntegrationTest {
    private static final LocalDateTime START = LocalDateTime.of(2026, 12, 2, 10, 0);
    private static final Duration RETRY_DELAY = Duration.ZERO;

    @Autowired JdbcClient jdbc;
    @Autowired DataSource dataSource;
    @Autowired AiAnalysisRepository analyses;
    @Autowired AiAnalysisBatchRepository batches;
    @Autowired AiAnalysisBatchAttemptRepository attempts;
    @Autowired AiLectureRoomLlmCallBudgetRepository budgets;
    @Autowired AudienceMessageRepository messages;
    @Autowired AudienceMessagePreprocessor preprocessor;
    @Autowired AudienceAnalysisBatchSplitter splitter;
    @Autowired AudienceAnalysisBatchInputRestorer restorer;
    @Autowired AiLlmCallUsageRepository usages;

    private long roomId;
    private long participantId;

    @BeforeEach
    void prepare() {
        assertThat(jdbc.sql("SELECT DATABASE()").query(String.class).single()).isEqualTo("react_test");
        Flyway.configure().dataSource(dataSource).load().migrate();
        String key = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO users(email, password_hash, name, created_at) VALUES (?, 'hash', 'host', NOW())")
                .param(key + "@example.com").update();
        long hostId = jdbc.sql("SELECT id FROM users WHERE email = ?").param(key + "@example.com")
                .query(Long.class).single();
        jdbc.sql("""
                INSERT INTO lecture_rooms(host_user_id, title, join_code, status, created_at, started_at)
                VALUES (?, 'Gemini 호출 상한 E2E', ?, 'LIVE', NOW(), ?)
                """).params(hostId, key, START).update();
        roomId = jdbc.sql("SELECT id FROM lecture_rooms WHERE join_code = ?").param(key).query(Long.class).single();
        jdbc.sql("""
                INSERT INTO lecture_participants(lecture_room_id, nickname, participant_token_hash, joined_at)
                VALUES (?, '청중', ?, NOW())
                """).params(roomId, key + "-participant").update();
        participantId = jdbc.sql("SELECT id FROM lecture_participants WHERE participant_token_hash = ?")
                .param(key + "-participant").query(Long.class).single();
    }

    @Test
    void 일반_분석은_상한_도달_후_HTTP_호출_없이_FAILED가_된다() {
        insertMessage("첫 질문", START.plusSeconds(1));
        insertMessage("두 번째 질문", START.plusSeconds(31));
        AtomicInteger calls = new AtomicInteger();
        AudienceAnalysisService service = service(1, inputs -> {
            calls.incrementAndGet();
            return response(inputs.getFirst().messageId());
        }, new AudienceAnalysisRetryProperties(1, RETRY_DELAY, Duration.ofSeconds(5)));

        assertThat(service.process(roomId, START, START.plusSeconds(30)).status())
                .isEqualTo(AiAnalysisStatus.COMPLETED);
        assertThat(service.process(roomId, START.plusSeconds(30), START.plusSeconds(60)).status())
                .isEqualTo(AiAnalysisStatus.FAILED);

        assertThat(calls).hasValue(1);
        assertThat(errorFor(START.plusSeconds(30))).isEqualTo("ROOM_LLM_CALL_LIMIT_EXCEEDED");
        assertThat(callHistoryCount()).isEqualTo(1);
        assertThat(budgets.reservedCallCount(roomId)).isEqualTo(1);
    }

    @Test
    void 재시도도_각각_예산을_차감한다() {
        insertMessage("재시도 질문", START.plusSeconds(1));
        AtomicInteger calls = new AtomicInteger();
        AudienceAnalysisService service = service(2, inputs -> {
            if (calls.incrementAndGet() == 1) {
                throw new GeminiAudienceAnalysisException(GeminiAudienceAnalysisErrorCode.HTTP_5XX,
                        true, null, "테스트용 일시 오류");
            }
            return response(inputs.getFirst().messageId());
        }, new AudienceAnalysisRetryProperties(1, RETRY_DELAY, Duration.ofSeconds(5)));

        assertThat(service.process(roomId, START, START.plusSeconds(30)).status())
                .isEqualTo(AiAnalysisStatus.COMPLETED);

        assertThat(calls).hasValue(2);
        assertThat(callHistoryCount()).isEqualTo(2);
        assertThat(budgets.reservedCallCount(roomId)).isEqualTo(2);
    }

    @Test
    void 재시도_직전에_예산이_소진되면_추가_Gemini_호출_없이_FAILED가_된다() {
        insertMessage("재시도 상한 질문", START.plusSeconds(1));
        AtomicInteger calls = new AtomicInteger();
        AudienceAnalysisService service = service(1, inputs -> {
            calls.incrementAndGet();
            throw new GeminiAudienceAnalysisException(GeminiAudienceAnalysisErrorCode.HTTP_5XX,
                    true, null, "테스트용 일시 오류");
        }, new AudienceAnalysisRetryProperties(1, RETRY_DELAY, Duration.ofSeconds(5)));

        assertThat(service.process(roomId, START, START.plusSeconds(30)).status())
                .isEqualTo(AiAnalysisStatus.FAILED);

        assertThat(calls).hasValue(1);
        assertThat(errorFor(START)).isEqualTo("ROOM_LLM_CALL_LIMIT_EXCEEDED");
        assertThat(callHistoryCount()).isEqualTo(1);
        assertThat(budgets.reservedCallCount(roomId)).isEqualTo(1);
    }

    @Test
    void 예산_저장소_오류가_나면_Gemini를_호출하지_않는다() {
        insertMessage("저장소 오류 질문", START.plusSeconds(1));
        AtomicInteger calls = new AtomicInteger();
        AudienceAnalysisCallBudget unavailableBudget = ignored -> {
            throw new DataAccessResourceFailureException("테스트용 DB 연결 오류");
        };
        AudienceAnalysisService service = service(unavailableBudget, inputs -> {
            calls.incrementAndGet();
            return response(inputs.getFirst().messageId());
        }, new AudienceAnalysisRetryProperties(1, RETRY_DELAY, Duration.ofSeconds(5)));

        assertThat(service.process(roomId, START, START.plusSeconds(30)).status())
                .isEqualTo(AiAnalysisStatus.FAILED);

        assertThat(calls).hasValue(0);
        assertThat(errorFor(START)).isEqualTo("AI_ANALYSIS_PROCESSING_FAILED");
        assertThat(callHistoryCount()).isZero();
    }

    @Test
    void 배치의_두번째_호출은_상한에서_차단되고_부모와_배치가_FAILED가_된다() {
        for (int index = 0; index < 101; index++) {
            insertMessage("서로 다른 질문 " + index, START.plusSeconds(1));
        }
        AtomicInteger calls = new AtomicInteger();
        AudienceAnalysisService service = service(1, inputs -> {
            calls.incrementAndGet();
            return response(inputs.getFirst().messageId());
        }, new AudienceAnalysisRetryProperties(1, RETRY_DELAY, Duration.ofSeconds(5)));

        var result = service.process(roomId, START, START.plusSeconds(30));

        assertThat(result.status()).isEqualTo(AiAnalysisStatus.FAILED);
        assertThat(calls).hasValue(1);
        assertThat(batches.findByAnalysis(result.analysisId())).extracting(AiAnalysisBatchRepository.Batch::status)
                .containsExactly(AiAnalysisBatchStatus.COMPLETED, AiAnalysisBatchStatus.FAILED);
        assertThat(batches.findByAnalysis(result.analysisId()).getLast().errorCode())
                .isEqualTo("ROOM_LLM_CALL_LIMIT_EXCEEDED");
        assertThat(callHistoryCount()).isEqualTo(1);
        assertThat(budgets.reservedCallCount(roomId)).isEqualTo(1);
    }

    private AudienceAnalysisService service(int maxCalls, AudienceAnalysisLlmClient llm,
                                            AudienceAnalysisRetryProperties retry) {
        var budget = new AudienceAnalysisCallBudgetService(budgets, new AudienceAnalysisCallLimitProperties(maxCalls));
        return service(budget, llm, retry);
    }

    private AudienceAnalysisService service(AudienceAnalysisCallBudget budget, AudienceAnalysisLlmClient llm,
                                            AudienceAnalysisRetryProperties retry) {
        var parser = new AiAnalysisJsonParser(new ObjectMapper());
        var completions = new AiAnalysisCompletionService(analyses, event -> { });
        var batchService = new AudienceAnalysisBatchService(analyses, batches, attempts, restorer, llm, parser,
                usages, retry, new AudienceAnalysisCostProperties(null, null), budget);
        var coordinator = new AudienceAnalysisBatchCoordinator(analyses, batches, splitter, batchService, restorer,
                parser, completions, new GeminiAudienceAnalysisProperties("", "fake", "", null, null,
                100, 32_000, 2_048, 128_000), new AiAnalysisSchedulerProperties(3));
        return new AudienceAnalysisService(analyses, messages, llm, parser, retry, usages,
                new AudienceAnalysisCostProperties(null, null), completions, preprocessor, coordinator, budget);
    }

    private void insertMessage(String content, LocalDateTime receivedAt) {
        jdbc.sql("""
                INSERT INTO chat_messages(lecture_room_id, participant_id, content, received_at)
                VALUES (?, ?, ?, ?)
                """).params(roomId, participantId, content, receivedAt).update();
    }

    private AudienceAnalysisLlmResponse response(long messageId) {
        return new AudienceAnalysisLlmResponse("""
                {"topics":[{"topic":"질문","summary":"질문이 나왔습니다.","category":"QUESTION","sourceMessageIds":[%d]}]}
                """.formatted(messageId), "fake-model");
    }

    private String errorFor(LocalDateTime windowStartAt) {
        return jdbc.sql("SELECT error_message FROM ai_analyses WHERE lecture_room_id = ? AND window_start_at = ?")
                .params(roomId, windowStartAt).query(String.class).single();
    }

    private int callHistoryCount() {
        return jdbc.sql("""
                SELECT COUNT(*) FROM ai_llm_call_usages usage_row
                JOIN ai_analyses analysis_row ON analysis_row.id = usage_row.analysis_id
                WHERE analysis_row.lecture_room_id = ?
                """).param(roomId).query(Integer.class).single();
    }
}

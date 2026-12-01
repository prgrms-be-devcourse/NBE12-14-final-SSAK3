package com.react.ai.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.react.ai.config.GeminiAudienceAnalysisProperties;
import com.react.ai.dto.AiAnalysisResult;
import com.react.ai.dto.AiTopicResult;
import com.react.ai.dto.AudienceAnalysisInputMessage;
import com.react.ai.dto.AudienceAnalysisLlmResponse;
import com.react.ai.dto.AudienceMessage;
import com.react.ai.dto.PreprocessedAudienceMessages;
import com.react.ai.exception.GeminiAudienceAnalysisException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * QUESTION 전용 정책과 QUESTION+MIXED 정책의 질문 전달 차이를 측정하는 opt-in 실제 Gemini 평가다.
 * Spring 컨텍스트와 DB를 사용하지 않으며, 8개 기존 fixture를 한 번씩만 호출한다.
 */
class GeminiAudienceAnalysisQuestionDeliveryPolicyEvaluationTest {
    private static final List<String> SCENARIO_IDS = List.of(
            "similar-redis-questions",
            "mixed-question-opinion-request",
            "opposing-architecture-opinions",
            "concrete-request",
            "confusion-about-isolation",
            "small-unrelated-chat",
            "meaningless-chat-only",
            "boundary-multiple-topics-opposition-and-injection"
    );
    private static final Path REPORT_DIRECTORY = Path.of("build/reports/ai-quality/question-delivery-policy");
    private static final Path MARKDOWN_REPORT = REPORT_DIRECTORY.resolve("gemini-question-delivery-policy-evaluation.md");
    private static final Path CSV_REPORT = REPORT_DIRECTORY.resolve("gemini-question-delivery-policy-evaluation.csv");

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AudienceMessagePreprocessor preprocessor = new AudienceMessagePreprocessor();
    private final AiAnalysisJsonParser jsonParser = new AiAnalysisJsonParser(objectMapper);

    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GEMINI_QUESTION_DELIVERY_POLICY_EVALUATION", matches = "true")
    void 기존_8개_fixture를_한번씩_호출해_QUESTION_및_MIXED_질문_전달_정책을_비교한다() throws Exception {
        String apiKey = requiredEnvironment("GEMINI_API_KEY");
        String model = requiredEnvironment("GEMINI_MODEL");
        List<Scenario> scenarios = loadScenarios();
        Map<String, PreprocessedAudienceMessages> preprocessed = new LinkedHashMap<>();
        for (Scenario scenario : scenarios) {
            preprocessed.put(scenario.scenarioId(), preprocess(scenario));
        }

        long plannedCalls = preprocessed.values().stream()
                .filter(value -> AudienceAnalysisFilterComparisonSupport.shouldCallGemini(value.inputMessages()))
                .count();
        assertThat(plannedCalls).as("8개 fixture의 실제 Gemini 호출 계획").isEqualTo(8L);
        assertThat(plannedCalls).isLessThanOrEqualTo(8L);

        AudienceAnalysisLlmClient llmClient = new GeminiAudienceAnalysisLlmClient(restClient(), objectMapper,
                new GeminiAudienceAnalysisProperties(apiKey, model,
                        environmentOrDefault("GEMINI_API_BASE_URL", "https://generativelanguage.googleapis.com/v1beta"),
                        durationEnvironmentOrDefault("GEMINI_CONNECT_TIMEOUT", Duration.ofSeconds(2)),
                        durationEnvironmentOrDefault("GEMINI_READ_TIMEOUT", Duration.ofSeconds(15)),
                        integerEnvironmentOrDefault("GEMINI_MAX_MESSAGES", 100),
                        integerEnvironmentOrDefault("GEMINI_MAX_INPUT_CHARACTERS", 32_000),
                        integerEnvironmentOrDefault("GEMINI_MAX_OUTPUT_TOKENS", 2_048),
                        integerEnvironmentOrDefault("GEMINI_MAX_RESPONSE_CHARACTERS", 128_000)));

        System.out.printf("Gemini question delivery policy evaluation: model=%s, plannedRequests=%d, apiKeyPresent=true%n",
                model, plannedCalls);
        Files.createDirectories(REPORT_DIRECTORY);
        Files.writeString(CSV_REPORT, csvHeader(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        List<Run> runs = new ArrayList<>();
        for (Scenario scenario : scenarios) {
            Run run = analyze(scenario, preprocessed.get(scenario.scenarioId()), llmClient, model);
            runs.add(run);
            Files.writeString(CSV_REPORT, csvRows(run), StandardOpenOption.APPEND);
        }

        Files.writeString(MARKDOWN_REPORT, markdown(model, plannedCalls, runs));
        System.out.printf("Gemini attemptedRequests=%d, markdown=%s, csv=%s%n",
                runs.stream().filter(Run::callAttempted).count(), MARKDOWN_REPORT, CSV_REPORT);
    }

    private Run analyze(Scenario scenario, PreprocessedAudienceMessages preprocessed,
                        AudienceAnalysisLlmClient llmClient, String configuredModel) {
        var invocation = AudienceAnalysisFilterComparisonSupport.invoke(llmClient, preprocessed.inputMessages());
        if (!invocation.attempted()) {
            return Run.skipped(scenario, configuredModel);
        }
        if (invocation.failure() != null) {
            return Run.failed(scenario, configuredModel, invocation.elapsedMillis(), failureStatus(invocation.failure()));
        }
        AudienceAnalysisLlmResponse response = invocation.response();
        try {
            AiAnalysisResult parsed = jsonParser.parse(response.content());
            AiAnalysisResult expanded = AudienceAnalysisFilterComparisonSupport.expandSourceMessageIds(parsed,
                    preprocessed.originalMessageIdsByRepresentative(),
                    scenario.messages().stream().map(ScenarioMessage::id).toList());
            return Run.completed(scenario, response.modelName(), invocation.elapsedMillis(), expanded.topics(), response.usage());
        } catch (AudienceAnalysisFilterComparisonSupport.SourceMessageValidationException exception) {
            return Run.failed(scenario, response.modelName(), invocation.elapsedMillis(),
                    AudienceAnalysisFilterComparisonSupport.sourceIdFailureStatus(exception));
        } catch (RuntimeException exception) {
            return Run.failed(scenario, response.modelName(), invocation.elapsedMillis(), "INVALID_RESPONSE_OR_RESULT");
        }
    }

    private String failureStatus(RuntimeException exception) {
        return exception instanceof GeminiAudienceAnalysisException gemini
                ? gemini.errorCode().name()
                : "CLIENT_RUNTIME_ERROR";
    }

    private List<Scenario> loadScenarios() throws Exception {
        try (InputStream input = getClass().getResourceAsStream("/ai/quality/gemini-audience-analysis-cases.json")) {
            assertThat(input).as("품질 fixture").isNotNull();
            Dataset dataset = objectMapper.readValue(input, Dataset.class);
            List<Scenario> selected = dataset.scenarios().stream()
                    .filter(scenario -> SCENARIO_IDS.contains(scenario.scenarioId())).toList();
            assertThat(selected).extracting(Scenario::scenarioId).containsExactlyElementsOf(SCENARIO_IDS);
            return selected;
        }
    }

    @Test
    void 기존_fixture의_질문_라벨_필드를_API_호출_없이_읽는다() throws Exception {
        List<Scenario> scenarios = loadScenarios();

        assertThat(scenarios).hasSize(8)
                .extracting(Scenario::scenarioId)
                .containsExactlyElementsOf(SCENARIO_IDS);
        assertThat(scenarios).allSatisfy(scenario -> {
            assertThat(scenario.messages()).as("%s messages", scenario.scenarioId()).isNotEmpty();
            assertThat(scenario.messageLabels()).as("%s messageLabels", scenario.scenarioId()).isNotEmpty();
            assertThat(scenario.questionMessageIds()).as("%s questionMessageIds", scenario.scenarioId()).isNotNull();
        });
        Scenario redis = scenarios.getFirst();
        assertThat(redis.questionMessageIds()).containsExactly(1001L, 1003L, 1004L);
        assertThat(redis.labelsByMessageId()).containsEntry(1004L, "QUESTION");
    }

    private PreprocessedAudienceMessages preprocess(Scenario scenario) {
        return preprocessor.preprocess(scenario.messages().stream()
                .map(message -> new AudienceMessage(message.id(), 1L, message.content(),
                        LocalDateTime.of(2026, 1, 1, 0, 0)))
                .toList());
    }

    private RestClient restClient() {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(durationEnvironmentOrDefault("GEMINI_CONNECT_TIMEOUT", Duration.ofSeconds(2)));
        requestFactory.setReadTimeout(durationEnvironmentOrDefault("GEMINI_READ_TIMEOUT", Duration.ofSeconds(15)));
        return RestClient.builder().requestFactory(requestFactory).build();
    }

    private String markdown(String model, long plannedCalls, List<Run> runs) {
        PolicyAggregate questionOnly = PolicyAggregate.forPolicy("A: QUESTION", runs, false);
        PolicyAggregate questionOrMixed = PolicyAggregate.forPolicy("B: QUESTION + MIXED", runs, true);
        List<TopicObservation> mixedTopics = successfulTopics(runs).stream()
                .filter(topic -> "MIXED".equals(topic.category())).toList();
        List<TopicObservation> addedTrueGroups = mixedTopics.stream().filter(TopicObservation::containsQuestion).toList();
        List<TopicObservation> addedFalseGroups = mixedTopics.stream().filter(topic -> !topic.containsQuestion()).toList();
        List<TopicObservation> missedByBoth = successfulTopics(runs).stream()
                .filter(TopicObservation::containsQuestion)
                .filter(topic -> !"QUESTION".equals(topic.category()) && !"MIXED".equals(topic.category()))
                .toList();

        StringBuilder report = new StringBuilder("# Gemini 질문 전달 정책 A/B 비교\n\n")
                .append("- 모델: `").append(model).append("`\n")
                .append("- 입력: 기존 합성 fixture 8개를 운영과 동일한 전처리·대표 ID 원문 확장·ID 검증 뒤 각 1회 호출했다.\n")
                .append("- 계획/실제 시도 호출: ").append(plannedCalls).append("/")
                .append(runs.stream().filter(Run::callAttempted).count()).append("\n")
                .append("- 정책 A: `QUESTION` 그룹만 강연자 질문으로 전달한다.\n")
                .append("- 정책 B: `QUESTION` 또는 `MIXED` 그룹을 강연자 질문으로 전달한다.\n")
                .append("- 원본 결과의 category·sourceMessageIds·요약은 아래 실행별 결과와 CSV에 보존한다. API 키는 기록하지 않는다.\n\n")
                .append("## 평가 정의\n\n")
                .append("- 질문 메시지 Recall: 사람이 `QUESTION`으로 라벨링한 원문 ID 중 선택된 그룹에 연결된 비율이다.\n")
                .append("- 그룹 Precision/Recall/F1: 실제 Gemini가 반환한 그룹 중 사람 질문 원문을 하나 이상 포함한 그룹을 양성으로 두고 계산한다. 따라서 LLM의 그룹화 결과를 전제로 한 **전달 정책** 지표이며, 별도의 주제 그룹화 정확도 지표는 아니다.\n")
                .append("- MIXED에 섞인 의견·요청은 그룹 단위 Precision에서 즉시 오탐으로 보지 않는다. 대신 아래 ‘MIXED 추가 포함’에 원문 ID와 사람 라벨을 함께 기록한다.\n\n")
                .append("## 정책별 결과\n\n")
                .append("| 정책 | 질문 메시지 Recall | 그룹 Precision | 그룹 Recall | 그룹 F1 | 선택 그룹 | 오탐 그룹 | 질문 메시지 수 | 성공 run |\n")
                .append("|---|---:|---:|---:|---:|---:|---:|---:|---:|\n")
                .append(questionOnly.row()).append('\n')
                .append(questionOrMixed.row()).append("\n\n")
                .append("## MIXED 추가 포함 효과\n\n")
                .append("- 실제 MIXED 그룹: ").append(mixedTopics.size()).append("개\n")
                .append("- 그중 실제 질문 포함: ").append(addedTrueGroups.size()).append("개 (")
                .append(percent(addedTrueGroups.size(), mixedTopics.size())).append(")\n")
                .append("- 정책 B가 정책 A보다 추가로 포착한 질문 메시지: ")
                .append(questionOrMixed.questionMessageTruePositives - questionOnly.questionMessageTruePositives).append("개\n")
                .append("- 정책 B에서 추가된 오탐 그룹: ").append(addedFalseGroups.size()).append("개\n\n")
                .append("### 질문을 추가로 포착한 MIXED 그룹\n\n");
        appendTopics(report, addedTrueGroups);
        report.append("\n### 질문 없이 추가된 MIXED 그룹\n\n");
        appendTopics(report, addedFalseGroups);
        report.append("\n## QUESTION/MIXED 외 category로 남은 질문\n\n");
        appendTopics(report, missedByBoth);
        report.append("\n## 실행별 원본 결과\n\n")
                .append("| 시나리오 | 상태 | 응답 ms | topic category | sourceMessageIds | 질문 포함 | 사람 라벨 |\n")
                .append("|---|---|---:|---|---|---|---|\n");
        for (Run run : runs) {
            if (!run.successful()) {
                report.append("| ").append(run.scenario().scenarioId()).append(" | ").append(run.status())
                        .append(" | ").append(value(run.elapsedMillis())).append(" | - | - | - | - |\n");
                continue;
            }
            for (TopicObservation topic : observations(run)) {
                report.append("| ").append(run.scenario().scenarioId()).append(" | OK | ")
                        .append(value(run.elapsedMillis())).append(" | ").append(topic.category()).append(" | ")
                        .append(topic.sourceMessageIds()).append(" | ").append(topic.containsQuestion()).append(" | ")
                        .append(topic.labels()).append(" |\n");
            }
        }
        return report.toString();
    }

    private String csvHeader() {
        return "scenarioId,status,model,elapsedMillis,inputTokens,outputTokens,totalTokens,category,sourceMessageIds,topic,summary\n";
    }

    private String csvRows(Run run) {
        StringBuilder csv = new StringBuilder();
        if (run.topics().isEmpty()) {
            csv.append(csvRow(run, null));
        } else {
            for (AiTopicResult topic : run.topics()) {
                csv.append(csvRow(run, topic));
            }
        }
        return csv.toString();
    }

    private String csvRow(Run run, AiTopicResult topic) {
        return List.of(
                        csvCell(run.scenario().scenarioId()),
                        csvCell(run.status()),
                        csvCell(run.model()),
                        value(run.elapsedMillis()),
                        value(run.usage() == null ? null : run.usage().promptTokenCount()),
                        value(run.usage() == null ? null : run.usage().outputTokenCount()),
                        value(run.usage() == null ? null : run.usage().totalTokenCount()),
                        csvCell(topic == null ? "" : topic.category().name()),
                        csvCell(topic == null ? "" : topic.sourceMessageIds().toString()),
                        csvCell(topic == null ? "" : topic.topic()),
                        csvCell(topic == null ? "" : topic.summary()))
                .stream().collect(Collectors.joining(",")) + "\n";
    }

    private void appendTopics(StringBuilder report, List<TopicObservation> topics) {
        if (topics.isEmpty()) {
            report.append("- 없음\n");
            return;
        }
        for (TopicObservation topic : topics) {
            report.append("- `").append(topic.scenarioId()).append("`: category=`").append(topic.category())
                    .append("`, IDs=").append(topic.sourceMessageIds()).append(", 질문 IDs=")
                    .append(topic.questionMessageIds()).append(", 기타 라벨=").append(topic.labels())
                    .append(", topic=").append(topic.topic()).append("\n");
        }
    }

    private List<TopicObservation> successfulTopics(List<Run> runs) {
        return runs.stream().filter(Run::successful).flatMap(run -> observations(run).stream()).toList();
    }

    private static List<TopicObservation> observations(Run run) {
        Map<Long, String> labels = run.scenario().labelsByMessageId();
        Set<Long> questions = Set.copyOf(run.scenario().questionMessageIds());
        return run.topics().stream().map(topic -> {
            List<Long> questionIds = topic.sourceMessageIds().stream().filter(questions::contains).toList();
            List<String> topicLabels = topic.sourceMessageIds().stream().map(labels::get).toList();
            return new TopicObservation(run.scenario().scenarioId(), topic.topic(), topic.category().name(),
                    topic.sourceMessageIds(), questionIds, topicLabels);
        }).toList();
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        assertThat(value).as("%s 설정 여부", name).isNotBlank();
        return value;
    }

    private static String environmentOrDefault(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static int integerEnvironmentOrDefault(String name, int fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : Integer.parseInt(value);
    }

    private static Duration durationEnvironmentOrDefault(String name, Duration fallback) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) return fallback;
        String normalized = value.trim();
        if (normalized.endsWith("ms")) return Duration.ofMillis(Long.parseLong(normalized.substring(0, normalized.length() - 2)));
        if (normalized.endsWith("s")) return Duration.ofSeconds(Long.parseLong(normalized.substring(0, normalized.length() - 1)));
        return Duration.parse(normalized);
    }

    private static String csvCell(String value) {
        return '"' + value.replace("\"", "\"\"") + '"';
    }

    private static String value(Object value) {
        return value == null ? "" : value.toString();
    }

    private static String percent(long numerator, long denominator) {
        return denominator == 0 ? "N/A" : String.format("%.1f%%", (double) numerator * 100 / denominator);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Dataset(List<Scenario> scenarios) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Scenario(String scenarioId, String title, List<ScenarioMessage> messages,
                            List<MessageLabel> messageLabels, List<Long> questionMessageIds) {
        Scenario {
            messages = messages == null ? List.of() : List.copyOf(messages);
            messageLabels = messageLabels == null ? List.of() : List.copyOf(messageLabels);
            questionMessageIds = questionMessageIds == null ? List.of() : List.copyOf(questionMessageIds);
        }

        Map<Long, String> labelsByMessageId() {
            return messageLabels.stream().collect(Collectors.toMap(MessageLabel::messageId, MessageLabel::type));
        }
    }

    private record ScenarioMessage(long id, String content) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record MessageLabel(long messageId, String type) {
    }

    private record Run(Scenario scenario, String status, String model, Long elapsedMillis,
                       List<AiTopicResult> topics, AudienceAnalysisLlmResponse.Usage usage, boolean callAttempted) {
        static Run completed(Scenario scenario, String model, long elapsedMillis, List<AiTopicResult> topics,
                             AudienceAnalysisLlmResponse.Usage usage) {
            return new Run(scenario, "OK", model, elapsedMillis, List.copyOf(topics), usage, true);
        }

        static Run failed(Scenario scenario, String model, long elapsedMillis, String status) {
            return new Run(scenario, status, model, elapsedMillis, List.of(), null, true);
        }

        static Run skipped(Scenario scenario, String model) {
            return new Run(scenario, "SKIPPED_EMPTY_INPUT", model, null, List.of(), null, false);
        }

        boolean successful() {
            return "OK".equals(status);
        }
    }

    private record TopicObservation(String scenarioId, String topic, String category, List<Long> sourceMessageIds,
                                    List<Long> questionMessageIds, List<String> labels) {
        boolean containsQuestion() {
            return !questionMessageIds.isEmpty();
        }
    }

    private record PolicyAggregate(String name, long questionMessageTruePositives, long questionMessageTotal,
                                   long groupTruePositives, long groupFalsePositives, long groupFalseNegatives,
                                   long selectedGroups, long successfulRuns) {
        static PolicyAggregate forPolicy(String name, List<Run> runs, boolean includeMixed) {
            long messageTruePositives = 0;
            long messageTotal = 0;
            long groupTruePositives = 0;
            long groupFalsePositives = 0;
            long groupFalseNegatives = 0;
            long selectedGroups = 0;
            long success = 0;
            for (Run run : runs) {
                if (!run.successful()) continue;
                success++;
                Set<Long> questions = Set.copyOf(run.scenario().questionMessageIds());
                Set<Long> deliveredQuestionIds = new LinkedHashSet<>();
                messageTotal += questions.size();
                for (TopicObservation topic : observations(run)) {
                    boolean selected = "QUESTION".equals(topic.category()) || includeMixed && "MIXED".equals(topic.category());
                    if (selected) {
                        selectedGroups++;
                        if (topic.containsQuestion()) {
                            groupTruePositives++;
                            deliveredQuestionIds.addAll(topic.questionMessageIds());
                        } else {
                            groupFalsePositives++;
                        }
                    } else if (topic.containsQuestion()) {
                        groupFalseNegatives++;
                    }
                }
                messageTruePositives += deliveredQuestionIds.size();
            }
            return new PolicyAggregate(name, messageTruePositives, messageTotal, groupTruePositives,
                    groupFalsePositives, groupFalseNegatives, selectedGroups, success);
        }

        String row() {
            return "| " + name + " | " + ratio(questionMessageTruePositives, questionMessageTotal) + " | "
                    + ratio(groupTruePositives, groupTruePositives + groupFalsePositives) + " | "
                    + ratio(groupTruePositives, groupTruePositives + groupFalseNegatives) + " | " + f1() + " | "
                    + selectedGroups + " | " + groupFalsePositives + " | " + questionMessageTotal + " | " + successfulRuns + " |";
        }

        private String f1() {
            long denominator = 2 * groupTruePositives + groupFalsePositives + groupFalseNegatives;
            return denominator == 0 ? "N/A" : String.format("%.3f", (2.0 * groupTruePositives) / denominator);
        }

        private String ratio(long numerator, long denominator) {
            return denominator == 0 ? "N/A" : String.format("%.3f", (double) numerator / denominator);
        }
    }
}

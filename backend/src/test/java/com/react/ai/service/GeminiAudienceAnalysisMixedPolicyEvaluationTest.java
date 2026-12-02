package com.react.ai.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.react.ai.config.GeminiAudienceAnalysisProperties;
import com.react.ai.dto.AiAnalysisResult;
import com.react.ai.dto.AiTopicResult;
import com.react.ai.dto.AudienceAnalysisLlmResponse;
import com.react.ai.dto.AudienceMessage;
import com.react.ai.dto.PreprocessedAudienceMessages;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Opt-in Gemini evaluation for the separate MIXED-category policy expectations.
 * Existing eight-fixture reports are never read, modified, or overwritten.
 */
class GeminiAudienceAnalysisMixedPolicyEvaluationTest {
    private static final List<String> LEGACY_SCENARIO_IDS = List.of(
            "similar-redis-questions",
            "mixed-question-opinion-request",
            "opposing-architecture-opinions",
            "concrete-request",
            "confusion-about-isolation",
            "small-unrelated-chat",
            "meaningless-chat-only",
            "boundary-multiple-topics-opposition-and-injection"
    );
    private static final Path REPORT_ROOT = Path.of("build/reports/ai-quality/mixed-category-policy");
    private static final String LEGACY_FIXTURE = "/ai/quality/gemini-audience-analysis-cases.json";
    private static final String LEGACY_EXPECTATIONS = "/ai/quality/gemini-audience-analysis-mixed-policy-expectations.json";
    private static final String EXTENSION_FIXTURE = "/ai/quality/gemini-audience-analysis-mixed-policy-extension-cases.json";
    private static final String EXTENSION_EXPECTATIONS = "/ai/quality/gemini-audience-analysis-mixed-policy-extension-expectations.json";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AudienceMessagePreprocessor preprocessor = new AudienceMessagePreprocessor();
    private final AudienceAnalysisConfirmationRequiredEvaluator confirmationEvaluator =
            new AudienceAnalysisConfirmationRequiredEvaluator();
    private final AudienceAnalysisMixedPolicyExpectationEvaluator expectationEvaluator =
            new AudienceAnalysisMixedPolicyExpectationEvaluator();

    @Test
    void 실제_API_호출_없이_fixture와_새_정책_기대값을_로딩한다() throws Exception {
        List<Scenario> scenarios = loadScenarios(LEGACY_FIXTURE, LEGACY_SCENARIO_IDS);
        Map<String, Map<String, Set<String>>> expectations = loadPolicyExpectations(LEGACY_EXPECTATIONS);

        assertThat(scenarios).hasSize(LEGACY_SCENARIO_IDS.size());
        assertThat(scenarios).allSatisfy(scenario ->
                assertThat(scenario.messageLabels()).allSatisfy(label -> {
                    assertThat(label.messageId()).isPositive();
                    assertThat(label.type()).isNotBlank();
                }));
        assertThat(expectations).isNotEmpty();
    }

    @Test
    void 실제_API_호출_없이_MIXED_정책_확장_fixture와_기대값을_로딩한다() throws Exception {
        List<Scenario> scenarios = loadScenarios(EXTENSION_FIXTURE, null);
        Map<String, Map<String, Set<String>>> expectations = loadPolicyExpectations(EXTENSION_EXPECTATIONS);

        assertThat(scenarios).hasSizeBetween(5, 10);
        assertThat(scenarios).allSatisfy(scenario -> {
            assertThat(scenario.messageLabels()).as("%s messageLabels", scenario.scenarioId()).isNotEmpty();
            assertThat(scenario.expectedClusters()).as("%s expectedClusters", scenario.scenarioId()).isNotEmpty();
            assertThat(scenario.messageLabels()).allSatisfy(label -> {
                assertThat(label.messageId()).isPositive();
                assertThat(label.type()).isIn("QUESTION", "REQUEST", "OPINION", "CONFUSION");
            });
            assertThat(expectations).containsKey(scenario.scenarioId());
        });
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GEMINI_MIXED_POLICY_EVALUATION_TEST", matches = "true")
    void 기존_8개_fixture를_새_MIXED_정책으로_한번씩_평가하고_별도_보고서를_생성한다() throws Exception {
        runEvaluation(LEGACY_FIXTURE, LEGACY_EXPECTATIONS, LEGACY_SCENARIO_IDS, REPORT_ROOT,
                "기존 8개 fixture");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GEMINI_MIXED_POLICY_EXTENSION_EVALUATION_TEST", matches = "true")
    void MIXED_정책_확장_fixture를_시나리오당_한번씩_평가하고_별도_보고서를_생성한다() throws Exception {
        runEvaluation(EXTENSION_FIXTURE, EXTENSION_EXPECTATIONS, null, REPORT_ROOT.resolve("extension"),
                "MIXED 정책 확장 fixture");
    }

    private void runEvaluation(String fixturePath, String expectationsPath, List<String> scenarioIds,
                               Path reportRoot, String fixtureDescription) throws Exception {
        GeminiAudienceAnalysisProperties geminiProperties = geminiProperties();
        assertThat(geminiProperties.apiKey()).as("GEMINI_API_KEY 설정 여부").isNotBlank();
        assertThat(geminiProperties.model()).as("GEMINI_MODEL 설정 여부").isNotBlank();
        AudienceAnalysisLlmClient llmClient = geminiClient(geminiProperties);
        AiAnalysisJsonParser jsonParser = new AiAnalysisJsonParser(objectMapper);

        List<Scenario> scenarios = loadScenarios(fixturePath, scenarioIds);
        Map<String, Map<String, Set<String>>> expectedCategories = loadPolicyExpectations(expectationsPath);
        Path runDirectory = reportRoot.resolve(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                .withZone(java.time.ZoneOffset.UTC).format(Instant.now()));
        Files.createDirectories(runDirectory);
        Path csv = runDirectory.resolve("gemini-audience-mixed-policy-evaluation.csv");
        Files.writeString(csv, csvHeader());
        List<RunResult> results = new ArrayList<>();
        for (Scenario scenario : scenarios) {
            RunResult result;
            try {
                result = evaluate(scenario, expectedCategories.getOrDefault(scenario.scenarioId(), Map.of()),
                        llmClient, jsonParser);
            } catch (RuntimeException exception) {
                result = RunResult.failed(scenario.scenarioId(), 0L, exception.getClass().getSimpleName());
            }
            results.add(result);
            Files.writeString(csv, csvRow(result), java.nio.file.StandardOpenOption.APPEND);
        }

        Path markdown = runDirectory.resolve("gemini-audience-mixed-policy-evaluation.md");
        Files.writeString(markdown, markdown(results, fixtureDescription));

        System.out.printf("model=%s%n", geminiProperties.model());
        System.out.printf("planned Gemini requests=%d, actual attempted=%d%n", scenarios.size(),
                results.stream().filter(RunResult::callAttempted).count());
        System.out.println("Mixed policy Markdown report=" + markdown);
        System.out.println("Mixed policy CSV report=" + csv);
    }

    private RunResult evaluate(Scenario scenario, Map<String, Set<String>> expectedCategories,
                               AudienceAnalysisLlmClient llmClient, AiAnalysisJsonParser jsonParser) {
        PreprocessedAudienceMessages preprocessed = preprocess(scenario);
        if (!AudienceAnalysisFilterComparisonSupport.shouldCallGemini(preprocessed.inputMessages())) {
            return RunResult.skipped(scenario.scenarioId());
        }

        AudienceAnalysisFilterComparisonSupport.Invocation invocation =
                AudienceAnalysisFilterComparisonSupport.invoke(llmClient, preprocessed.inputMessages());
        if (invocation.failure() != null) {
            return RunResult.failed(scenario.scenarioId(), invocation.elapsedMillis(),
                    invocation.failure().getClass().getSimpleName());
        }
        try {
            AudienceAnalysisLlmResponse response = invocation.response();
            AiAnalysisResult parsed = jsonParser.parse(response.content());
            AiAnalysisResult expanded = AudienceAnalysisFilterComparisonSupport.expandSourceMessageIds(parsed,
                    preprocessed.originalMessageIdsByRepresentative(),
                    scenario.messages().stream().map(ScenarioMessage::id).toList());
            List<AudienceAnalysisQuestionTypeEvaluator.ActualTopic> topics = expanded.topics().stream()
                    .map(topic -> new AudienceAnalysisQuestionTypeEvaluator.ActualTopic(
                            topic.category().name(), topic.sourceMessageIds()))
                    .toList();
            Map<Long, String> labels = scenario.messageLabels().stream()
                    .collect(Collectors.toMap(MessageLabel::messageId, MessageLabel::type));
            var confirmation = confirmationEvaluator.evaluate(labels, topics);
            List<AudienceAnalysisConfirmationRequiredEvaluator.CategoryPolicyViolation> policyViolations =
                    confirmationEvaluator.validateCategoryPolicy(labels, topics);
            var expectationEvaluation = expectationEvaluator.evaluate(
                    scenario.expectedClusters().stream()
                            .map(cluster -> new AudienceAnalysisMixedPolicyExpectationEvaluator.ExpectedGroup(
                                    cluster.clusterId(), cluster.messageIds()))
                            .toList(),
                    expectedCategories,
                    topics
            );
            return RunResult.success(scenario.scenarioId(), response.modelName(), invocation.elapsedMillis(), confirmation,
                    policyViolations, expectationEvaluation, expanded.topics());
        } catch (RuntimeException exception) {
            return RunResult.failed(scenario.scenarioId(), invocation.elapsedMillis(),
                    exception.getClass().getSimpleName());
        }
    }

    private List<Scenario> loadScenarios(String fixturePath, List<String> scenarioIds) throws Exception {
        Dataset dataset = read(fixturePath, Dataset.class);
        List<Scenario> selected = scenarioIds == null ? dataset.scenarios() : dataset.scenarios().stream()
                .filter(scenario -> scenarioIds.contains(scenario.scenarioId())).toList();
        if (scenarioIds != null) {
            assertThat(selected).extracting(Scenario::scenarioId).containsExactlyElementsOf(scenarioIds);
        }
        return selected;
    }

    private Map<String, Map<String, Set<String>>> loadPolicyExpectations(String expectationsPath) throws Exception {
        Expectations expectations = read(expectationsPath, Expectations.class);
        return expectations.expectations().stream().collect(Collectors.groupingBy(Expectation::scenarioId,
                Collectors.toMap(Expectation::clusterId, expectation -> Set.copyOf(expectation.allowedCategories()))));
    }

    private PreprocessedAudienceMessages preprocess(Scenario scenario) {
        List<AudienceMessage> messages = scenario.messages().stream()
                .map(message -> new AudienceMessage(message.id(), 1L, message.content(),
                        LocalDateTime.of(2026, 1, 1, 0, 0)))
                .toList();
        return preprocessor.preprocess(messages);
    }

    private String markdown(List<RunResult> results, String fixtureDescription) {
        StringBuilder report = new StringBuilder("# Gemini MIXED 분류 정책 재평가\n\n")
                .append("- ").append(fixtureDescription).append("를 시나리오당 1회 호출했다. 기존 질문 전달·품질 보고서는 수정하지 않는다.\n")
                .append("- 확인 필요 메시지는 사람이 QUESTION 또는 REQUEST로 라벨링한 메시지다. 선택 category는 QUESTION, REQUEST, MIXED다.\n")
                .append("- 라벨 없는 sourceMessageId는 정책 위반으로 기록한다. 요약 충실도는 사람이 별도로 검토한다.\n\n")
                .append("- 기대 category는 메시지 ID 구성이 정확히 일치한 그룹에만 평가한다. 그룹 누락·분리·병합은 별도 항목이다.\n\n")
                .append("| 시나리오 | 상태 | 모델 | 응답 ms | 확인 필요 Recall | 그룹 Precision | MIXED 정책 위반 | 기대 그룹 누락 | 그룹 구성 오류 | 기대 category 위반 |\n")
                .append("|---|---|---|---:|---:|---:|---:|---:|---:|---:|\n");
        for (RunResult result : results) {
            report.append("| ").append(result.scenarioId()).append(" | ").append(result.status()).append(" | ")
                    .append(value(result.model())).append(" | ").append(value(result.elapsedMillis())).append(" | ")
                    .append(score(result.confirmationRecall())).append(" | ").append(score(result.groupPrecision()))
                    .append(" | ").append(result.policyViolationCount()).append(" | ")
                    .append(result.missingExpectedGroups().size()).append(" | ")
                    .append(result.groupingIssues().size()).append(" | ")
                    .append(result.expectationViolations().size()).append(" |\n");
        }
        report.append("\n## 실행별 category·원본 ID\n\n");
        for (RunResult result : results) {
            for (TopicOutput topic : result.topics()) {
                report.append("- ").append(result.scenarioId()).append(": category=`").append(topic.category())
                        .append("`, sourceMessageIds=").append(topic.sourceMessageIds()).append(", topic=`")
                        .append(topic.topic()).append("`\n");
            }
            for (String violation : result.expectationViolations()) {
                report.append("- ").append(result.scenarioId()).append(": expected-category violation: ")
                        .append(violation).append("\n");
            }
            for (var missing : result.missingExpectedGroups()) {
                report.append("- ").append(result.scenarioId()).append(": missing expected group: `")
                        .append(missing.clusterId()).append("`, messageIds=").append(missing.expectedMessageIds())
                        .append("\n");
            }
            for (var issue : result.groupingIssues()) {
                report.append("- ").append(result.scenarioId()).append(": group ").append(issue.type())
                        .append(": `").append(issue.clusterId()).append("`, expected=")
                        .append(issue.expectedMessageIds()).append(", covered=").append(issue.coveredMessageIds())
                        .append(", actualTopicIndexes=").append(issue.actualTopicIndexes()).append("\n");
            }
        }
        return report.toString();
    }

    private String csvHeader() {
        return "scenarioId,status,model,elapsedMillis,confirmationRecall,groupPrecision,policyViolationCount,missingExpectedGroupCount,groupingIssueCount,expectationViolationCount,topics\n";
    }

    private String csvRow(RunResult result) {
        return cell(result.scenarioId()) + ',' + cell(result.status()) + ','
                + cell(value(result.model())) + ',' + cell(value(result.elapsedMillis())) + ','
                + cell(score(result.confirmationRecall())) + ',' + cell(score(result.groupPrecision()))
                + ',' + result.policyViolationCount() + ',' + result.missingExpectedGroups().size()
                + ',' + result.groupingIssues().size() + ',' + result.expectationViolations().size() + ','
                + cell(result.topics().toString()) + '\n';
    }

    private <T> T read(String path, Class<T> type) throws Exception {
        try (InputStream input = getClass().getResourceAsStream(path)) {
            assertThat(input).as("평가 resource: %s", path).isNotNull();
            return objectMapper.readValue(input, type);
        }
    }

    private String score(Double value) {
        return value == null || value.isNaN() ? "N/A" : String.format("%.3f", value);
    }

    private String value(Object value) {
        return value == null ? "" : value.toString();
    }

    private String cell(String value) {
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    private GeminiAudienceAnalysisProperties geminiProperties() {
        return new GeminiAudienceAnalysisProperties(
                environment("GEMINI_API_KEY", ""),
                environment("GEMINI_MODEL", ""),
                environment("GEMINI_API_BASE_URL", "https://generativelanguage.googleapis.com/v1beta"),
                duration("GEMINI_CONNECT_TIMEOUT", "2s"),
                duration("GEMINI_READ_TIMEOUT", "15s"),
                integer("GEMINI_MAX_MESSAGES", 100),
                integer("GEMINI_MAX_INPUT_CHARACTERS", 32_000),
                integer("GEMINI_MAX_OUTPUT_TOKENS", 2_048),
                integer("GEMINI_MAX_RESPONSE_CHARACTERS", 128_000)
        );
    }

    private AudienceAnalysisLlmClient geminiClient(GeminiAudienceAnalysisProperties properties) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(properties.connectTimeout());
        requestFactory.setReadTimeout(properties.readTimeout());
        return new GeminiAudienceAnalysisLlmClient(
                RestClient.builder().requestFactory(requestFactory).build(), objectMapper, properties);
    }

    private String environment(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value;
    }

    private java.time.Duration duration(String name, String defaultValue) {
        return DurationStyle.detectAndParse(environment(name, defaultValue));
    }

    private int integer(String name, int defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : Integer.parseInt(value);
    }

    private record RunResult(String scenarioId, String status, String model, Long elapsedMillis,
                             Double confirmationRecall, Double groupPrecision, int policyViolationCount,
                             List<String> expectationViolations,
                             List<AudienceAnalysisMixedPolicyExpectationEvaluator.MissingExpectedGroup> missingExpectedGroups,
                             List<AudienceAnalysisMixedPolicyExpectationEvaluator.GroupCompositionIssue> groupingIssues,
                             List<TopicOutput> topics, boolean callAttempted) {
        static RunResult success(String scenarioId, String model, long elapsedMillis,
                                 AudienceAnalysisConfirmationRequiredEvaluator.ConfirmationRequiredEvaluation evaluation,
                                 List<AudienceAnalysisConfirmationRequiredEvaluator.CategoryPolicyViolation> policyViolations,
                                 AudienceAnalysisMixedPolicyExpectationEvaluator.ExpectationEvaluation expectationEvaluation,
                                 List<AiTopicResult> topics) {
            return new RunResult(scenarioId, "OK", model, elapsedMillis, evaluation.recall(), evaluation.groupPrecision(),
                    policyViolations.size(), expectationEvaluation.categoryViolations().stream()
                    .map(violation -> violation.clusterId() + ": expected=" + violation.allowedCategories()
                            + ", actual=" + violation.actualCategory()).toList(),
                    expectationEvaluation.missingGroups(), expectationEvaluation.groupingIssues(),
                    topics.stream().map(topic -> new TopicOutput(topic.topic(), topic.category().name(), topic.sourceMessageIds())).toList(), true);
        }

        static RunResult failed(String scenarioId, long elapsedMillis, String status) {
            return new RunResult(scenarioId, status, null, elapsedMillis, null, null, 0, List.of(), List.of(), List.of(), List.of(), true);
        }

        static RunResult skipped(String scenarioId) {
            return new RunResult(scenarioId, "SKIPPED_EMPTY_INPUT", null, null, null, null, 0, List.of(), List.of(), List.of(), List.of(), false);
        }
    }

    private record TopicOutput(String topic, String category, List<Long> sourceMessageIds) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Dataset(List<Scenario> scenarios) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Scenario(String scenarioId, List<ScenarioMessage> messages, List<MessageLabel> messageLabels,
                            List<ExpectedCluster> expectedClusters) {
        Scenario {
            messageLabels = messageLabels == null ? List.of() : List.copyOf(messageLabels);
            expectedClusters = expectedClusters == null ? List.of() : List.copyOf(expectedClusters);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ScenarioMessage(long id, String content) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record MessageLabel(long messageId, String type, String note) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ExpectedCluster(String clusterId, List<Long> messageIds) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Expectations(List<Expectation> expectations) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Expectation(String scenarioId, String clusterId, List<String> allowedCategories) {
    }
}

package com.react.ai.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class AudienceAnalysisMixedPolicyFixtureTest {
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AudienceAnalysisConfirmationRequiredEvaluator evaluator =
            new AudienceAnalysisConfirmationRequiredEvaluator();

    @Test
    void 기존_fixture를_변경하지_않고_새_MIXED_정책_기대값을_별도로_검증한다() throws Exception {
        verifyPolicyExpectations(
                "/ai/quality/gemini-audience-analysis-cases.json",
                "/ai/quality/gemini-audience-analysis-mixed-policy-expectations.json",
                9
        );
    }

    @Test
    void 기존_fixture와_분리된_MIXED_정책_확장_시나리오를_검증한다() throws Exception {
        verifyPolicyExpectations(
                "/ai/quality/gemini-audience-analysis-mixed-policy-extension-cases.json",
                "/ai/quality/gemini-audience-analysis-mixed-policy-extension-expectations.json",
                8
        );
    }

    private void verifyPolicyExpectations(String fixturePath, String expectationsPath, int expectedCount) throws Exception {
        Dataset fixture = read(fixturePath, Dataset.class);
        Expectations expectations = read(expectationsPath, Expectations.class);
        Map<String, Scenario> scenarios = fixture.scenarios().stream()
                .collect(Collectors.toMap(Scenario::scenarioId, Function.identity()));

        assertThat(expectations.expectations()).hasSize(expectedCount);
        for (Expectation expectation : expectations.expectations()) {
            Scenario scenario = scenarios.get(expectation.scenarioId());
            assertThat(scenario).as("scenario=%s", expectation.scenarioId()).isNotNull();
            Cluster cluster = scenario.expectedClusters().stream()
                    .filter(item -> item.clusterId().equals(expectation.clusterId()))
                    .findFirst()
                    .orElse(null);
            assertThat(cluster).as("scenario=%s, cluster=%s", expectation.scenarioId(), expectation.clusterId())
                    .isNotNull();

            Map<Long, String> labels = scenario.messageLabels().stream()
                    .collect(Collectors.toMap(MessageLabel::messageId, MessageLabel::type));
            assertThat(expectation.allowedCategories())
                    .as("scenario=%s, cluster=%s의 새 정책 기대 category", expectation.scenarioId(), expectation.clusterId())
                    .isNotEmpty();
            for (String allowedCategory : expectation.allowedCategories()) {
                var topic = new AudienceAnalysisQuestionTypeEvaluator.ActualTopic(allowedCategory, cluster.messageIds());
                assertThat(evaluator.validateCategoryPolicy(labels, List.of(topic)))
                        .as("scenario=%s, cluster=%s, category=%s", expectation.scenarioId(), expectation.clusterId(), allowedCategory)
                        .isEmpty();
            }
        }
    }

    private <T> T read(String path, Class<T> type) throws Exception {
        try (var input = getClass().getResourceAsStream(path)) {
            assertThat(input).isNotNull();
            return objectMapper.readValue(input, type);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Dataset(List<Scenario> scenarios) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Scenario(String scenarioId, List<MessageLabel> messageLabels, List<Cluster> expectedClusters) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record MessageLabel(long messageId, String type) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Cluster(String clusterId, List<Long> messageIds) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Expectations(List<Expectation> expectations) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Expectation(String scenarioId, String clusterId, List<String> allowedCategories) {
    }
}

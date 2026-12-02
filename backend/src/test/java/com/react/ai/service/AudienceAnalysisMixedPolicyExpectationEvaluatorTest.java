package com.react.ai.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class AudienceAnalysisMixedPolicyExpectationEvaluatorTest {
    private final AudienceAnalysisMixedPolicyExpectationEvaluator evaluator =
            new AudienceAnalysisMixedPolicyExpectationEvaluator();

    @Test
    void 정확히_일치하는_그룹에서만_category_기대값을_검증한다() {
        var result = evaluate(List.of(topic("REQUEST", 1L, 2L)));

        assertThat(result.missingGroups()).isEmpty();
        assertThat(result.groupingIssues()).isEmpty();
        assertThat(result.categoryViolations()).singleElement().satisfies(violation -> {
            assertThat(violation.clusterId()).isEqualTo("cache");
            assertThat(violation.allowedCategories()).containsExactly("MIXED");
            assertThat(violation.actualCategory()).isEqualTo("REQUEST");
        });
    }

    @Test
    void 기대_그룹이_전혀_생성되지_않으면_누락으로_기록하고_category_위반으로_간주하지_않는다() {
        var result = evaluate(List.of(topic("REQUEST", 99L)));

        assertThat(result.missingGroups()).singleElement().satisfies(missing ->
                assertThat(missing.expectedMessageIds()).containsExactlyInAnyOrder(1L, 2L));
        assertThat(result.groupingIssues()).isEmpty();
        assertThat(result.categoryViolations()).isEmpty();
    }

    @Test
    void 일부만_겹치는_그룹은_구성_오류로_기록하고_category_오류와_분리한다() {
        var result = evaluate(List.of(topic("REQUEST", 1L)));

        assertThat(result.missingGroups()).isEmpty();
        assertThat(result.groupingIssues()).singleElement().satisfies(issue -> {
            assertThat(issue.type()).isEqualTo("PARTIAL");
            assertThat(issue.coveredMessageIds()).containsExactly(1L);
        });
        assertThat(result.categoryViolations()).isEmpty();
    }

    @Test
    void 기대_그룹이_여러_실제_그룹으로_분리되면_split으로_기록한다() {
        var result = evaluate(List.of(topic("QUESTION", 1L), topic("REQUEST", 2L)));

        assertThat(result.groupingIssues()).singleElement().satisfies(issue -> {
            assertThat(issue.type()).isEqualTo("SPLIT");
            assertThat(issue.actualTopicIndexes()).containsExactly(0, 1);
        });
        assertThat(result.categoryViolations()).isEmpty();
    }

    @Test
    void 기대_그룹에_추가_메시지를_합치면_merged로_기록하고_category_오류와_분리한다() {
        var result = evaluate(List.of(topic("REQUEST", 1L, 2L, 3L)));

        assertThat(result.groupingIssues()).singleElement().satisfies(issue -> {
            assertThat(issue.type()).isEqualTo("MERGED");
            assertThat(issue.actualTopicMessageIds()).containsExactlyInAnyOrder(1L, 2L, 3L);
        });
        assertThat(result.categoryViolations()).isEmpty();
    }

    private AudienceAnalysisMixedPolicyExpectationEvaluator.ExpectationEvaluation evaluate(
            List<AudienceAnalysisQuestionTypeEvaluator.ActualTopic> topics
    ) {
        return evaluator.evaluate(
                List.of(new AudienceAnalysisMixedPolicyExpectationEvaluator.ExpectedGroup("cache", List.of(1L, 2L))),
                Map.of("cache", Set.of("MIXED")),
                topics
        );
    }

    private AudienceAnalysisQuestionTypeEvaluator.ActualTopic topic(String category, Long... ids) {
        return new AudienceAnalysisQuestionTypeEvaluator.ActualTopic(category, List.of(ids));
    }
}

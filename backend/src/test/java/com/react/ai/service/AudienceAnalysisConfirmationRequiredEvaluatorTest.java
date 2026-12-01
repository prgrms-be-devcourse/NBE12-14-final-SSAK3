package com.react.ai.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AudienceAnalysisConfirmationRequiredEvaluatorTest {
    private final AudienceAnalysisConfirmationRequiredEvaluator evaluator =
            new AudienceAnalysisConfirmationRequiredEvaluator();

    @Test
    void 확인_필요_포착률은_QUESTION_REQUEST_MIXED_그룹만_포함한다() {
        var evaluation = evaluator.evaluate(Map.of(
                1L, "QUESTION", 2L, "REQUEST", 3L, "OPINION", 4L, "CONFUSION"), List.of(
                topic("MIXED", 1L, 3L),
                topic("REQUEST", 2L),
                topic("OPINION", 4L),
                topic("MIXED", 4L)));

        assertThat(evaluation.recall()).isEqualTo(1.0);
        assertThat(evaluation.groupPrecision()).isEqualTo(2.0 / 3.0);
        assertThat(evaluation.missingActionRequiredMessageIds()).isEmpty();
    }

    @Test
    void 확인_필요_라벨이_없어도_선택된_그룹의_오탐은_precision에_반영한다() {
        var selectedFalsePositive = evaluator.evaluate(Map.of(1L, "OPINION", 2L, "CONFUSION"),
                List.of(topic("MIXED", 1L, 2L)));
        var noSelectedGroup = evaluator.evaluate(Map.of(1L, "OPINION", 2L, "CONFUSION"),
                List.of(topic("OPINION", 1L, 2L)));

        assertThat(selectedFalsePositive.recall()).isNaN();
        assertThat(selectedFalsePositive.groupPrecision()).isZero();
        assertThat(noSelectedGroup.recall()).isNaN();
        assertThat(noSelectedGroup.groupPrecision()).isNaN();
    }

    @Test
    void QUESTION_또는_REQUEST가_포함된_복합_그룹은_MIXED만_허용한다() {
        Map<Long, String> labels = Map.of(
                1L, "QUESTION", 2L, "REQUEST", 3L, "OPINION", 4L, "CONFUSION");

        assertThat(evaluator.validateCategoryPolicy(labels, List.of(
                topic("MIXED", 1L, 2L),
                topic("MIXED", 1L, 3L),
                topic("MIXED", 1L, 4L),
                topic("MIXED", 2L, 3L),
                topic("MIXED", 2L, 4L)))).isEmpty();
        assertThat(evaluator.validateCategoryPolicy(labels, List.of(topic("QUESTION", 1L, 3L))))
                .singleElement()
                .satisfies(violation -> assertThat(violation.allowedCategories()).containsExactly("MIXED"));
    }

    @Test
    void OPINION과_CONFUSION만_혼합된_경우는_MIXED가_아닌_주된_의도로_허용한다() {
        Map<Long, String> labels = Map.of(1L, "OPINION", 2L, "CONFUSION");

        assertThat(evaluator.validateCategoryPolicy(labels, List.of(
                topic("OPINION", 1L, 2L), topic("CONFUSION", 1L, 2L)))).isEmpty();
        assertThat(evaluator.validateCategoryPolicy(labels, List.of(topic("MIXED", 1L, 2L))))
                .singleElement()
                .satisfies(violation -> assertThat(violation.allowedCategories())
                        .containsExactlyInAnyOrder("OPINION", "CONFUSION"));
    }

    @Test
    void 같은_단일_유형의_여러_메시지는_MIXED가_아니다() {
        Map<Long, String> labels = Map.of(1L, "QUESTION", 2L, "QUESTION");

        assertThat(evaluator.validateCategoryPolicy(labels, List.of(topic("QUESTION", 1L, 2L)))).isEmpty();
        assertThat(evaluator.validateCategoryPolicy(labels, List.of(topic("MIXED", 1L, 2L))))
                .singleElement()
                .satisfies(violation -> assertThat(violation.allowedCategories()).containsExactly("QUESTION"));
    }

    @Test
    void 라벨이_없는_원본_ID는_예외가_아닌_명시적_정책_위반으로_기록한다() {
        var violations = evaluator.validateCategoryPolicy(Map.of(1L, "QUESTION"),
                List.of(topic("QUESTION", 1L, 999L)));

        assertThat(violations).singleElement().satisfies(violation -> {
            assertThat(violation.unlabelledMessageIds()).containsExactly(999L);
            assertThat(violation.messageTypes()).isEmpty();
            assertThat(violation.allowedCategories()).isEmpty();
        });
    }

    private AudienceAnalysisQuestionTypeEvaluator.ActualTopic topic(String category, Long... sourceMessageIds) {
        return new AudienceAnalysisQuestionTypeEvaluator.ActualTopic(category, List.of(sourceMessageIds));
    }
}

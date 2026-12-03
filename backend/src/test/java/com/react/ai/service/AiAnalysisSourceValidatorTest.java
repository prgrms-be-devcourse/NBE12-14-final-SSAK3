package com.react.ai.service;

import com.react.ai.domain.TopicCategory;
import com.react.ai.dto.AiAnalysisResult;
import com.react.ai.dto.AiTopicResult;
import com.react.ai.exception.AiAnalysisValidationException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiAnalysisSourceValidatorTest {
    private final AiAnalysisSourceValidator validator = new AiAnalysisSourceValidator();

    @Test
    void 입력에_없는_ID는_SOURCE_ID_NOT_IN_INPUT으로_구분한다() {
        assertThatThrownBy(() -> validator.validate(Set.of(1L), result(topic("주제", 2L))))
                .isInstanceOfSatisfying(AiAnalysisValidationException.class, failure -> {
                    assertThat(failure.stage()).isEqualTo(AiAnalysisValidationException.Stage.SOURCE_ID_VALIDATION);
                    assertThat(failure.code()).isEqualTo(AiAnalysisValidationException.Code.SOURCE_ID_NOT_IN_INPUT);
                });
    }

    @Test
    void 여러_topic에_중복된_ID는_SOURCE_ID_DUPLICATED_ACROSS_TOPICS으로_구분한다() {
        assertThatThrownBy(() -> validator.validate(Set.of(1L), result(topic("주제1", 1L), topic("주제2", 1L))))
                .isInstanceOfSatisfying(AiAnalysisValidationException.class, failure -> {
                    assertThat(failure.stage()).isEqualTo(AiAnalysisValidationException.Stage.SOURCE_ID_VALIDATION);
                    assertThat(failure.code()).isEqualTo(AiAnalysisValidationException.Code.SOURCE_ID_DUPLICATED_ACROSS_TOPICS);
                });
    }

    private AiAnalysisResult result(AiTopicResult... topics) {
        return new AiAnalysisResult(List.of(topics));
    }

    private AiTopicResult topic(String name, long id) {
        return new AiTopicResult(name, "요약", TopicCategory.QUESTION, List.of(id));
    }
}

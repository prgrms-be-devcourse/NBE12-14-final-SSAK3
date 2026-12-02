package com.react.ai.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AudienceAnalysisCallLimitPropertiesTest {
    @Test
    void 양수_상한만_허용한다() {
        assertThat(new AudienceAnalysisCallLimitProperties(1_000).maxCallsPerRoom()).isEqualTo(1_000);
        assertThatThrownBy(() -> new AudienceAnalysisCallLimitProperties(0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

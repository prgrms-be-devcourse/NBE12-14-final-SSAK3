package com.react.ai.config;

import com.react.ReActApplication;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(classes = ReActApplication.class, properties = {
        "GEMINI_API_KEY=test-key",
        "GEMINI_MODEL=gemini-3.5-flash-lite",
        "GEMINI_MAX_CALLS_PER_ROOM=123"
})
@ActiveProfiles("test")
class GeminiAudienceAnalysisConfigurationTest {
    @Autowired
    GeminiAudienceAnalysisProperties properties;

    @Autowired
    AudienceAnalysisCallLimitProperties callLimitProperties;

    @Test
    void Gemini_환경변수를_분석_설정으로_주입한다() {
        assertThat(properties.apiKey()).isEqualTo("test-key");
        assertThat(properties.model()).isEqualTo("gemini-3.5-flash-lite");
    }

    @Test
    void 강연방별_Gemini_호출_상한을_환경변수로_주입한다() {
        assertThat(callLimitProperties.maxCallsPerRoom()).isEqualTo(123);
    }
}

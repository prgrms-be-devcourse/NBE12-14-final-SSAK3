package com.react.ai.e2e;

import com.react.ai.observability.AiAnalysisLatencyProbe;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AiE2eLatencyConfigurationTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withPropertyValues("spring.profiles.active=ai-e2e-latency")
            .withBean(AiAnalysisLatencyProbe.class, AiE2eLatencyTraceStore::new)
            .withBean(AiE2eLatencyTraceController.class);

    @Test
    void 서버가_등록한_app_ai_e2e_latency_토큰으로_trace_controller를_생성한다() {
        contextRunner.withPropertyValues("app.ai.e2e-latency.token=local-test-token")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(AiE2eLatencyTraceController.class);
                    assertThat(context.getEnvironment().getProperty("app.ai.e2e-latency.token"))
                            .isEqualTo("local-test-token");
                });
    }

    @Test
    void 프로파일_YAML은_토큰을_app_ai_e2e_latency_경로에_등록한다() {
        try {
            var sources = new YamlPropertySourceLoader().load(
                    "application-ai-e2e-latency", new ClassPathResource("application-ai-e2e-latency.yml"));

            assertThat(sources).anySatisfy(source -> {
                assertThat(source.containsProperty("app.ai.e2e-latency.token")).isTrue();
                assertThat(source.containsProperty("app.e2e-latency.token")).isFalse();
            });
        } catch (java.io.IOException e) {
            throw new IllegalStateException("AI E2E 테스트 프로파일을 읽을 수 없습니다.", e);
        }
    }

    @Test
    void 토큰이_없으면_서버_시작_전에_명확히_실패한다() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                AiE2eLatencyTestServer.requiredLatencyToken(Map.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("AI_E2E_LATENCY_TOKEN");
    }

    @Test
    void E2E_프론트엔드_origin을_초대_URL_생성용_ROOM_JOIN_BASE_URL로_사용한다() {
        assertThat(AiE2eLatencyTestServer.e2eFrontendOrigin(
                Map.of("AI_E2E_FRONTEND_ORIGIN", "http://127.0.0.1:15173/")))
                .isEqualTo("http://127.0.0.1:15173");
        assertThat(AiE2eLatencyTestServer.e2eFrontendOrigin(Map.of()))
                .isEqualTo("http://127.0.0.1:15173");
    }
}

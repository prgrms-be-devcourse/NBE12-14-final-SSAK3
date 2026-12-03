package com.react.ai.e2e;

import com.react.ReActApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;

import java.util.Map;

/** 실제 Gemini opt-in E2E 측정용 로컬 백엔드 진입점이다. */
public final class AiE2eLatencyTestServer {
    private AiE2eLatencyTestServer() {
    }

    public static void main(String[] args) {
        String latencyToken = requiredLatencyToken(System.getenv());
        String frontendOrigin = e2eFrontendOrigin(System.getenv());
        new SpringApplicationBuilder(ReActApplication.class, AiE2eLatencyTestConfiguration.class)
                // LectureRoomService는 app.auth.public-url이 아니라 ROOM_JOIN_BASE_URL을 직접 읽는다.
                .properties(Map.of(
                        "app.ai.e2e-latency.token", latencyToken,
                        "ROOM_JOIN_BASE_URL", frontendOrigin,
                        "app.auth.public-url", frontendOrigin
                ))
                .run(
                "--spring.config.location=classpath:/application.yml,classpath:/application-ai-e2e-latency.yml",
                "--spring.profiles.active=ai-e2e-latency",
                "--server.address=127.0.0.1",
                "--server.port=" + System.getenv().getOrDefault("AI_E2E_BACKEND_PORT", "18080"),
                "--server.servlet.session.cookie.secure=false",
                "--PARTICIPANT_JOIN_SECRET=" + System.getenv().getOrDefault("PARTICIPANT_JOIN_SECRET",
                        "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="));
    }

    static String requiredLatencyToken(Map<String, String> environment) {
        String value = environment.get("AI_E2E_LATENCY_TOKEN");
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("AI_E2E_LATENCY_TOKEN 환경변수가 필요합니다.");
        }
        return value;
    }

    static String e2eFrontendOrigin(Map<String, String> environment) {
        String value = environment.get("AI_E2E_FRONTEND_ORIGIN");
        if (value == null || value.isBlank()) {
            return "http://127.0.0.1:15173";
        }
        return value.replaceAll("/+$", "");
    }
}

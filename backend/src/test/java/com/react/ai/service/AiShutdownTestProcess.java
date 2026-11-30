package com.react.ai.service;

import com.react.ReActApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;

/**
 * 실제 JVM SIGTERM/SIGKILL 검증을 위해 부모 테스트가 기동하는 별도 백엔드다.
 * 환경은 부모가 명시적으로 주입하며 개발자 셸의 Gemini 인증정보는 전달받지 않는다.
 */
public final class AiShutdownTestProcess {
    private AiShutdownTestProcess() {
    }

    public static void main(String[] args) {
        new SpringApplicationBuilder(ReActApplication.class).run(
                "--spring.config.location=classpath:/application.yml,classpath:/application-shutdown-verify.yml",
                "--spring.profiles.active=shutdown-verify",
                "--management.endpoints.web.exposure.include=health");
    }
}

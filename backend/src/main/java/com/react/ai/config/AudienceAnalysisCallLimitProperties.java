package com.react.ai.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** 강연방 하나가 분석을 위해 Gemini에 보낼 수 있는 실제 호출 시도 수의 상한이다. */
@ConfigurationProperties("app.ai.audience.gemini.call-limit")
public record AudienceAnalysisCallLimitProperties(int maxCallsPerRoom) {
    public AudienceAnalysisCallLimitProperties {
        if (maxCallsPerRoom < 1) {
            throw new IllegalArgumentException("강연방별 Gemini 호출 상한은 1 이상이어야 합니다.");
        }
    }
}

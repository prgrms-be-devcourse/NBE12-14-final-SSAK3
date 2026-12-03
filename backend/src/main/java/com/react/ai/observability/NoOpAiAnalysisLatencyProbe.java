package com.react.ai.observability;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** 운영 환경에서는 AI E2E 측정 정보를 보관하지 않는다. */
@Component
@Profile("!ai-e2e-latency")
public class NoOpAiAnalysisLatencyProbe implements AiAnalysisLatencyProbe {
}

package com.react.ai.service;

import org.junit.jupiter.api.Test;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.support.StaticApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;

class AiAnalysisShutdownGateTest {

    @Test
    void ContextClosedEvent를_받으면_새_AI_작업을_시작하지_않는다() {
        AiAnalysisShutdownGate gate = new AiAnalysisShutdownGate();

        gate.onContextClosed(new ContextClosedEvent(new StaticApplicationContext()));

        assertThat(gate.isStopping()).isTrue();
        assertThat(gate.mayStartNewWork()).isFalse();
    }
}

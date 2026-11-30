package com.react.ai.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 애플리케이션 종료가 시작된 뒤 새 AI 분석 작업을 시작하지 않게 하는 JVM 내부 신호다.
 * 진행 중인 Gemini 호출을 취소하거나 DB 상태를 변경하지 않는다.
 */
@Component
public class AiAnalysisShutdownGate {
    private static final Logger log = LoggerFactory.getLogger(AiAnalysisShutdownGate.class);

    private final AtomicBoolean stopping = new AtomicBoolean(false);

    @EventListener
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public void onContextClosed(ContextClosedEvent event) {
        if (stopping.compareAndSet(false, true)) {
            log.info("AI 분석 종료 드레인을 시작합니다. 새 분석 작업 제출을 중단합니다.");
        }
    }

    public boolean isStopping() {
        return stopping.get();
    }

    public boolean mayStartNewWork() {
        return !isStopping();
    }
}

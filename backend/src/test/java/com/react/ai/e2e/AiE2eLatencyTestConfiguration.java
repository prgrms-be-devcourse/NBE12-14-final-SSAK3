package com.react.ai.e2e;

import com.react.ai.event.AiAnalysisCompletedDomainEvent;
import com.react.ai.observability.AiAnalysisLatencyProbe;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@TestConfiguration(proxyBeanMethods = false)
@Profile("ai-e2e-latency")
public class AiE2eLatencyTestConfiguration {
    @Bean
    @Primary
    AiAnalysisLatencyProbe aiE2eLatencyProbe() {
        return new AiE2eLatencyTraceStore();
    }

    @Bean
    AiE2eLatencyCommitObserver aiE2eLatencyCommitObserver(AiAnalysisLatencyProbe probe) {
        return new AiE2eLatencyCommitObserver(probe);
    }

    static final class AiE2eLatencyCommitObserver {
        private final AiAnalysisLatencyProbe probe;

        private AiE2eLatencyCommitObserver(AiAnalysisLatencyProbe probe) {
            this.probe = probe;
        }

        @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
        @Order(Ordered.HIGHEST_PRECEDENCE)
        public void recordCommit(AiAnalysisCompletedDomainEvent event) {
            probe.completedCommitted(event.roomId(), event.analysisId());
        }
    }
}

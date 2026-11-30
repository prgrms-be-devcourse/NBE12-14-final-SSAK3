package com.react.report.export.worker;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "app.report-export.worker-enabled", havingValue = "true", matchIfMissing = true)
class ReportExportScheduling {
    @Bean
    ThreadPoolTaskScheduler pdfExportConsumer() {
        return scheduler("pdf-render-");
    }

    @Bean
    ThreadPoolTaskScheduler pdfExportMaintenance() {
        return scheduler("pdf-dispatch-");
    }

    @Bean
    ThreadPoolTaskScheduler pdfExportHeartbeat() {
        return scheduler("pdf-lease-");
    }

    private ThreadPoolTaskScheduler scheduler(String prefix) {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix(prefix);
        return scheduler;
    }
}

package com.react.ai.config;

import com.react.ai.service.AiAnalysisWindowCalculator;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Clock;
import java.time.ZoneId;
import java.util.concurrent.ThreadPoolExecutor;

@Configuration
@EnableScheduling
@EnableConfigurationProperties(AiAnalysisSchedulerProperties.class)
@Profile("!test")
public class AiAnalysisSchedulingConfiguration {
    @Bean
    Clock aiAnalysisClock() {
        return Clock.system(ZoneId.of("Asia/Seoul"));
    }

    @Bean
    AiAnalysisWindowCalculator aiAnalysisWindowCalculator() {
        return new AiAnalysisWindowCalculator();
    }

    @Bean(name = "aiLiveAnalysisTaskScheduler")
    ThreadPoolTaskScheduler aiLiveAnalysisTaskScheduler() {
        return taskScheduler("ai-live-analysis-");
    }

    @Bean(name = "aiFinalizationTaskScheduler")
    ThreadPoolTaskScheduler aiFinalizationTaskScheduler() {
        return taskScheduler("ai-finalization-");
    }

    @Bean(name = "aiStaleRecoveryTaskScheduler")
    ThreadPoolTaskScheduler aiStaleRecoveryTaskScheduler() {
        return taskScheduler("ai-stale-recovery-");
    }

    /**
     * LIVE 강연방 단위 병렬 처리용 실행기다. 현재 스케줄러는 아직 이 실행기를 사용하지 않으며,
     * 후속 단계에서 방 단위 작업만 위임한다.
     */
    @Bean(name = "aiLiveRoomAnalysisExecutor")
    ThreadPoolTaskExecutor aiLiveRoomAnalysisExecutor(AiAnalysisSchedulerProperties properties) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(properties.liveRoomParallelism());
        executor.setMaxPoolSize(properties.liveRoomParallelism());
        executor.setQueueCapacity(6);
        executor.setThreadNamePrefix("ai-live-room-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(15);
        return executor;
    }

    private ThreadPoolTaskScheduler taskScheduler(String threadNamePrefix) {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix(threadNamePrefix);
        return scheduler;
    }
}

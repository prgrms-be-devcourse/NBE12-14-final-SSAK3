package com.react.ai.config;

import com.react.ai.service.AiAnalysisFinalizationScheduler;
import com.react.ai.service.AiAnalysisStaleRecoveryScheduler;
import com.react.ai.service.AudienceAnalysisScheduler;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class AiAnalysisSchedulingConfigurationTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(AiAnalysisSchedulingConfiguration.class)
            .withPropertyValues(
                    "app.ai.audience.scheduler.max-windows-per-run=3",
                    "app.ai.audience.scheduler.max-finalization-rooms-per-run=5",
                    "app.ai.audience.scheduler.finalization-lease-duration=90s",
                    "app.ai.audience.scheduler.stale-analysis-threshold=2m"
            );

    @Test
    void live_finalization_staleRecovery는_서로_다른_전용_scheduler를_사용한다() throws NoSuchMethodException {
        Scheduled live = AudienceAnalysisScheduler.class
                .getMethod("processCompletedRegularWindows")
                .getAnnotation(Scheduled.class);
        Scheduled finalization = AiAnalysisFinalizationScheduler.class
                .getMethod("processPendingFinalizations")
                .getAnnotation(Scheduled.class);
        Scheduled staleRecovery = AiAnalysisStaleRecoveryScheduler.class
                .getMethod("recoverStaleAnalyses")
                .getAnnotation(Scheduled.class);

        assertThat(live.scheduler()).isEqualTo("aiLiveAnalysisTaskScheduler");
        assertThat(finalization.scheduler()).isEqualTo("aiFinalizationTaskScheduler");
        assertThat(staleRecovery.scheduler()).isEqualTo("aiStaleRecoveryTaskScheduler");
    }

    @Test
    void finalization_작업이_대기해도_live_작업은_별도_스레드에서_실행된다() throws InterruptedException {
        AiAnalysisSchedulingConfiguration configuration = new AiAnalysisSchedulingConfiguration();
        ThreadPoolTaskScheduler liveScheduler = configuration.aiLiveAnalysisTaskScheduler();
        ThreadPoolTaskScheduler finalizationScheduler = configuration.aiFinalizationTaskScheduler();
        ThreadPoolTaskScheduler staleRecoveryScheduler = configuration.aiStaleRecoveryTaskScheduler();
        liveScheduler.initialize();
        finalizationScheduler.initialize();
        staleRecoveryScheduler.initialize();

        CountDownLatch staleRecoveryStarted = new CountDownLatch(1);
        CountDownLatch releaseStaleRecovery = new CountDownLatch(1);
        CountDownLatch liveExecuted = new CountDownLatch(1);
        CountDownLatch finalizationExecuted = new CountDownLatch(1);
        try {
            staleRecoveryScheduler.execute(() -> {
                staleRecoveryStarted.countDown();
                try {
                    releaseStaleRecovery.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });

            assertThat(staleRecoveryStarted.await(1, TimeUnit.SECONDS)).isTrue();
            liveScheduler.execute(liveExecuted::countDown);
            finalizationScheduler.execute(finalizationExecuted::countDown);

            assertThat(liveExecuted.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(finalizationExecuted.await(1, TimeUnit.SECONDS)).isTrue();
        } finally {
            releaseStaleRecovery.countDown();
            liveScheduler.shutdown();
            finalizationScheduler.shutdown();
            staleRecoveryScheduler.shutdown();
        }
    }

    @Test
    void LIVE_강연방_분석_전용_executor는_기본_병렬도_2와_제한된_대기열을_사용한다() throws InterruptedException {
        AiAnalysisSchedulingConfiguration configuration = new AiAnalysisSchedulingConfiguration();
        ThreadPoolTaskExecutor executor = configuration.aiLiveRoomAnalysisExecutor(
                new AiAnalysisSchedulerProperties(3));
        executor.initialize();
        CountDownLatch executed = new CountDownLatch(1);
        try {
            assertThat(executor.getCorePoolSize()).isEqualTo(2);
            assertThat(executor.getMaxPoolSize()).isEqualTo(2);
            assertThat(executor.getThreadPoolExecutor().getQueue().remainingCapacity()).isEqualTo(6);
            executor.execute(() -> {
                assertThat(Thread.currentThread().getName()).startsWith("ai-live-room-");
                executed.countDown();
            });
            assertThat(executed.await(1, TimeUnit.SECONDS)).isTrue();
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void 환경_설정으로_LIVE_강연방_병렬도를_변경할_수_있다() {
        contextRunner.withPropertyValues("app.ai.audience.scheduler.live-room-parallelism=3")
                .run(context -> {
                    ThreadPoolTaskExecutor executor = context.getBean("aiLiveRoomAnalysisExecutor",
                            ThreadPoolTaskExecutor.class);
                    assertThat(executor.getCorePoolSize()).isEqualTo(3);
                    assertThat(executor.getMaxPoolSize()).isEqualTo(3);
                });
    }

    @Test
    void 잘못된_LIVE_강연방_병렬도는_애플리케이션_시작을_실패시킨다() {
        contextRunner.withPropertyValues("app.ai.audience.scheduler.live-room-parallelism=0")
                .run(context -> assertThat(context.getStartupFailure()).isNotNull());
    }
}

package com.react.ai.config;

import com.react.ai.service.AiAnalysisFinalizationScheduler;
import com.react.ai.service.AiAnalysisStaleRecoveryScheduler;
import com.react.ai.service.AudienceAnalysisScheduler;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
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
                    "app.ai.audience.scheduler.stale-analysis-threshold=2m",
                    "app.ai.audience.scheduler.window-settle-delay=2s"
            );

    /** application.yml의 placeholder와 실제 환경변수 이름을 함께 검증하는 runner다. */
    private final ApplicationContextRunner applicationYamlRunner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(AiAnalysisSchedulingConfiguration.class);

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
    void LIVE_강연방_분석_전용_executor는_기본_병렬도_3과_제한된_대기열을_사용한다() throws InterruptedException {
        AiAnalysisSchedulingConfiguration configuration = new AiAnalysisSchedulingConfiguration();
        ThreadPoolTaskExecutor executor = configuration.aiLiveRoomAnalysisExecutor(
                new AiAnalysisSchedulerProperties(3));
        executor.initialize();
        CountDownLatch executed = new CountDownLatch(1);
        try {
            assertThat(executor.getCorePoolSize()).isEqualTo(3);
            assertThat(executor.getMaxPoolSize()).isEqualTo(3);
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
    void 정규_worker_3개와_finalization_1개는_별도_실행기에서_동시에_실행될_수_있다()
            throws InterruptedException {
        AiAnalysisSchedulingConfiguration configuration = new AiAnalysisSchedulingConfiguration();
        ThreadPoolTaskExecutor live = configuration.aiLiveRoomAnalysisExecutor(new AiAnalysisSchedulerProperties(3));
        ThreadPoolTaskScheduler finalization = configuration.aiFinalizationTaskScheduler();
        live.initialize();
        finalization.initialize();
        CountDownLatch allStarted = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        Runnable fakeGeminiCall = () -> {
            allStarted.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        try {
            for (int i = 0; i < 3; i++) live.execute(fakeGeminiCall);
            finalization.execute(fakeGeminiCall);
            assertThat(allStarted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(live.getActiveCount()).isEqualTo(3);
        } finally {
            release.countDown();
            live.shutdown();
            finalization.shutdown();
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
                    assertThat(executor.getThreadPoolExecutor().getQueue().remainingCapacity()).isEqualTo(6);
                });
    }

    @Test
    void application_yml의_환경변수로_LIVE_강연방_병렬도_3을_바인딩한다() {
        applicationYamlRunner.withPropertyValues("AI_ANALYSIS_ROOM_PARALLELISM=3")
                .run(context -> {
                    ThreadPoolTaskExecutor executor = context.getBean("aiLiveRoomAnalysisExecutor",
                            ThreadPoolTaskExecutor.class);
                    assertThat(executor.getCorePoolSize()).isEqualTo(3);
                    assertThat(executor.getMaxPoolSize()).isEqualTo(3);
                });
    }

    @Test
    void application_yml의_기본_Worker와_분리된_실행_간격을_바인딩한다() throws NoSuchMethodException {
        applicationYamlRunner.run(context -> {
            assertThat(context).hasNotFailed();
            ThreadPoolTaskExecutor executor = context.getBean("aiLiveRoomAnalysisExecutor",
                    ThreadPoolTaskExecutor.class);
            assertThat(executor.getCorePoolSize()).isEqualTo(3);
            assertThat(executor.getMaxPoolSize()).isEqualTo(3);
            assertThat(context.getEnvironment().getProperty("app.ai.audience.scheduler.fixed-delay", Long.class))
                    .isEqualTo(1000L);
            assertThat(context.getEnvironment().getProperty(
                    "app.ai.audience.scheduler.finalization-fixed-delay", Long.class)).isEqualTo(1000L);
        });
        Scheduled live = AudienceAnalysisScheduler.class.getMethod("processCompletedRegularWindows")
                .getAnnotation(Scheduled.class);
        Scheduled finalization = AiAnalysisFinalizationScheduler.class.getMethod("processPendingFinalizations")
                .getAnnotation(Scheduled.class);
        assertThat(live.fixedDelayString()).isEqualTo("${app.ai.audience.scheduler.fixed-delay:1000}");
        assertThat(finalization.fixedDelayString())
                .isEqualTo("${app.ai.audience.scheduler.finalization-fixed-delay:1000}");
    }

    @Test
    void LIVE_간격만_변경해도_Finalization_간격은_유지된다() {
        applicationYamlRunner.withPropertyValues("AI_ANALYSIS_SCHEDULER_DELAY=5000")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getEnvironment().getProperty(
                            "app.ai.audience.scheduler.fixed-delay", Long.class)).isEqualTo(5000L);
                    assertThat(context.getEnvironment().getProperty(
                            "app.ai.audience.scheduler.finalization-fixed-delay", Long.class)).isEqualTo(1000L);
                });
    }

    @Test
    void Finalization_간격만_변경해도_LIVE_간격은_유지된다() {
        applicationYamlRunner.withPropertyValues("AI_ANALYSIS_FINALIZATION_DELAY=3000")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getEnvironment().getProperty(
                            "app.ai.audience.scheduler.fixed-delay", Long.class)).isEqualTo(1000L);
                    assertThat(context.getEnvironment().getProperty(
                            "app.ai.audience.scheduler.finalization-fixed-delay", Long.class)).isEqualTo(3000L);
                });
    }

    @Test
    void 세_환경변수의_명시값은_기본값보다_우선한다() {
        applicationYamlRunner.withPropertyValues(
                        "AI_ANALYSIS_ROOM_PARALLELISM=2",
                        "AI_ANALYSIS_SCHEDULER_DELAY=5000",
                        "AI_ANALYSIS_FINALIZATION_DELAY=2500")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    ThreadPoolTaskExecutor executor = context.getBean("aiLiveRoomAnalysisExecutor",
                            ThreadPoolTaskExecutor.class);
                    assertThat(executor.getCorePoolSize()).isEqualTo(2);
                    assertThat(executor.getMaxPoolSize()).isEqualTo(2);
                    assertThat(context.getEnvironment().getProperty(
                            "app.ai.audience.scheduler.fixed-delay", Long.class)).isEqualTo(5000L);
                    assertThat(context.getEnvironment().getProperty(
                            "app.ai.audience.scheduler.finalization-fixed-delay", Long.class)).isEqualTo(2500L);
                });
    }

    @Test
    void E2E_프로파일에서도_환경변수로_LIVE_Worker_3개를_설정한다() {
        applicationYamlRunner.withPropertyValues(
                        "spring.config.location=classpath:/application.yml,classpath:/application-ai-e2e-latency.yml",
                        "spring.profiles.active=ai-e2e-latency",
                        "AI_ANALYSIS_ROOM_PARALLELISM=3")
                .run(context -> {
                    ThreadPoolTaskExecutor executor = context.getBean("aiLiveRoomAnalysisExecutor",
                            ThreadPoolTaskExecutor.class);
                    assertThat(executor.getCorePoolSize()).isEqualTo(3);
                    assertThat(executor.getMaxPoolSize()).isEqualTo(3);
                    assertThat(executor.getThreadPoolExecutor().getQueue().remainingCapacity()).isEqualTo(6);
                });
    }

    @Test
    void 잘못된_LIVE_강연방_병렬도는_애플리케이션_시작을_실패시킨다() {
        contextRunner.withPropertyValues("app.ai.audience.scheduler.live-room-parallelism=0")
                .run(context -> assertThat(context.getStartupFailure()).isNotNull());
    }

    @Test
    void application_yml의_기본_window_유예는_2초로_바인딩된다() {
        applicationYamlRunner.run(context -> assertThat(context.getBean(AiAnalysisSchedulerProperties.class)
                .windowSettleDelay()).isEqualTo(java.time.Duration.ofSeconds(2)));
    }

    @Test
    void 환경변수_placeholder로_0초_window_유예를_바인딩한다() {
        applicationYamlRunner.withPropertyValues("AI_ANALYSIS_WINDOW_SETTLE_DELAY=0s")
                .run(context -> assertThat(context.getBean(AiAnalysisSchedulerProperties.class)
                        .windowSettleDelay()).isZero());
    }

    @Test
    void 환경변수_placeholder로_5초_window_유예를_바인딩한다() {
        applicationYamlRunner.withPropertyValues("AI_ANALYSIS_WINDOW_SETTLE_DELAY=5s")
                .run(context -> assertThat(context.getBean(AiAnalysisSchedulerProperties.class)
                        .windowSettleDelay()).isEqualTo(java.time.Duration.ofSeconds(5)));
    }

    @Test
    void 음수_window_유예는_ConfigurationProperties_바인딩에서_시작을_실패시킨다() {
        applicationYamlRunner.withPropertyValues("AI_ANALYSIS_WINDOW_SETTLE_DELAY=-1s")
                .run(context -> {
                    assertThat(context.getStartupFailure()).isNotNull();
                    assertThat(rootCause(context.getStartupFailure()).getMessage())
                            .contains("유예 시간은 0 이상");
                });
    }

    private Throwable rootCause(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }
}

package com.react.report.config;

import com.react.report.service.ReportResponseRecovery;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.time.Duration;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class ReportGenerationConfigurationTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cleanupSettingControlsOnlyRemoteDeletion(boolean cleanupEnabled) {
        var recovery = mock(ReportResponseRecovery.class);
        var scheduler = mock(ThreadPoolTaskScheduler.class);
        doAnswer(call -> {
            call.getArgument(0, Runnable.class).run();
            return null;
        }).when(scheduler).scheduleWithFixedDelay(any(Runnable.class), any(Duration.class));

        new ReportGenerationConfiguration().startResponseRecovery(recovery, scheduler, cleanupEnabled)
                .onApplicationEvent(null);

        verify(recovery).receiveWebhooks();
        verify(recovery).pollResponses();
        verify(recovery, times(cleanupEnabled ? 1 : 0)).deleteResponses();
    }
}

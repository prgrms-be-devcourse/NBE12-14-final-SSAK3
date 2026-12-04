package com.react.ai.config;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiAnalysisSchedulerPropertiesTest {
    @Test
    void 강연방별_최대_구간_수는_양수여야_한다() {
        assertThatThrownBy(() -> new AiAnalysisSchedulerProperties(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AiAnalysisSchedulerProperties(-1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void finalization_처리_한도와_lease는_양수여야_한다() {
        assertThatThrownBy(() -> new AiAnalysisSchedulerProperties(3, 0, Duration.ofSeconds(90)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AiAnalysisSchedulerProperties(3, 5, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AiAnalysisSchedulerProperties(3, 5, Duration.ofMillis(999)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void stale_분석_기준_시간은_양수여야_한다() {
        assertThatThrownBy(() -> new AiAnalysisSchedulerProperties(
                3, 5, Duration.ofSeconds(90), Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AiAnalysisSchedulerProperties(
                3, 5, Duration.ofSeconds(90), Duration.ofMillis(999)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void LIVE_강연방_병렬_처리_수는_1_이상이어야_한다() {
        assertThatThrownBy(() -> new AiAnalysisSchedulerProperties(
                3, 5, Duration.ofSeconds(90), Duration.ofMinutes(2), 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("병렬 처리 수는 1 이상");
        assertThatThrownBy(() -> new AiAnalysisSchedulerProperties(
                3, 5, Duration.ofSeconds(90), Duration.ofMinutes(2), -1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 정규_분석_window_유예는_0초를_허용하고_음수는_거부한다() {
        var zeroDelay = new AiAnalysisSchedulerProperties(
                3, 5, Duration.ofSeconds(90), Duration.ofMinutes(2), 2, Duration.ZERO);

        assertThat(zeroDelay.windowSettleDelay()).isZero();
        assertThatThrownBy(() -> new AiAnalysisSchedulerProperties(
                3, 5, Duration.ofSeconds(90), Duration.ofMinutes(2), 2, Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("유예 시간은 0 이상");
    }

    @Test
    void 기본_window_유예는_2초다() {
        assertThat(new AiAnalysisSchedulerProperties(3).windowSettleDelay()).isEqualTo(Duration.ofSeconds(2));
        assertThat(new AiAnalysisSchedulerProperties(3).liveRoomParallelism()).isEqualTo(3);
    }
}

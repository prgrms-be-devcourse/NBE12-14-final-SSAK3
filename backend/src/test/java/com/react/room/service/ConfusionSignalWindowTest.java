package com.react.room.service;

import com.react.room.dto.ConfusionSignalCount;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ConfusionSignalWindowTest {
    private final Clock clock = mock(Clock.class);
    private final ConfusionSignalWindow signals = new ConfusionSignalWindow(clock);

    @Test
    void retryDoesNotExtendExpiryAndIdleRoomsReceiveTheirLastZero() {
        when(clock.millis()).thenReturn(100L);
        var first = signals.submit(10, 1);
        signals.submit(20, 1);
        when(clock.millis()).thenReturn(50_000L);
        assertThat(signals.submit(10, 1).update()).isNull();
        assertThat(signals.mine(10, 1).expiresAt()).isEqualTo(first.receipt().expiresAt());
        assertThat(signals.mine(10, 2).expiresAt()).isNull();
        signals.submit(10, 2);

        when(clock.millis()).thenReturn(60_100L);
        assertThat(signals.mine(10, 1).expiresAt()).isNull();
        assertThat(signals.snapshot(10).count()).isEqualTo(1);
        assertThat(signals.expire()).extracting(ConfusionSignalCount::roomId, ConfusionSignalCount::count)
                .containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple(10L, 1),
                        org.assertj.core.groups.Tuple.tuple(20L, 0));
        assertThat(signals.expire()).isEmpty();

        when(clock.millis()).thenReturn(110_000L);
        var zero = signals.expire().getFirst();
        assertThat(zero.count()).isZero();
        assertThat(signals.snapshot(10).revision()).isGreaterThan(zero.revision());
        assertThat(signals.submit(10, 1).update().revision()).isGreaterThan(zero.revision());
    }

    @Test
    void thirdSignalTriggersAgainIfOneOfPreviousThreeExpiredBeforeTheSweep() {
        when(clock.millis()).thenReturn(100L);
        signals.submit(7, 1);
        when(clock.millis()).thenReturn(200L);
        signals.submit(7, 2);
        var third = signals.submit(7, 3).update();

        when(clock.millis()).thenReturn(60_100L);
        var replacement = signals.submit(7, 4).update();

        assertThat(third.count()).isEqualTo(3);
        assertThat(replacement.count()).isEqualTo(3);
        assertThat(replacement.revision()).isGreaterThan(third.revision());
        assertThat(signals.submit(7, 4).update()).isNull();
        assertThat(signals.expire()).isEmpty();
    }

    @Test
    void sameParticipantCanSignalAgainExactlyAtExpiryRegardlessOfSweepOrder() {
        when(clock.millis()).thenReturn(1_000L);
        var first = signals.submit(7, 1);
        when(clock.millis()).thenReturn(60_999L);
        var duplicate = signals.submit(7, 1);
        assertThat(duplicate.update()).isNull();
        assertThat(duplicate.receipt().expiresAt() - duplicate.receipt().serverTime()).isOne();
        assertThat(signals.expire()).isEmpty();

        when(clock.millis()).thenReturn(61_000L);
        assertThat(signals.mine(7, 1).expiresAt()).isNull();
        assertThat(signals.snapshot(7).count()).isZero();
        var renewed = signals.submit(7, 1);
        assertThat(renewed.receipt().expiresAt()).isEqualTo(121_000L);
        assertThat(renewed.update().count()).isOne();
        assertThat(renewed.update().revision()).isGreaterThan(first.update().revision());
        assertThat(signals.expire()).isEmpty();

        when(clock.millis()).thenReturn(121_000L);
        var expired = signals.expire().getFirst();
        assertThat(expired.count()).isZero();
        assertThat(signals.submit(7, 1).update().revision()).isGreaterThan(expired.revision());
    }

    @Test
    void simultaneousClicksForTheSameParticipantPublishOneNewCount() throws Exception {
        var together = new CyclicBarrier(2);
        Callable<ConfusionSignalWindow.Submission> click = () -> {
            together.await(5, TimeUnit.SECONDS);
            return signals.submit(10, 5);
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(click);
            var second = pool.submit(click);
            var a = first.get(5, TimeUnit.SECONDS);
            var b = second.get(5, TimeUnit.SECONDS);
            assertThat(a.receipt()).isEqualTo(b.receipt());
            assertThat(a.update() == null).isNotEqualTo(b.update() == null);
            assertThat(signals.snapshot(10).count()).isOne();
        }
    }
}

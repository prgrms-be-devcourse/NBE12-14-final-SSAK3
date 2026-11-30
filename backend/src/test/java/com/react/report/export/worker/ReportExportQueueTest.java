package com.react.report.export.worker;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
class ReportExportQueueTest {
    @Autowired StringRedisTemplate redis;
    final String stream = "test:report-export:" + UUID.randomUUID();

    @AfterEach
    void cleanup() {
        redis.delete(List.of(stream, stream + ":published"));
    }

    @Test
    void recoversConsumerGroupAndClaimsAStoppedConsumersPendingDelivery() {
        var original = new ReportExportQueue(redis, stream);
        var replacement = new ReportExportQueue(redis, stream);
        assertThat(original.next()).isNull();
        original.publish(42);
        original.publish(42);
        assertThat(redis.opsForStream().size(stream)).isEqualTo(1);
        var first = original.next();
        assertThat(first.itemId()).isEqualTo(42);
        assertThat(replacement.next()).isNull();

        // Move the pending entry beyond the idle threshold without a two-minute wait.
        redis.execute(new DefaultRedisScript<>("""
                redis.call('XCLAIM', KEYS[1], 'pdf-renderers', 'stopped', 0, ARGV[1], 'IDLE', 121000, 'JUSTID')
                return 1
                """, Long.class), List.of(stream), first.messageId());
        var reclaimed = replacement.next();
        assertThat(reclaimed).isEqualTo(first);
        replacement.acknowledge(reclaimed);
        assertThat(redis.opsForStream().size(stream)).isZero();

        redis.delete(stream);
        original.publish(43);
        assertThat(replacement.next().itemId()).isEqualTo(43);
    }
}

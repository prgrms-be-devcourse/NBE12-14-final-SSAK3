package com.react.report.export.worker;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

@Component
class ReportExportQueue {
    private static final String GROUP = "pdf-renderers";
    private static final DefaultRedisScript<String> PUBLISH = new DefaultRedisScript<>("""
            local previous = redis.call('HGET', KEYS[2], ARGV[1])
            if previous and #redis.call('XRANGE', KEYS[1], previous, previous) > 0 then return previous end
            local id = redis.call('XADD', KEYS[1], '*', 'itemId', ARGV[1])
            redis.call('HSET', KEYS[2], ARGV[1], id)
            return id
            """, String.class);
    private static final DefaultRedisScript<List> RECLAIM = new DefaultRedisScript<>("""
            local batch = redis.call('XAUTOCLAIM', KEYS[1], ARGV[1], ARGV[2], ARGV[3], ARGV[4], 'COUNT', 1)
            local entry = batch[2][1]
            if entry then return {batch[1], entry[1], entry[2][2]} end
            return {batch[1]}
            """, List.class);
    private static final DefaultRedisScript<Long> ACK = new DefaultRedisScript<>("""
            local count = redis.call('XACK', KEYS[1], ARGV[1], ARGV[2])
            if count > 0 then redis.call('XDEL', KEYS[1], ARGV[2]) end
            if redis.call('HGET', KEYS[2], ARGV[3]) == ARGV[2] then redis.call('HDEL', KEYS[2], ARGV[3]) end
            return count
            """, Long.class);

    private final StringRedisTemplate redis;
    private final String stream;
    private final Consumer consumer;
    private String reclaimCursor = "0-0";

    ReportExportQueue(StringRedisTemplate redis,
                      @Value("${app.report-export.stream:report:pdf:items}") String stream) {
        this.redis = redis;
        this.stream = stream;
        this.consumer = Consumer.from(GROUP, UUID.randomUUID().toString());
    }

    void publish(long itemId) {
        // DB recovery can revisit a queued item before its consumer gets a turn.
        redis.execute(PUBLISH, List.of(stream, stream + ":published"), Long.toString(itemId));
    }

    Delivery next() {
        try {
            return read();
        } catch (DataAccessException e) {
            if (!hasRedisError(e, "NOGROUP")) throw e;
            createGroup();
            reclaimCursor = "0-0";
            return read();
        }
    }

    private Delivery read() {
        var claimed = redis.execute(RECLAIM, List.of(stream), GROUP, consumer.getName(), "120000", reclaimCursor);
        if (claimed != null && !claimed.isEmpty()) {
            reclaimCursor = (String) claimed.getFirst();
            if (claimed.size() == 3) {
                return new Delivery((String) claimed.get(1), Long.parseLong((String) claimed.get(2)));
            }
        }
        var entries = redis.<String, String>opsForStream().read(consumer, StreamReadOptions.empty().count(1),
                StreamOffset.create(stream, ReadOffset.lastConsumed()));
        if (entries == null || entries.isEmpty()) return null;
        var entry = entries.getFirst();
        return new Delivery(entry.getId().getValue(), Long.parseLong(entry.getValue().get("itemId")));
    }

    private void createGroup() {
        try {
            redis.execute((RedisCallback<String>) connection -> connection.streamCommands().xGroupCreate(
                    stream.getBytes(StandardCharsets.UTF_8), GROUP, ReadOffset.from("0-0"), true));
        } catch (DataAccessException e) {
            if (!hasRedisError(e, "BUSYGROUP")) throw e;
        }
    }

    void acknowledge(Delivery delivery) {
        redis.execute(ACK, List.of(stream, stream + ":published"), GROUP, delivery.messageId(),
                Long.toString(delivery.itemId()));
    }

    private static boolean hasRedisError(Throwable error, String code) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t.getMessage() != null && t.getMessage().contains(code)) return true;
        }
        return false;
    }

    record Delivery(String messageId, long itemId) {}
}

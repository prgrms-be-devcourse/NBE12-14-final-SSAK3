package com.react.chat.service;

import com.react.chat.config.ChatSendRateLimitProperties;
import com.react.global.exception.BusinessException;
import com.react.global.exception.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * 청중별 채팅 전송 횟수를 토큰 버킷으로 제한한다. 키는 강연방·참여자 단위다.
 * 평소에는 Redis 에서 세고, Redis 를 쓸 수 없으면 같은 규칙을 서버 메모리에서 센다.
 * 서버가 한 대라 메모리로 세도 결과가 같다. Redis 장애 때문에 채팅이 멈추거나 제한이 풀리지 않게 한다.
 */
@Slf4j
@Service
public class ChatSendRateLimitService {

    // 실패한 뒤 이 시간 동안은 Redis 를 부르지 않고 메모리로 센다. 장애 중 매 전송이 Redis 타임아웃을 기다리지 않게 한다.
    private static final long REDIS_RETRY_DELAY_NANOS = TimeUnit.SECONDS.toNanos(5);

    // 1 이면 허용(토큰 차감), 0 이면 거절
    private static final DefaultRedisScript<Long> ACQUIRE_SCRIPT =
            new DefaultRedisScript<>("""
                    local time = redis.call('TIME')
                    local now = tonumber(time[1]) * 1000
                        + math.floor(tonumber(time[2]) / 1000)

                    local capacity = tonumber(ARGV[1])
                    local interval = tonumber(ARGV[2])
                    local maxCredit = capacity * interval

                    local credit = tonumber(
                        redis.call('HGET', KEYS[1], 'credit')
                    ) or maxCredit

                    local updatedAt = tonumber(
                        redis.call('HGET', KEYS[1], 'updatedAt')
                    ) or now

                    credit = math.min(
                        maxCredit, credit + math.max(0, now - updatedAt)
                    )

                    if credit < interval then
                        return 0
                    end

                    redis.call('HSET', KEYS[1],
                        'credit', credit - interval,
                        'updatedAt', math.max(now, updatedAt)
                    )

                    -- 버킷이 다 찰 때까지 보내지 않으면 처음 상태와 같으므로 지운다.
                    redis.call('PEXPIRE', KEYS[1], maxCredit)

                    return 1
                    """, Long.class);

    private final StringRedisTemplate redis;
    private final ChatSendRateLimitProperties properties;
    private final LongSupplier nanoClock;

    // Redis 를 쓸 수 없을 때 쓰는 버킷. 값은 [남은 크레딧(ns), 마지막 갱신 시각(ns)] 이다.
    private final ConcurrentHashMap<String, long[]> localBuckets = new ConcurrentHashMap<>();
    private final AtomicLong lastSweep = new AtomicLong();
    // 0 이면 Redis 정상. 아니면 이 시각(ns)까지 Redis 를 부르지 않는다.
    private volatile long redisRetryAt;

    @Autowired
    public ChatSendRateLimitService(StringRedisTemplate redis, ChatSendRateLimitProperties properties) {
        this(redis, properties, System::nanoTime);
    }

    ChatSendRateLimitService(StringRedisTemplate redis, ChatSendRateLimitProperties properties, LongSupplier nanoClock) {
        this.redis = redis;
        this.properties = properties;
        this.nanoClock = nanoClock;
        this.lastSweep.set(nanoClock.getAsLong());
    }

    /** 허용되면 한 건을 차감하고, 넘으면 CHAT_SEND_RATE_LIMITED 로 거절한다. */
    public void acquire(long roomId, long participantId) {
        if (!properties.enabled()) {
            return;
        }

        String key = properties.keyPrefix() + ":" + roomId + ":" + participantId;
        if (!allowed(key)) {
            throw new BusinessException(ErrorCode.CHAT_SEND_RATE_LIMITED);
        }
    }

    private boolean allowed(String key) {
        long retryAt = redisRetryAt;
        if (retryAt != 0 && nanoClock.getAsLong() - retryAt < 0) {
            return allowedLocally(key);
        }

        try {
            Long result = redis.execute(
                    ACQUIRE_SCRIPT,
                    List.of(key),
                    String.valueOf(properties.capacity()),
                    String.valueOf(properties.refillInterval().toMillis())
            );
            if (redisRetryAt != 0) {
                redisRetryAt = 0;
                localBuckets.clear();
                log.info("채팅 전송 제한 Redis 복구, Redis 로 다시 센다");
            }
            return result == null || result != 0L;
        } catch (DataAccessException e) {
            if (redisRetryAt == 0) {
                log.warn("채팅 전송 제한 Redis 검사 실패, 서버 메모리로 대신 센다");
            }
            redisRetryAt = nanoClock.getAsLong() + REDIS_RETRY_DELAY_NANOS;
            return allowedLocally(key);
        }
    }

    /** Redis 스크립트와 같은 토큰 버킷을 서버 메모리에서 계산한다. */
    private boolean allowedLocally(String key) {
        long now = nanoClock.getAsLong();
        long interval = properties.refillInterval().toNanos();
        long maxCredit = interval * properties.capacity();
        sweep(now, maxCredit);

        boolean[] allowed = new boolean[1];
        localBuckets.compute(key, (ignored, bucket) -> {
            long credit = bucket == null ? maxCredit : Math.min(maxCredit, bucket[0] + Math.max(0, now - bucket[1]));
            if (credit < interval) {
                return bucket;
            }
            allowed[0] = true;
            return new long[]{credit - interval, now};
        });
        return allowed[0];
    }

    // 버킷이 다 찰 만큼 쓰지 않은 항목은 처음 상태와 같으므로 지운다. 한 번 지운 뒤 그만큼 지나야 다시 지운다.
    private void sweep(long now, long maxCredit) {
        long last = lastSweep.get();
        if (now - last < maxCredit || !lastSweep.compareAndSet(last, now)) {
            return;
        }
        localBuckets.entrySet().removeIf(entry -> now - entry.getValue()[1] >= maxCredit);
    }
}

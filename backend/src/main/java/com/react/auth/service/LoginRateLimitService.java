package com.react.auth.service;

import com.react.auth.config.LoginRateLimitProperties;
import com.react.global.exception.BusinessException;
import com.react.global.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class LoginRateLimitService {

    private final StringRedisTemplate redis;
    private final LoginRateLimitProperties properties;

    // 요청 허용 여부 확인 + IP 토큰 차감
    private static final DefaultRedisScript<String> CHECK_SCRIPT =
            new DefaultRedisScript<>("""
                    local time = redis.call('TIME')
                    local now = tonumber(time[1]) * 1000
                        + math.floor(tonumber(time[2]) / 1000)

                    local capacity = tonumber(ARGV[1])
                    local interval = tonumber(ARGV[2])
                    local ipTtl = tonumber(ARGV[3])

                    local maxCredit = capacity * interval

                    local credit = tonumber(
                        redis.call('HGET', KEYS[1], 'credit')
                    ) or maxCredit

                    local updatedAt = tonumber(
                        redis.call('HGET', KEYS[1], 'updatedAt')
                    ) or now

                    local elapsed = math.max(0, now - updatedAt)

                    credit = math.min(
                        maxCredit, credit + elapsed
                    )

                    if credit < interval then
                        return ''
                    end

                    -- 유효한 로그인 요청마다 토큰 차감
                    credit = credit - interval

                    redis.call('HSET', KEYS[1],
                        'credit', credit,
                        'updatedAt', math.max(now, updatedAt)
                    )

                    redis.call('PEXPIRE', KEYS[1], ipTtl)

                    local lockedUntil = tonumber(
                        redis.call('HGET', KEYS[2], 'lockedUntil')
                    ) or 0

                    if lockedUntil > now then
                        return ''
                    end

                    local generation = redis.call(
                        'HGET', KEYS[2], 'generation'
                    )

                    if not generation then
                        generation = ARGV[4]

                        redis.call('HSET', KEYS[2],
                            'generation', generation,
                            'failures', 0,
                            'level', 0,
                            'lockedUntil', 0
                        )

                        -- 아직 인증 실패가 기록되지 않은 임시 상태
                        redis.call('PEXPIRE', KEYS[2], 120000)
                    end

                    return generation
                    """, String.class);

    // 인증 실패 횟수 증가 + 단계별 잠금
    private static final DefaultRedisScript<Long> FAILURE_SCRIPT =
            new DefaultRedisScript<>("""
                    local generation = redis.call(
                        'HGET', KEYS[1], 'generation'
                    )

                    -- 이전 세대의 늦게 도착한 인증 결과는 무시
                    if not generation or generation ~= ARGV[1] then
                        return 0
                    end

                    local time = redis.call('TIME')
                    local now = tonumber(time[1]) * 1000
                        + math.floor(tonumber(time[2]) / 1000)

                    local lockedUntil = tonumber(
                        redis.call('HGET', KEYS[1], 'lockedUntil')
                    ) or 0

                    if lockedUntil > now then
                        return 0
                    end

                    local threshold = tonumber(ARGV[2])
                    local ttl = tonumber(ARGV[3])
                    local maxLevel = tonumber(ARGV[4])

                    local failures = redis.call(
                        'HINCRBY', KEYS[1], 'failures', 1
                    )

                    if failures >= threshold then
                        local level = tonumber(
                            redis.call('HGET', KEYS[1], 'level')
                        ) or 0

                        level = math.min(level + 1, maxLevel)

                        local duration = tonumber(ARGV[5 + level])

                        redis.call('HSET', KEYS[1],
                            'failures', 0,
                            'level', level,
                            'lockedUntil', now + duration,
                            'generation', ARGV[5]
                        )
                    end

                    redis.call('PEXPIRE', KEYS[1], ttl)

                    return 1
                    """, Long.class);

    // 로그인 성공 시 해당 세대의 실패 상태만 삭제
    private static final DefaultRedisScript<Long> SUCCESS_SCRIPT =
            new DefaultRedisScript<>("""
                    local generation = redis.call(
                        'HGET', KEYS[1], 'generation'
                    )

                    if generation and generation == ARGV[1] then
                        return redis.call('DEL', KEYS[1])
                    end

                    return 0
                    """, Long.class);

    public record Attempt(
            String key,
            String generation
    ) {
    }

    public Attempt check(String email, String ip) {

        if (!properties.enabled()) {
            return null;
        }

        if (ip == null || ip.isBlank()) {
            throw new BusinessException(
                    ErrorCode.LOGIN_RATE_LIMIT_UNAVAILABLE
            );
        }

        String normalizedEmail = AuthService.normalizeEmail(email);

        String ipKey = properties.keyPrefix()
                + ":ip:" + hash(ip);

        String pairKey = properties.keyPrefix()
                + ":pair:"
                + hash(normalizedEmail + "\u0000" + ip);

        try {
            String generation = redis.execute(
                    CHECK_SCRIPT,
                    List.of(ipKey, pairKey),
                    String.valueOf(properties.ip().capacity()),
                    String.valueOf(
                            properties.ip().refillInterval().toMillis()
                    ),
                    String.valueOf(properties.ip().ttl().toMillis()),
                    UUID.randomUUID().toString()
            );

            if (generation == null) {
                throw unavailable();
            }

            if (generation.isEmpty()) {
                throw new BusinessException(
                        ErrorCode.TOO_MANY_REQUESTS
                );
            }

            return new Attempt(pairKey, generation);

        } catch (DataAccessException e) {
            log.warn("로그인 요청 제한 Redis 검사 실패");
            throw unavailable();
        }
    }

    public void recordFailure(Attempt attempt) {

        if (attempt == null) {
            return;
        }

        var failure = properties.failure();

        List<String> arguments = new ArrayList<>();

        arguments.add(attempt.generation());
        arguments.add(String.valueOf(failure.threshold()));
        arguments.add(String.valueOf(failure.stateTtl().toMillis()));
        arguments.add(String.valueOf(failure.lockDurations().size()));
        arguments.add(UUID.randomUUID().toString());

        for (Duration duration : failure.lockDurations()) {
            arguments.add(String.valueOf(duration.toMillis()));
        }

        try {
            Long result = redis.execute(
                    FAILURE_SCRIPT,
                    List.of(attempt.key()),
                    arguments.toArray()
            );

            if (result == null) {
                throw unavailable();
            }

        } catch (DataAccessException e) {
            log.warn("로그인 실패 기록 Redis 처리 실패");
            throw unavailable();
        }
    }

    public void recordSuccess(Attempt attempt) {

        if (attempt == null) {
            return;
        }

        try {
            Long result = redis.execute(
                    SUCCESS_SCRIPT,
                    List.of(attempt.key()),
                    attempt.generation()
            );

            if (result == null) {
                log.warn("로그인 성공 상태 초기화 결과 없음");
            }

        } catch (DataAccessException e) {
            // 이미 성공한 로그인은 Redis 장애 때문에 실패시키지 않는다.
            log.warn("로그인 성공 후 Redis 상태 초기화 실패");
        }
    }

    private BusinessException unavailable() {
        return new BusinessException(
                ErrorCode.LOGIN_RATE_LIMIT_UNAVAILABLE
        );
    }

    private String hash(String value) {
        try {
            MessageDigest digest =
                    MessageDigest.getInstance("SHA-256");

            return HexFormat.of().formatHex(
                    digest.digest(
                            value.getBytes(StandardCharsets.UTF_8)
                    )
            );

        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(
                    "SHA-256을 사용할 수 없습니다.", e
            );
        }
    }
}

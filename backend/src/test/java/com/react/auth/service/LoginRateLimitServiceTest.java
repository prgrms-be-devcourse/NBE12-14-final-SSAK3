package com.react.auth.service;

import com.react.auth.config.LoginRateLimitProperties;
import com.react.global.exception.BusinessException;
import com.react.global.exception.ErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.context.ActiveProfiles;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class LoginRateLimitServiceTest {

    @Autowired
    StringRedisTemplate redis;

    private final String prefix =
            "test:auth:login:" + UUID.randomUUID();

    private static final String EMAIL = "test@example.com";
    private static final String IP = "192.0.2.10";

    private LoginRateLimitProperties properties(int capacity) {
        return new LoginRateLimitProperties(
                true,
                prefix,
                new LoginRateLimitProperties.Ip(
                        capacity,
                        Duration.ofMinutes(1),
                        Duration.ofHours(2)
                ),
                new LoginRateLimitProperties.Failure(
                        5,
                        List.of(
                                Duration.ofMinutes(5),
                                Duration.ofMinutes(10),
                                Duration.ofHours(1),
                                Duration.ofHours(24)
                        ),
                        Duration.ofDays(30)
                )
        );
    }

    private LoginRateLimitService service(int capacity) {
        return new LoginRateLimitService(
                redis,
                properties(capacity)
        );
    }

    @AfterEach
    void cleanup() {
        var keys = redis.keys(prefix + ":*");

        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
    }

    @Test
    void IP_토큰이_소진되면_다른_이메일도_제한된다() {

        var service = service(15);

        for (int i = 0; i < 15; i++) {
            service.check("user" + i + "@example.com", IP);
        }

        assertLimited(() ->
                service.check("another@example.com", IP)
        );
    }

    @Test
    void IP가_다르면_독립적인_토큰을_사용한다() {

        var service = service(1);

        service.check(EMAIL, IP);

        assertLimited(() -> service.check(EMAIL, IP));

        assertThat(
                service.check(EMAIL, "192.0.2.11")
        ).isNotNull();
    }

    @Test
    void 잠금은_5분_10분_1시간_24시간_순서로_증가한다() {

        var service = service(100);

        List<Duration> expected = List.of(
                Duration.ofMinutes(5),
                Duration.ofMinutes(10),
                Duration.ofHours(1),
                Duration.ofHours(24),
                Duration.ofHours(24)
        );

        for (int round = 0; round < expected.size(); round++) {

            LoginRateLimitService.Attempt attempt = null;

            for (int i = 0; i < 5; i++) {
                attempt = service.check(EMAIL, IP);
                service.recordFailure(attempt);
            }

            assertThat(attempt).isNotNull();

            String key = attempt.key();

            assertLimited(() -> service.check(EMAIL, IP));

            assertThat(redis.opsForHash().get(key, "level"))
                    .isEqualTo(
                            String.valueOf(Math.min(round + 1, 4))
                    );

            assertThat(redis.opsForHash().get(key, "failures"))
                    .isEqualTo("0");

            long lockedUntil = Long.parseLong(
                    redis.opsForHash()
                            .get(key, "lockedUntil")
                            .toString()
            );

            long remaining =
                    lockedUntil - System.currentTimeMillis();

            long duration = expected.get(round).toMillis();

            assertThat(remaining)
                    .isBetween(duration - 10000, duration + 10000);

            // 실제로 몇 시간을 기다리지 않고 잠금 만료를 재현
            redis.opsForHash().put(key, "lockedUntil", "0");
        }
    }

    @Test
    void 로그인_성공시_해당_실패_상태가_삭제된다() {

        var service = service(15);

        for (int i = 0; i < 4; i++) {
            service.recordFailure(
                    service.check(EMAIL, IP)
            );
        }

        var attempt = service.check(EMAIL, IP);

        service.recordSuccess(attempt);

        assertThat(redis.hasKey(attempt.key())).isFalse();

        var next = service.check(EMAIL, IP);

        service.recordFailure(next);

        assertThat(
                redis.opsForHash().get(next.key(), "failures")
        ).isEqualTo("1");
    }

    @Test
    void 잠금_이전의_늦은_실패가_다음_단계를_변경하지_않는다() {

        var service = service(100);

        var oldAttempt = service.check(EMAIL, IP);

        for (int i = 0; i < 5; i++) {
            service.recordFailure(
                    service.check(EMAIL, IP)
            );
        }

        String key = oldAttempt.key();

        Object lockedUntil =
                redis.opsForHash().get(key, "lockedUntil");

        service.recordFailure(oldAttempt);
        service.recordSuccess(oldAttempt);

        assertThat(
                redis.opsForHash().get(key, "level")
        ).isEqualTo("1");

        assertThat(
                redis.opsForHash().get(key, "lockedUntil")
        ).isEqualTo(lockedUntil);

        assertThat(
                redis.opsForHash().get(key, "failures")
        ).isEqualTo("0");
    }

    @Test
    void 동시_요청에서도_토큰_수보다_많이_허용하지_않는다()
            throws Exception {

        var service = service(15);

        List<Callable<Boolean>> tasks = new ArrayList<>();

        for (int i = 0; i < 40; i++) {

            final int index = i;

            tasks.add(() -> {
                try {
                    service.check(
                            "user" + index + "@example.com",
                            IP
                    );

                    return true;

                } catch (BusinessException e) {

                    assertThat(e.getErrorCode())
                            .isEqualTo(ErrorCode.TOO_MANY_REQUESTS);

                    return false;
                }
            });
        }

        try (var executor = Executors.newFixedThreadPool(20)) {

            var results = executor.invokeAll(tasks);

            int allowed = 0;

            for (var result : results) {
                if (result.get()) {
                    allowed++;
                }
            }

            assertThat(allowed).isEqualTo(15);
        }
    }

    @Test
    void Redis_장애시_인증_요청을_허용하지_않는다() {

        StringRedisTemplate unavailableRedis =
                new StringRedisTemplate() {

                    @Override
                    public <T> T execute(
                            RedisScript<T> script,
                            List<String> keys,
                            Object... args
                    ) {
                        throw new RedisConnectionFailureException(
                                "Redis unavailable"
                        );
                    }
                };

        var service = new LoginRateLimitService(
                unavailableRedis,
                properties(15)
        );

        assertThatThrownBy(() -> service.check(EMAIL, IP))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        e -> assertThat(e.getErrorCode())
                                .isEqualTo(
                                        ErrorCode.LOGIN_RATE_LIMIT_UNAVAILABLE
                                )
                );
    }

    @Test
    void 토큰이_소진되어도_충전_시간이_지나면_요청할_수_있다() {

        var settings = new LoginRateLimitProperties(
                true,
                prefix,
                new LoginRateLimitProperties.Ip(
                        1,
                        Duration.ofSeconds(2),
                        Duration.ofSeconds(60)
                ),
                properties(15).failure()
        );

        var service = new LoginRateLimitService(redis, settings);

        service.check(EMAIL, IP);

        assertLimited(() -> service.check(EMAIL, IP));

        org.awaitility.Awaitility.await()
                .atMost(Duration.ofSeconds(5))
                .pollInterval(Duration.ofMillis(100))
                .until(() -> {
                    try {
                        service.check(EMAIL, IP);
                        return true;
                    } catch (BusinessException e) {
                        assertThat(e.getErrorCode())
                                .isEqualTo(ErrorCode.TOO_MANY_REQUESTS);
                        return false;
                    }
                });
    }

    @Test
    void IP_상태에_TTL이_설정되고_만료되면_초기화된다() {

        var service = service(1);

        service.check(EMAIL, IP);

        var keys = redis.keys(prefix + ":ip:*");

        assertThat(keys).hasSize(1);

        String key = keys.iterator().next();

        assertThat(redis.getExpire(key)).isPositive();

        redis.expire(key, Duration.ofMillis(100));

        org.awaitility.Awaitility.await()
                .atMost(Duration.ofSeconds(3))
                .until(() -> Boolean.FALSE.equals(redis.hasKey(key)));

        assertThat(service.check(EMAIL, IP)).isNotNull();
    }

    @Test
    void 실패_상태가_만료되면_실패_횟수가_초기화된다() {

        var service = service(15);

        var attempt = service.check(EMAIL, IP);

        service.recordFailure(attempt);

        assertThat(redis.getExpire(attempt.key()))
                .isBetween(
                        Duration.ofDays(30).toSeconds() - 5,
                        Duration.ofDays(30).toSeconds()
                );

        redis.expire(attempt.key(), Duration.ofMillis(100));

        org.awaitility.Awaitility.await()
                .atMost(Duration.ofSeconds(3))
                .until(() ->
                        Boolean.FALSE.equals(redis.hasKey(attempt.key()))
                );

        var next = service.check(EMAIL, IP);

        service.recordFailure(next);

        assertThat(redis.opsForHash().get(next.key(), "failures"))
                .isEqualTo("1");

        assertThat(redis.opsForHash().get(next.key(), "level"))
                .isEqualTo("0");

        assertThat(next.generation())
                .isNotEqualTo(attempt.generation());
    }

    @Test
    void 잠금_중_반복_요청이_잠금_시간을_연장하지_않는다() {

        var service = service(100);

        LoginRateLimitService.Attempt attempt = null;

        for (int i = 0; i < 5; i++) {
            attempt = service.check(EMAIL, IP);
            service.recordFailure(attempt);
        }

        String key = attempt.key();

        Object lockedUntil =
                redis.opsForHash().get(key, "lockedUntil");

        for (int i = 0; i < 10; i++) {
            assertLimited(() -> service.check(EMAIL, IP));
        }

        assertThat(redis.opsForHash().get(key, "lockedUntil"))
                .isEqualTo(lockedUntil);

        assertThat(redis.opsForHash().get(key, "level"))
                .isEqualTo("1");

        assertThat(redis.opsForHash().get(key, "failures"))
                .isEqualTo("0");
    }

    @Test
    void Redis_장애시_실패_기록은_503으로_처리한다() {

        var unavailableRedis = org.mockito.Mockito.mock(
                StringRedisTemplate.class
        );

        org.mockito.Mockito.when(
                unavailableRedis.execute(
                        org.mockito.ArgumentMatchers
                                .<RedisScript<Long>>any(),
                        org.mockito.ArgumentMatchers.anyList(),
                        org.mockito.ArgumentMatchers.any(Object[].class)
                )
        ).thenThrow(
                new RedisConnectionFailureException("Redis unavailable")
        );

        var service = new LoginRateLimitService(
                unavailableRedis,
                properties(15)
        );

        var attempt = new LoginRateLimitService.Attempt(
                "test-key",
                "test-generation"
        );

        assertThatThrownBy(() -> service.recordFailure(attempt))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        e -> assertThat(e.getErrorCode())
                                .isEqualTo(
                                        ErrorCode.LOGIN_RATE_LIMIT_UNAVAILABLE
                                )
                );
    }

    @Test
    void Redis_장애시_성공_기록_실패가_로그인_성공을_막지_않는다() {

        var unavailableRedis = org.mockito.Mockito.mock(
                StringRedisTemplate.class
        );

        org.mockito.Mockito.when(
                unavailableRedis.execute(
                        org.mockito.ArgumentMatchers
                                .<RedisScript<Long>>any(),
                        org.mockito.ArgumentMatchers.anyList(),
                        org.mockito.ArgumentMatchers.any(Object[].class)
                )
        ).thenThrow(
                new RedisConnectionFailureException("Redis unavailable")
        );

        var service = new LoginRateLimitService(
                unavailableRedis,
                properties(15)
        );

        var attempt = new LoginRateLimitService.Attempt(
                "test-key",
                "test-generation"
        );

        assertThatCode(() -> service.recordSuccess(attempt))
                .doesNotThrowAnyException();
    }

    private void assertLimited(Runnable action) {

        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        e -> assertThat(e.getErrorCode())
                                .isEqualTo(ErrorCode.TOO_MANY_REQUESTS)
                );
    }
}

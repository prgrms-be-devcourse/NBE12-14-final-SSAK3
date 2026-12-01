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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

@SpringBootTest
@ActiveProfiles("test")
class LoginRateLimitServiceTest {

    @Autowired
    private StringRedisTemplate redis;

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
                                Duration.ofHours(1)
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

            assertThat(
                    service.check(
                            "test" + i + "@example.com",
                            IP
                    )
            ).isNotNull();
        }

        assertLimited(() ->
                service.check("another@example.com", IP)
        );
    }

    @Test
    void IP가_다르면_독립적인_토큰을_사용한다() {

        var service = service(1);

        assertThat(service.check(EMAIL, IP))
                .isNotNull();

        assertLimited(() ->
                service.check(EMAIL, IP)
        );

        assertThat(
                service.check(EMAIL, "192.0.2.20")
        ).isNotNull();
    }

    @Test
    void 잠금은_5분_10분_1시간_순서로_증가하고_최대_1시간으로_제한된다() {

        var service = service(100);

        List<Duration> expectedDurations = List.of(
                Duration.ofMinutes(5),
                Duration.ofMinutes(10),
                Duration.ofHours(1),
                Duration.ofHours(1),
                Duration.ofHours(1)
        );

        for (int round = 0;
             round < expectedDurations.size();
             round++) {

            LoginRateLimitService.Attempt attempt = null;

            for (int i = 0; i < 5; i++) {

                attempt = service.check(EMAIL, IP);

                service.recordFailure(attempt);
            }

            String key = attempt.key();

            assertLimited(() ->
                    service.check(EMAIL, IP)
            );

            // 최대 잠금 단계는 3단계
            int expectedLevel = Math.min(round + 1, 3);

            assertThat(
                    redis.opsForHash().get(key, "level")
            ).isEqualTo(String.valueOf(expectedLevel));

            assertThat(
                    redis.opsForHash().get(key, "failures")
            ).isEqualTo("0");

            long lockedUntil = Long.parseLong(
                    redis.opsForHash()
                            .get(key, "lockedUntil")
                            .toString()
            );

            long remaining =
                    lockedUntil - System.currentTimeMillis();

            long expectedMillis =
                    expectedDurations.get(round).toMillis();

            assertThat(remaining)
                    .isBetween(
                            expectedMillis - 10_000L,
                            expectedMillis + 10_000L
                    );

            // 실제 잠금 시간이 지나기를 기다리지 않고
            // 다음 단계의 실패를 검증한다.
            redis.opsForHash()
                    .put(key, "lockedUntil", "0");
        }
    }

    @Test
    void 로그인_성공시_해당_실패_상태가_삭제된다() {

        var service = service(15);

        for (int i = 0; i < 4; i++) {

            var attempt = service.check(EMAIL, IP);

            service.recordFailure(attempt);
        }

        var successAttempt = service.check(EMAIL, IP);

        service.recordSuccess(successAttempt);

        assertThat(redis.hasKey(successAttempt.key()))
                .isFalse();

        var nextAttempt = service.check(EMAIL, IP);

        service.recordFailure(nextAttempt);

        assertThat(
                redis.opsForHash()
                        .get(nextAttempt.key(), "failures")
        ).isEqualTo("1");

        assertThat(
                redis.opsForHash()
                        .get(nextAttempt.key(), "level")
        ).isEqualTo("0");
    }

    @Test
    void 잠금_이전의_늦은_실패가_다음_단계를_변경하지_않는다() {

        var service = service(100);

        var oldAttempt = service.check(EMAIL, IP);

        LoginRateLimitService.Attempt attempt = null;

        for (int i = 0; i < 5; i++) {

            attempt = service.check(EMAIL, IP);

            service.recordFailure(attempt);
        }

        String key = attempt.key();

        Object lockedUntil =
                redis.opsForHash().get(key, "lockedUntil");

        // 잠금 이전에 허용됐던 요청의 결과가
        // 늦게 도착하는 상황
        service.recordFailure(oldAttempt);
        service.recordSuccess(oldAttempt);

        assertThat(redis.hasKey(key))
                .isTrue();

        assertThat(
                redis.opsForHash().get(key, "level")
        ).isEqualTo("1");

        assertThat(
                redis.opsForHash().get(key, "failures")
        ).isEqualTo("0");

        assertThat(
                redis.opsForHash().get(key, "lockedUntil")
        ).isEqualTo(lockedUntil);
    }

    @Test
    void 동시_요청에서도_토큰_수보다_많이_허용하지_않는다()
            throws Exception {

        var service = service(15);

        var executor = Executors.newFixedThreadPool(20);

        try {

            List<Callable<Boolean>> tasks =
                    new ArrayList<>();

            for (int i = 0; i < 40; i++) {

                String email =
                        "concurrent" + i + "@example.com";

                tasks.add(() -> {

                    try {

                        service.check(email, IP);

                        return true;

                    } catch (BusinessException e) {

                        assertThat(e.getErrorCode())
                                .isEqualTo(
                                        ErrorCode.TOO_MANY_REQUESTS
                                );

                        return false;
                    }
                });
            }

            var results = executor.invokeAll(tasks);

            long accepted = 0;

            for (var result : results) {

                if (result.get()) {
                    accepted++;
                }
            }

            assertThat(accepted)
                    .isEqualTo(15);

        } finally {

            executor.shutdownNow();
        }
    }

    @Test
    void Redis_장애시_인증_요청을_허용하지_않는다() {

        var service = new LoginRateLimitService(
                unavailableRedis(),
                properties(15)
        );

        assertThatThrownBy(() ->
                service.check(EMAIL, IP)
        ).isInstanceOfSatisfying(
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

        var service = new LoginRateLimitService(
                redis,
                settings
        );

        service.check(EMAIL, IP);

        assertLimited(() ->
                service.check(EMAIL, IP)
        );

        await()
                .atMost(Duration.ofSeconds(5))
                .pollInterval(Duration.ofMillis(100))
                .until(() -> {

                    try {

                        service.check(EMAIL, IP);

                        return true;

                    } catch (BusinessException e) {

                        assertThat(e.getErrorCode())
                                .isEqualTo(
                                        ErrorCode.TOO_MANY_REQUESTS
                                );

                        return false;
                    }
                });
    }

    @Test
    void IP_상태에_TTL이_설정되고_만료되면_초기화된다() {

        var settings = new LoginRateLimitProperties(
                true,
                prefix,
                new LoginRateLimitProperties.Ip(
                        1,
                        Duration.ofMinutes(1),
                        Duration.ofSeconds(60)
                ),
                properties(15).failure()
        );

        var service = new LoginRateLimitService(
                redis,
                settings
        );

        service.check(EMAIL, IP);

        var keys = redis.keys(prefix + ":ip:*");

        assertThat(keys)
                .hasSize(1);

        String key = keys.iterator().next();

        assertThat(redis.getExpire(key))
                .isBetween(55L, 60L);

        assertLimited(() ->
                service.check(EMAIL, IP)
        );

        // 만료 시간을 단축하여 실제 Redis 만료 동작 확인
        redis.expire(key, Duration.ofMillis(100));

        await()
                .atMost(Duration.ofSeconds(3))
                .until(() ->
                        Boolean.FALSE.equals(redis.hasKey(key))
                );

        assertThat(service.check(EMAIL, IP))
                .isNotNull();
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

        redis.expire(
                attempt.key(),
                Duration.ofMillis(100)
        );

        await()
                .atMost(Duration.ofSeconds(3))
                .until(() ->
                        Boolean.FALSE.equals(
                                redis.hasKey(attempt.key())
                        )
                );

        var next = service.check(EMAIL, IP);

        service.recordFailure(next);

        assertThat(
                redis.opsForHash()
                        .get(next.key(), "failures")
        ).isEqualTo("1");

        assertThat(
                redis.opsForHash()
                        .get(next.key(), "level")
        ).isEqualTo("0");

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

            assertLimited(() ->
                    service.check(EMAIL, IP)
            );
        }

        assertThat(
                redis.opsForHash().get(key, "lockedUntil")
        ).isEqualTo(lockedUntil);

        assertThat(
                redis.opsForHash().get(key, "level")
        ).isEqualTo("1");

        assertThat(
                redis.opsForHash().get(key, "failures")
        ).isEqualTo("0");
    }

    @Test
    void Redis_장애시_실패_기록은_503으로_처리한다() {

        var service = new LoginRateLimitService(
                unavailableRedis(),
                properties(15)
        );

        var attempt = new LoginRateLimitService.Attempt(
                "test-key",
                "test-generation"
        );

        assertThatThrownBy(() ->
                service.recordFailure(attempt)
        ).isInstanceOfSatisfying(
                BusinessException.class,
                e -> assertThat(e.getErrorCode())
                        .isEqualTo(
                                ErrorCode.LOGIN_RATE_LIMIT_UNAVAILABLE
                        )
        );
    }

    @Test
    void Redis_장애시_성공_기록_실패가_로그인_성공을_막지_않는다() {

        var service = new LoginRateLimitService(
                unavailableRedis(),
                properties(15)
        );

        var attempt = new LoginRateLimitService.Attempt(
                "test-key",
                "test-generation"
        );

        assertThatCode(() ->
                service.recordSuccess(attempt)
        ).doesNotThrowAnyException();
    }

    private StringRedisTemplate unavailableRedis() {

        return new StringRedisTemplate() {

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
    }

    private void assertLimited(Runnable action) {

        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        e -> assertThat(e.getErrorCode())
                                .isEqualTo(
                                        ErrorCode.TOO_MANY_REQUESTS
                                )
                );
    }
}

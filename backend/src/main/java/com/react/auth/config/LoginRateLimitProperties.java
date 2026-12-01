package com.react.auth.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.List;

@ConfigurationProperties(prefix = "app.auth.login-rate-limit")
public record LoginRateLimitProperties(
        boolean enabled,
        String keyPrefix,
        Ip ip,
        Failure failure
) {

    public LoginRateLimitProperties {
        if (keyPrefix == null || keyPrefix.isBlank()) {
            throw new IllegalArgumentException(
                    "Redis key prefix가 필요합니다."
            );
        }
    }

    public record Ip(
            int capacity,
            Duration refillInterval,
            Duration ttl
    ) {
        public Ip {
            if (capacity <= 0
                    || refillInterval.toMillis() <= 0
                    || ttl.compareTo(
                    refillInterval.multipliedBy(capacity)
            ) < 0) {

                throw new IllegalArgumentException(
                        "IP 요청 제한 설정이 올바르지 않습니다."
                );
            }
        }
    }

    public record Failure(
            int threshold,
            List<Duration> lockDurations,
            Duration stateTtl
    ) {
        public Failure {
            if (threshold <= 0
                    || lockDurations == null
                    || lockDurations.isEmpty()
                    || stateTtl.isNegative()
                    || stateTtl.isZero()) {

                throw new IllegalArgumentException(
                        "로그인 실패 제한 설정이 올바르지 않습니다."
                );
            }

            for (Duration duration : lockDurations) {
                if (duration.toMillis() <= 0
                        || duration.compareTo(stateTtl) >= 0) {

                    throw new IllegalArgumentException(
                            "잠금 시간이 올바르지 않습니다."
                    );
                }
            }

            lockDurations = List.copyOf(lockDurations);
        }
    }
}

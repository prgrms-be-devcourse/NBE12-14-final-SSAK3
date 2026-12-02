package com.react.chat.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 청중 한 명이 채팅을 보낼 수 있는 횟수 제한.
 * capacity 건까지 한 번에 보낼 수 있고, refillInterval 마다 한 건씩 다시 보낼 수 있게 된다.
 */
@ConfigurationProperties(prefix = "app.chat.send-rate-limit")
public record ChatSendRateLimitProperties(
        boolean enabled,
        String keyPrefix,
        int capacity,
        Duration refillInterval
) {

    public ChatSendRateLimitProperties {
        if (keyPrefix == null || keyPrefix.isBlank()) {
            throw new IllegalArgumentException("Redis key prefix가 필요합니다.");
        }
        if (capacity <= 0 || refillInterval == null || refillInterval.toMillis() <= 0) {
            throw new IllegalArgumentException("채팅 전송 제한 설정이 올바르지 않습니다.");
        }
    }
}

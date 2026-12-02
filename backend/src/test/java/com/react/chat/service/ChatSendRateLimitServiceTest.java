package com.react.chat.service;

import com.react.chat.config.ChatSendRateLimitProperties;
import com.react.global.exception.BusinessException;
import com.react.global.exception.ErrorCode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.context.ActiveProfiles;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

@SpringBootTest
@ActiveProfiles("test")
class ChatSendRateLimitServiceTest {

    @Autowired
    private StringRedisTemplate redis;

    private final String prefix = "test:chat:send:" + UUID.randomUUID();

    private ChatSendRateLimitService service(int capacity, Duration refillInterval) {
        return new ChatSendRateLimitService(redis,
                new ChatSendRateLimitProperties(true, prefix, capacity, refillInterval));
    }

    @Test
    void 한도까지는_허용하고_넘으면_거절한다() {
        ChatSendRateLimitService service = service(3, Duration.ofHours(1));

        for (int i = 0; i < 3; i++) {
            service.acquire(1L, 10L);
        }

        assertThatThrownBy(() -> service.acquire(1L, 10L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.CHAT_SEND_RATE_LIMITED);
    }

    @Test
    void 강연방과_청중이_다르면_따로_센다() {
        ChatSendRateLimitService service = service(1, Duration.ofHours(1));

        service.acquire(1L, 10L);

        assertThatCode(() -> service.acquire(1L, 11L)).doesNotThrowAnyException();
        assertThatCode(() -> service.acquire(2L, 10L)).doesNotThrowAnyException();
    }

    @Test
    void 시간이_지나면_다시_보낼_수_있다() {
        ChatSendRateLimitService service = service(1, Duration.ofMillis(200));
        service.acquire(1L, 10L);
        assertThatThrownBy(() -> service.acquire(1L, 10L)).isInstanceOf(BusinessException.class);

        await().atMost(Duration.ofSeconds(2))
                .untilAsserted(() -> assertThatCode(() -> service.acquire(1L, 10L)).doesNotThrowAnyException());
    }

    @Test
    void 키는_버킷이_다_찰_시간이_지나면_사라진다() {
        service(2, Duration.ofSeconds(30)).acquire(1L, 10L);

        Long ttl = redis.getExpire(prefix + ":1:10");
        assertThat(ttl).isBetween(1L, 60L);
    }

    @Test
    void 꺼져_있으면_제한하지_않는다() {
        ChatSendRateLimitService service = new ChatSendRateLimitService(redis,
                new ChatSendRateLimitProperties(false, prefix, 1, Duration.ofHours(1)));

        for (int i = 0; i < 5; i++) {
            service.acquire(1L, 10L);
        }
        assertThat(redis.hasKey(prefix + ":1:10")).isFalse();
    }

    @Test
    void Redis_를_쓸_수_없으면_메모리로_같은_한도를_적용한다() {
        FlakyRedis flaky = new FlakyRedis(redis);
        flaky.down = true;
        AtomicLong clock = new AtomicLong();
        ChatSendRateLimitService service = new ChatSendRateLimitService(flaky,
                new ChatSendRateLimitProperties(true, prefix, 2, Duration.ofSeconds(2)), clock::get);

        service.acquire(1L, 10L);
        service.acquire(1L, 10L);
        assertLimited(() -> service.acquire(1L, 10L));
        // 다른 청중은 따로 센다.
        assertThatCode(() -> service.acquire(1L, 11L)).doesNotThrowAnyException();

        // 2초가 지나면 한 건을 다시 보낼 수 있다.
        clock.addAndGet(Duration.ofSeconds(2).toNanos());
        assertThatCode(() -> service.acquire(1L, 10L)).doesNotThrowAnyException();
        assertLimited(() -> service.acquire(1L, 10L));
    }

    @Test
    void Redis_가_실패한_뒤_잠시는_Redis_를_부르지_않는다() {
        FlakyRedis flaky = new FlakyRedis(redis);
        flaky.down = true;
        AtomicLong clock = new AtomicLong();
        ChatSendRateLimitService service = new ChatSendRateLimitService(flaky,
                new ChatSendRateLimitProperties(true, prefix, 10, Duration.ofSeconds(1)), clock::get);

        service.acquire(1L, 10L);
        service.acquire(1L, 10L);
        service.acquire(1L, 10L);
        assertThat(flaky.calls).isEqualTo(1);

        // 5초가 지나면 다시 Redis 를 시도하고, 살아 있으면 Redis 로 센다.
        flaky.down = false;
        clock.addAndGet(Duration.ofSeconds(5).toNanos());
        service.acquire(1L, 10L);
        assertThat(flaky.calls).isEqualTo(2);
        assertThat(redis.hasKey(prefix + ":1:10")).isTrue();
    }

    @Test
    void 메모리_버킷은_다_찰_시간이_지나면_정리된다() throws Exception {
        FlakyRedis flaky = new FlakyRedis(redis);
        flaky.down = true;
        AtomicLong clock = new AtomicLong();
        ChatSendRateLimitService service = new ChatSendRateLimitService(flaky,
                new ChatSendRateLimitProperties(true, prefix, 2, Duration.ofSeconds(1)), clock::get);

        service.acquire(1L, 10L);
        service.acquire(1L, 11L);
        assertThat(localBuckets(service)).hasSize(2);

        clock.addAndGet(Duration.ofSeconds(2).toNanos());
        service.acquire(1L, 12L);
        assertThat(localBuckets(service).keySet()).containsExactly(prefix + ":1:12");
    }

    private static void assertLimited(Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.CHAT_SEND_RATE_LIMITED);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, ?> localBuckets(ChatSendRateLimitService service) throws Exception {
        Field field = ChatSendRateLimitService.class.getDeclaredField("localBuckets");
        field.setAccessible(true);
        return (Map<String, ?>) field.get(service);
    }

    /** down 이면 Redis 장애처럼 예외를 던지고, 아니면 실제 Redis 로 넘긴다. 스크립트 호출 수를 센다. */
    private static final class FlakyRedis extends StringRedisTemplate {
        private final StringRedisTemplate delegate;
        private volatile boolean down;
        private int calls;

        private FlakyRedis(StringRedisTemplate delegate) {
            this.delegate = delegate;
        }

        @Override
        public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
            calls++;
            if (down) {
                throw new RedisConnectionFailureException("Redis unavailable");
            }
            return delegate.execute(script, keys, args);
        }
    }
}

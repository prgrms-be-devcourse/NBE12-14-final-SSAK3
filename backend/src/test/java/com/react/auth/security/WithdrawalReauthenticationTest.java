package com.react.auth.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;

import java.time.Instant;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

class WithdrawalReauthenticationTest {
    @Test
    void grantExpiresAfterFiveMinutesAndNeverSurvivesSessionRotation() {
        var session = new MockHttpSession();
        WithdrawalReauthentication.grant(session, 7, "naver", Instant.now().minusSeconds(300));
        assertThat(WithdrawalReauthentication.verified(session, 7, "naver")).isFalse();
        WithdrawalReauthentication.grant(session, 7, "naver", Instant.now().minusSeconds(240));
        assertThat(WithdrawalReauthentication.verified(session, 7, "naver")).isTrue();
        session.changeSessionId();
        assertThat(WithdrawalReauthentication.consume(session, 7, "naver")).isFalse();
    }

    @Test
    void onlyTheSameUserProviderAndSessionCanConsumeOnce() throws Exception {
        var session = new MockHttpSession();
        WithdrawalReauthentication.grant(session, 7, "google");
        assertThat(WithdrawalReauthentication.consume(session, 7, "naver")).isFalse();
        assertThat(WithdrawalReauthentication.consume(session, 8, "google")).isFalse();
        assertThat(WithdrawalReauthentication.consume(new MockHttpSession(), 7, "google")).isFalse();
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<Boolean> consume = () -> WithdrawalReauthentication.consume(session, 7, "google");
            var first = pool.submit(consume);
            var second = pool.submit(consume);
            assertThat(new boolean[]{first.get(), second.get()}).containsExactlyInAnyOrder(true, false);
        }
        assertThat(WithdrawalReauthentication.verified(session, 7, "google")).isFalse();
        session.invalidate();
        assertThat(WithdrawalReauthentication.consume(session, 7, "google")).isFalse();
    }
}

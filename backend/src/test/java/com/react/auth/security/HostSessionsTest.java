package com.react.auth.security;

import com.react.auth.event.AccountWithdrawn;
import com.react.auth.repository.UserRepository;
import com.react.global.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class HostSessionsTest {
    private final UserRepository users = mock(UserRepository.class);
    private final HostSessions sessions = new HostSessions(users);

    @Test
    void 다른_계정으로_전환한_세션을_보존하고_삭제된_ID로_새_세션을_만들지_않는다() {
        when(users.existsById(1L)).thenReturn(true);
        when(users.existsById(2L)).thenReturn(true);
        var first = new MockHttpSession();
        var second = new MockHttpSession();
        sessions.bind(first, 1);
        sessions.bind(second, 1);
        sessions.bind(second, 2);
        when(users.existsById(1L)).thenReturn(false);
        sessions.revoke(new AccountWithdrawn(1, List.of()));
        assertThat(first.isInvalid()).isTrue();
        assertThat(second.isInvalid()).isFalse();

        var lateLogin = new MockHttpSession();
        assertThatThrownBy(() -> sessions.bind(lateLogin, 1)).isInstanceOf(BusinessException.class);
        assertThat(lateLogin.getAttribute(HostSessions.ATTRIBUTE)).isNull();
    }
}

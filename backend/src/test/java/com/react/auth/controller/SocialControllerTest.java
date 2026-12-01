package com.react.auth.controller;

import com.react.auth.dto.LoginResponse;
import com.react.auth.dto.SocialSignupRequest;
import com.react.auth.repository.UserRepository;
import com.react.auth.security.HostLogin;
import com.react.auth.security.HostSessions;
import com.react.auth.service.SocialAccountService;
import com.react.auth.service.SocialProviderClient;
import com.react.auth.service.SocialProviderClient.Profile;
import com.react.global.exception.BusinessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;

import static com.react.auth.service.SocialProviderClient.Provider.GOOGLE;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SocialControllerTest {
    private final SocialProviderClient providers = mock(SocialProviderClient.class);
    private final SocialAccountService accounts = mock(SocialAccountService.class);
    private final UserRepository users = mock(UserRepository.class);
    private final Clock clock = mock(Clock.class);
    private final Instant startTime = Instant.parse("2026-11-30T00:00:00Z");
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final MockHttpServletResponse response = new MockHttpServletResponse();
    private final SocialController controller = new SocialController(providers, accounts,
            new HostLogin(new HostSessions(users), new HttpSessionSecurityContextRepository()), clock);
    private final Profile profile = new Profile(GOOGLE, "provider-sub", "강연자", "mail@example.com");
    private final LoginResponse account = new LoginResponse(7L, "mail@example.com", "강연자", true);

    @BeforeEach
    void setUp() {
        when(clock.instant()).thenReturn(startTime);
        when(providers.configured(GOOGLE)).thenReturn(true);
        when(providers.authorization(eq(GOOGLE), anyString(), anyString())).thenAnswer(call ->
                URI.create("https://accounts.google.com/?state=" + call.<String>getArgument(1)));
        when(providers.exchange(eq(GOOGLE), eq("test-code"), anyString(), anyString())).thenReturn(profile);
        when(users.existsById(7L)).thenReturn(true);
    }

    @AfterEach
    void clearContext() { SecurityContextHolder.clearContext(); }

    @Test
    void existingIdentityReceivesRotatedHostSessionAndSafeReturnPath() {
        when(accounts.find(profile)).thenReturn(Optional.of(account));
        String state = start("//external.example/path");
        String anonymousId = request.getSession().getId();
        assertThat(callback(state)).isEqualTo("/host/rooms");
        assertThat(request.getSession().getId()).isNotEqualTo(anonymousId);
        assertThat(request.getSession().getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY)).isNotNull();
        assertThat(SecurityContextHolder.getContext().getAuthentication().getName()).isEqualTo(account.email());
        assertThat(callback(state)).isEqualTo("/login?socialError=expired");
        verify(providers, times(1)).exchange(eq(GOOGLE), anyString(), anyString(), anyString());
    }

    @Test
    void firstLoginBindsRegistrationToPendingProfileAndConsumesItOnlyAfterSuccess() {
        String oldState = start("/host/profile");
        assertThat(callback(oldState)).isEqualTo("/social-signup");
        var old = pending();
        assertThat(old.provider()).isEqualTo("google");
        assertThat(old.email()).isEqualTo(profile.email());
        String newState = start("/host/rooms/42/report");
        assertThat(callback(newState)).isEqualTo("/social-signup");
        assertThatThrownBy(() -> complete(old.pendingToken())).isInstanceOf(BusinessException.class);
        String currentToken = pending().pendingToken();
        when(accounts.register(eq(profile), any())).thenReturn(account);
        assertThat(complete(currentToken)).isEqualTo("/host/rooms/42/report");
        assertThatThrownBy(() -> complete(currentToken)).isInstanceOf(BusinessException.class);
        verify(accounts, times(1)).register(eq(profile), any());
    }

    @Test
    void sessionProviderStateAndDeadlinesAreCheckedBeforeIssuingLogin() {
        String state = start(null);
        assertThat(controller.callback("google", state, "test-code", null, new MockHttpServletRequest(), response)
                .getHeaders().getLocation()).hasToString("/login?socialError=expired");
        assertThat(controller.callback("naver", state, "test-code", null, request, response)
                .getHeaders().getLocation()).hasToString("/login?socialError=expired");
        assertThat(callback("wrong-state")).isEqualTo("/login?socialError=expired");
        when(clock.instant()).thenReturn(startTime.plusSeconds(601));
        assertThat(callback(state)).isEqualTo("/login?socialError=expired");
        verify(providers, never()).exchange(any(), anyString(), anyString(), anyString());
        assertThat(callback(start(null))).isEqualTo("/social-signup");
        when(clock.instant()).thenReturn(startTime.plusSeconds(1802));
        assertThatThrownBy(this::pending).isInstanceOf(BusinessException.class);
    }

    @Test
    void cancellationAndUnavailableProvidersHaveUserFacingDestinations() {
        assertThat(controller.start("naver", null, request).getHeaders().getLocation())
                .hasToString("/login?socialError=unavailable");
        String state = start(null);
        assertThat(controller.callback("google", state, null, "access_denied", request, response)
                .getHeaders().getLocation()).hasToString("/login?socialError=cancelled");
        assertThat(callback(state)).isEqualTo("/login?socialError=expired");
    }

    private String start(String returnTo) {
        return controller.start("google", returnTo, request).getHeaders().getLocation().getQuery().substring("state=".length());
    }

    private String callback(String state) {
        return controller.callback("google", state, "test-code", null, request, response).getHeaders().getLocation().toString();
    }

    private SocialController.PendingResponse pending() {
        return controller.pending(request).getBody().data();
    }

    private String complete(String token) {
        var form = new SocialSignupRequest("강연자", "mail@example.com", "proof", "v1", "v1", token);
        return controller.complete(form, request, response).data().returnTo();
    }
}

package com.react.auth.controller;

import com.react.auth.dto.LoginResponse;
import com.react.auth.dto.SocialSignupRequest;
import com.react.auth.entity.SocialIdentity;
import com.react.auth.repository.SocialIdentityRepository;
import com.react.auth.repository.UserRepository;
import com.react.auth.security.HostLogin;
import com.react.auth.security.HostPrincipal;
import com.react.auth.security.HostSessions;
import com.react.auth.security.WithdrawalReauthentication;
import com.react.auth.service.SocialAccountService;
import com.react.auth.service.SocialProviderClient;
import com.react.auth.service.SocialProviderClient.Profile;
import com.react.global.exception.BusinessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static com.react.auth.service.SocialProviderClient.Provider.GOOGLE;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SocialControllerTest {
    private final SocialProviderClient providers = mock(SocialProviderClient.class);
    private final SocialAccountService accounts = mock(SocialAccountService.class);
    private final SocialIdentityRepository identities = mock(SocialIdentityRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final Clock clock = mock(Clock.class);
    private final Instant startTime = Instant.parse("2026-11-30T00:00:00Z");
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final MockHttpServletResponse response = new MockHttpServletResponse();
    private final SocialController controller = new SocialController(providers, accounts, identities,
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

    @Test
    void withdrawalRequiresSignedInOwnerAndKeepsTheSameSessionAndPrincipal() {
        assertThatThrownBy(() -> controller.startWithdrawal("google", request)).isInstanceOf(BusinessException.class);
        prepareWithdrawal();
        when(accounts.find(profile)).thenReturn(Optional.of(account));
        var session = request.getSession();
        String sessionId = session.getId();
        var principal = SecurityContextHolder.getContext().getAuthentication();
        String state = startWithdrawal();
        assertThat(callback(state)).isEqualTo(withdrawal("verified"));
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isSameAs(principal);
        assertThat(session.getId()).isEqualTo(sessionId);
        assertThat(WithdrawalReauthentication.verified(session, 7, "google")).isTrue();
        assertThat(callback(state)).isEqualTo(withdrawal("expired"));
        assertThatThrownBy(this::pending).isInstanceOf(BusinessException.class);
        verify(accounts, never()).register(any(), any());
    }

    @Test
    void withdrawalRejectsWrongIdentitySessionChangeAndMissingBinding() {
        prepareWithdrawal();
        when(accounts.find(profile)).thenReturn(Optional.of(new LoginResponse(8L, account.email(), account.name(), true)));
        assertThat(callback(startWithdrawal())).isEqualTo(withdrawal("mismatch"));
        assertThat(WithdrawalReauthentication.verified(request.getSession(), 7, "google")).isFalse();
        when(accounts.find(profile)).thenReturn(Optional.empty());
        assertThat(callback(startWithdrawal())).isEqualTo(withdrawal("mismatch"));
        assertThatThrownBy(this::pending).isInstanceOf(BusinessException.class);

        String state = startWithdrawal();
        request.changeSessionId();
        assertThat(callback(state)).isEqualTo(withdrawal("expired"));
        state = startWithdrawal();
        setHost(8);
        assertThat(callback(state)).isEqualTo(withdrawal("mismatch"));
        when(identities.findByUserId(8L)).thenReturn(Optional.empty());
        assertThat(controller.startWithdrawal("google", request).getHeaders().getLocation())
                .hasToString(withdrawal("mismatch"));
        assertThat(WithdrawalReauthentication.verified(request.getSession(), 8, "google")).isFalse();
    }

    @Test
    void withdrawalCancellationFailureAndExpiryReturnToAccountSettings() {
        prepareWithdrawal();
        assertThat(controller.callback("google", startWithdrawal(), null, "access_denied", request, response)
                .getHeaders().getLocation()).hasToString(withdrawal("cancelled"));
        assertThat(controller.callback("google", startWithdrawal(), null, null, request, response)
                .getHeaders().getLocation()).hasToString(withdrawal("failed"));
        String state = startWithdrawal();
        assertThat(callback("wrong-state")).isEqualTo(withdrawal("expired"));
        when(clock.instant()).thenReturn(startTime.plusSeconds(601));
        assertThat(callback(state)).isEqualTo(withdrawal("expired"));
        assertThat(controller.callback("google", state, "test-code", null, new MockHttpServletRequest(), response)
                .getHeaders().getLocation()).hasToString(withdrawal("expired"));
        when(providers.configured(GOOGLE)).thenReturn(false);
        assertThat(controller.startWithdrawal("google", request).getHeaders().getLocation())
                .hasToString(withdrawal("unavailable"));
        verify(providers, never()).exchange(any(), anyString(), anyString(), anyString());
    }

    private void prepareWithdrawal() {
        request.getSession();
        setHost(7);
        when(identities.findByUserId(7L)).thenReturn(Optional.of(new SocialIdentity(null, "google", profile.subject())));
        when(providers.withdrawalAuthorization(eq(GOOGLE), anyString(), anyString())).thenAnswer(call ->
                URI.create("https://accounts.google.com/?state=" + call.<String>getArgument(1)));
    }

    private static void setHost(long userId) {
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                new HostPrincipal(userId, "host@example.com"), null, List.of(new SimpleGrantedAuthority("ROLE_HOST"))));
    }

    private String startWithdrawal() {
        return controller.startWithdrawal("google", request).getHeaders().getLocation().getQuery().substring("state=".length());
    }

    private String withdrawal(String outcome) {
        return "/host/profile?tab=account&withdrawal=" + outcome;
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

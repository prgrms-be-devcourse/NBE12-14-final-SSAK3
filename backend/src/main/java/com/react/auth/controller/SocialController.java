package com.react.auth.controller;

import com.react.auth.dto.SocialSignupRequest;
import com.react.auth.security.HostLogin;
import com.react.auth.service.SocialAccountService;
import com.react.auth.service.SocialProviderClient;
import com.react.auth.service.SocialProviderClient.Profile;
import com.react.auth.service.SocialProviderClient.Provider;
import com.react.global.exception.BusinessException;
import com.react.global.exception.ErrorCode;
import com.react.global.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClientException;

import java.net.URI;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/v1/auth/social")
public class SocialController {
    private static final String ATTEMPT = SocialController.class.getName() + ".attempt";
    private static final String PENDING = SocialController.class.getName() + ".pending";
    private static final Duration AUTHORIZATION_TTL = Duration.ofMinutes(10);
    private static final Duration SIGNUP_TTL = Duration.ofMinutes(20);
    private static final Pattern RETURN_PATH = Pattern.compile(
            "/host/(?:profile|rooms(?:/(?:new|history|[1-9][0-9]*(?:/report)?))?)|/dev/rooms/[1-9][0-9]*/ai");

    private final SocialProviderClient providers;
    private final SocialAccountService accounts;
    private final HostLogin login;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    @Autowired
    public SocialController(SocialProviderClient providers, SocialAccountService accounts, HostLogin login) {
        this(providers, accounts, login, Clock.systemUTC());
    }

    SocialController(SocialProviderClient providers, SocialAccountService accounts, HostLogin login, Clock clock) {
        this.providers = providers;
        this.accounts = accounts;
        this.login = login;
        this.clock = clock;
    }

    @GetMapping("/{provider}/start")
    public ResponseEntity<Void> start(@PathVariable String provider, @RequestParam(required = false) String returnTo,
                                      HttpServletRequest request) {
        var selected = Provider.fromKey(provider);
        if (selected.isEmpty() || !providers.configured(selected.get())) return error("unavailable");
        HttpSession session = request.getSession();
        synchronized (session) {
            String target = returnTo != null && RETURN_PATH.matcher(returnTo).matches() ? returnTo : "/host/rooms";
            var attempt = new Attempt(selected.get(), nonce(), nonce(), session.getId(), target,
                    clock.instant().plus(AUTHORIZATION_TTL));
            session.removeAttribute(PENDING);
            session.setAttribute(ATTEMPT, attempt);
            return redirect(providers.authorization(attempt.provider(), attempt.state(), attempt.verifier()));
        }
    }

    @GetMapping("/{provider}/callback")
    public ResponseEntity<Void> callback(@PathVariable String provider, @RequestParam(required = false) String state,
                                         @RequestParam(required = false) String code,
                                         @RequestParam(name = "error", required = false) String providerError,
                                         HttpServletRequest request, HttpServletResponse response) {
        HttpSession session = request.getSession(false);
        if (session == null) return error("expired");
        Attempt attempt;
        synchronized (session) {
            if (!(session.getAttribute(ATTEMPT) instanceof Attempt current)
                    || !current.provider().key().equals(provider) || !current.state().equals(state)
                    || !current.sessionId().equals(session.getId()) || !current.until().isAfter(clock.instant())) {
                return error("expired");
            }
            attempt = current;
            // 인가 코드를 교환하기 전에 state를 소비한다. 다른 탭이 새 로그인을 시작하면 이 표식도 교체된다.
            session.setAttribute(ATTEMPT, state);
        }
        if (providerError != null) return error("access_denied".equals(providerError) ? "cancelled" : "failed");
        if (code == null || code.isBlank()) return error("failed");
        Profile profile;
        try {
            profile = providers.exchange(attempt.provider(), code, state, attempt.verifier());
        } catch (RestClientException failure) {
            // 제공자의 응답 또는 토큰을 브라우저나 로그로 전달하지 않는다.
            return error("failed");
        }
        synchronized (session) {
            if (request.getSession(false) == null || !state.equals(session.getAttribute(ATTEMPT))
                    || !attempt.sessionId().equals(session.getId())) {
                return error("expired");
            }
            session.removeAttribute(ATTEMPT);
            var existing = accounts.find(profile);
            if (existing.isPresent()) {
                login.signIn(existing.get(), request, response);
                return redirect(URI.create(attempt.returnTo()));
            }
            session.setAttribute(PENDING, new Pending(profile, nonce(), session.getId(), attempt.returnTo(),
                    clock.instant().plus(SIGNUP_TTL)));
            return redirect(URI.create("/social-signup"));
        }
    }

    @GetMapping("/pending")
    public ResponseEntity<ApiResponse<PendingResponse>> pending(HttpServletRequest request) {
        HttpSession session = requireSession(request);
        synchronized (session) {
            var pending = pending(session);
            var profile = pending.profile();
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.of(
                    new PendingResponse(profile.provider().key(), profile.name(), profile.email(), pending.token())));
        }
    }

    @PostMapping("/complete")
    public ApiResponse<Completed> complete(@RequestBody @Valid SocialSignupRequest form,
                                           HttpServletRequest request, HttpServletResponse response) {
        HttpSession session = requireSession(request);
        synchronized (session) {
            var pending = pending(session);
            if (!pending.token().equals(form.pendingToken())) throw new BusinessException(ErrorCode.UNAUTHENTICATED);
            var account = accounts.register(pending.profile(), form);
            session.removeAttribute(PENDING);
            login.signIn(account, request, response);
            return ApiResponse.of(new Completed(pending.returnTo()));
        }
    }

    private static HttpSession requireSession(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null) throw new BusinessException(ErrorCode.UNAUTHENTICATED);
        return session;
    }

    private Pending pending(HttpSession session) {
        if (session.getAttribute(PENDING) instanceof Pending pending && pending.until().isAfter(clock.instant())
                && pending.sessionId().equals(session.getId())) return pending;
        session.removeAttribute(PENDING);
        throw new BusinessException(ErrorCode.UNAUTHENTICATED);
    }

    private String nonce() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static ResponseEntity<Void> error(String reason) {
        return redirect(URI.create("/login?socialError=" + reason));
    }

    private static ResponseEntity<Void> redirect(URI location) {
        return ResponseEntity.status(HttpStatus.FOUND).location(location).cacheControl(CacheControl.noStore())
                .header("Referrer-Policy", "no-referrer").build();
    }

    private record Attempt(Provider provider, String state, String verifier, String sessionId, String returnTo, Instant until) {}
    private record Pending(Profile profile, String token, String sessionId, String returnTo, Instant until) {}
    public record PendingResponse(String provider, String name, String email, String pendingToken) {}
    public record Completed(String returnTo) {}
}

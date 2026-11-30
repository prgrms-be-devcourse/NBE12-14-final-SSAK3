package com.react.auth.controller;

import com.react.auth.dto.LoginRequest;
import com.react.auth.dto.LoginResponse;
import com.react.auth.dto.SignupRequest;
import com.react.auth.dto.SignupResponse;
import com.react.auth.service.AuthService;
import com.react.auth.security.HostPrincipal;
import com.react.auth.security.HostSessionCookie;
import com.react.auth.security.HostSessions;
import com.react.global.response.ApiResponse;
import com.react.global.websocket.HttpSessionWebSocketLinks;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;
    private final SecurityContextRepository securityContextRepository;
    private final HostSessionCookie sessionCookie;
    private final HostSessions hostSessions;

    @PostMapping("/signup")
    public ResponseEntity<ApiResponse<SignupResponse>> signup(
            @Valid @RequestBody SignupRequest request
    ) {
        SignupResponse response = authService.signup(request);

        return ResponseEntity
                .status(HttpStatus.CREATED)
                .body(ApiResponse.of(response));
    }

    @PostMapping("/login")
    public ApiResponse<LoginResponse> login(
            @Valid @RequestBody LoginRequest request,
            HttpServletRequest servletRequest,
            HttpServletResponse servletResponse
    ) {
        LoginResponse response = authService.login(request);

        Authentication authentication =
                UsernamePasswordAuthenticationToken.authenticated(
                        new HostPrincipal(response.userId(), response.email()),
                        null,
                        List.of(
                                new SimpleGrantedAuthority("ROLE_HOST")
                        )
                );

        SecurityContext context =
                SecurityContextHolder.createEmptyContext();

        context.setAuthentication(authentication);
        HttpSession existingSession = servletRequest.getSession(false);
        HttpSession session = servletRequest.getSession(true);
        synchronized (session) {
            if (existingSession != null) {
                session.removeAttribute(HttpSessionWebSocketLinks.SESSION_ATTRIBUTE);
                servletRequest.changeSessionId();
            }
            hostSessions.bind(session, response.userId());
            SecurityContextHolder.setContext(context);
            securityContextRepository.saveContext(context, servletRequest, servletResponse);
        }

        return ApiResponse.of(response);
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(
            Authentication authentication,
            HttpServletRequest servletRequest,
            HttpServletResponse servletResponse
    ) {
        // 인증된 강연자인지 확인
        HostPrincipal.requireUserId(authentication);

        // 서버 세션 무효화
        HttpSession session = servletRequest.getSession(false);

        if (session != null) {
            synchronized (session) {
                session.invalidate();
            }
        }

        // HTTP 세션 무효화 시 등록된 WebSocket 연결도 종료된다.
        SecurityContextHolder.clearContext();

        sessionCookie.expire(servletResponse);

        return ResponseEntity.noContent().build();
    }

}

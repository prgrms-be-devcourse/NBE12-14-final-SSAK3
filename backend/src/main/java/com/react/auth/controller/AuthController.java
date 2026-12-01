package com.react.auth.controller;

import com.react.auth.dto.LoginRequest;
import com.react.auth.dto.LoginResponse;
import com.react.auth.dto.SignupRequest;
import com.react.auth.dto.SignupResponse;
import com.react.auth.service.AuthService;
import com.react.auth.security.HostPrincipal;
import com.react.auth.security.HostSessionCookie;
import com.react.auth.security.HostLogin;
import com.react.global.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import org.springframework.transaction.annotation.Transactional;


@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;
    private final HostLogin hostLogin;
    private final HostSessionCookie sessionCookie;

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
    @Transactional
    public ApiResponse<LoginResponse> login(
            @Valid @RequestBody LoginRequest request,
            HttpServletRequest servletRequest,
            HttpServletResponse servletResponse
    ) {
        LoginResponse response = authService.login(request);

        hostLogin.signIn(response, servletRequest, servletResponse);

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

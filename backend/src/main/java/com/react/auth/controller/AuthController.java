package com.react.auth.controller;

import com.react.auth.dto.LoginRequest;
import com.react.auth.dto.LoginResponse;
import com.react.auth.dto.SignupRequest;
import com.react.auth.dto.SignupResponse;
import com.react.auth.service.AuthService;
import com.react.auth.service.LoginRateLimitService;
import com.react.auth.service.PasswordLoginService;
import com.react.auth.security.HostPrincipal;
import com.react.auth.security.HostSessionCookie;
import com.react.global.exception.BusinessException;
import com.react.global.exception.ErrorCode;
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

import java.nio.charset.StandardCharsets;

@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;
    private final PasswordLoginService passwordLoginService;
    private final LoginRateLimitService loginRateLimitService;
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
    public ApiResponse<LoginResponse> login(
            @Valid @RequestBody LoginRequest request,
            HttpServletRequest servletRequest,
            HttpServletResponse servletResponse
    ) {

        if (request.password()
                .getBytes(StandardCharsets.UTF_8).length > 72) {

            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }

        String ip = servletRequest.getRemoteAddr();

        // 1. DB 접근 전에 Redis 제한 검사
        LoginRateLimitService.Attempt attempt =
                loginRateLimitService.check(
                        request.email(),
                        ip
                );

        LoginResponse response;

        try {
            // 2. 기존 로그인 및 세션 생성
            response = passwordLoginService.login(
                    request,
                    servletRequest,
                    servletResponse
            );

        } catch (BusinessException e) {

            // 3. 인증 실패만 로그인 실패 횟수에 반영
            if (e.getErrorCode() == ErrorCode.INVALID_CREDENTIALS) {
                loginRateLimitService.recordFailure(attempt);
            }

            throw e;
        }

        // 4. 로그인 성공 시 해당 실패 상태 초기화
        loginRateLimitService.recordSuccess(attempt);

        return ApiResponse.of(response);
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(
            Authentication authentication,
            HttpServletRequest servletRequest,
            HttpServletResponse servletResponse
    ) {

        HostPrincipal.requireUserId(authentication);

        HttpSession session = servletRequest.getSession(false);

        if (session != null) {
            synchronized (session) {
                session.invalidate();
            }
        }

        SecurityContextHolder.clearContext();

        sessionCookie.expire(servletResponse);

        return ResponseEntity.noContent().build();
    }
}

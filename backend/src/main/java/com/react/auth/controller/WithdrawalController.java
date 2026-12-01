package com.react.auth.controller;

import com.react.auth.dto.WithdrawalPreview;
import com.react.auth.dto.WithdrawalRequest;
import com.react.auth.security.HostPrincipal;
import com.react.auth.security.HostSessionCookie;
import com.react.auth.service.WithdrawalService;
import com.react.global.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth/me/withdrawal")
@RequiredArgsConstructor
public class WithdrawalController {
    private final WithdrawalService withdrawals;
    private final HostSessionCookie sessionCookie;

    @GetMapping
    public ResponseEntity<ApiResponse<WithdrawalPreview>> preview(Authentication authentication, HttpServletRequest request) {
        var preview = withdrawals.preview(HostPrincipal.requireUserId(authentication), request.getSession(false));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.of(preview));
    }

    @PostMapping
    public ResponseEntity<Void> withdraw(Authentication authentication, @Valid @RequestBody WithdrawalRequest request,
                                         HttpServletRequest servletRequest, HttpServletResponse response) {
        withdrawals.withdraw(HostPrincipal.requireUserId(authentication), request, servletRequest.getSession(false));
        sessionCookie.expire(response);
        return ResponseEntity.accepted().build();
    }
}

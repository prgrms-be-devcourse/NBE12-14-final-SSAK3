package com.react.auth.service;

import com.react.auth.dto.LoginRequest;
import com.react.auth.dto.LoginResponse;
import com.react.auth.security.HostLogin;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class PasswordLoginService {

    private final AuthService authService;
    private final HostLogin hostLogin;

    @Transactional
    public LoginResponse login(
            LoginRequest request,
            HttpServletRequest servletRequest,
            HttpServletResponse servletResponse
    ) {

        LoginResponse response = authService.login(request);

        hostLogin.signIn(
                response,
                servletRequest,
                servletResponse
        );

        return response;
    }
}

package com.react.auth.security;

import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.web.ServerProperties;
import org.springframework.boot.web.server.Cookie;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
@RequiredArgsConstructor
public class HostSessionCookie {
    private final ServerProperties properties;

    public void expire(HttpServletResponse response) {
        Cookie cookie = properties.getServlet().getSession().getCookie();
        var expired = ResponseCookie.from(cookie.getName(), "")
                .path(cookie.getPath() != null ? cookie.getPath() : "/")
                .httpOnly(Boolean.TRUE.equals(cookie.getHttpOnly()))
                .secure(Boolean.TRUE.equals(cookie.getSecure()))
                .maxAge(Duration.ZERO);
        if (cookie.getSameSite() != null) expired.sameSite(cookie.getSameSite().attributeValue());
        if (cookie.getDomain() != null) expired.domain(cookie.getDomain());
        response.addHeader(HttpHeaders.SET_COOKIE, expired.build().toString());
    }
}

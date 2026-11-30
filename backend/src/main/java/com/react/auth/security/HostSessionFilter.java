package com.react.auth.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpMethod;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.concurrent.locks.Lock;

public class HostSessionFilter extends OncePerRequestFilter {
    private final RequestMatcher withdrawal = PathPatternRequestMatcher.withDefaults()
            .matcher(HttpMethod.POST, "/api/v1/auth/me/withdrawal");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof HostPrincipal host)) {
            chain.doFilter(request, response);
            return;
        }
        HostSessions.Binding binding = binding(request);
        Lock lock = binding != null && binding.account.userId == host.userId()
                ? binding.enter(withdrawal.matches(request)) : null;
        if (lock == null) {
            SecurityContextHolder.clearContext();
            chain.doFilter(request, response);
            return;
        }
        // 이메일로 소유권을 조회하는 기존 REST 요청이 끝나야 이 계정을 삭제하고 같은 이메일을 재사용할 수 있다.
        try {
            if (binding.account.withdrawn || binding(request) != binding) SecurityContextHolder.clearContext();
            chain.doFilter(request, response);
        } finally {
            binding.leave(lock);
        }
    }

    private HostSessions.Binding binding(HttpServletRequest request) {
        try {
            HttpSession session = request.getSession(false);
            Object value = session == null ? null : session.getAttribute(HostSessions.ATTRIBUTE);
            return value instanceof HostSessions.Binding binding ? binding : null;
        } catch (IllegalStateException expired) {
            return null;
        }
    }
}

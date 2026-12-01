package com.react.auth.security;

import com.react.auth.dto.LoginResponse;
import com.react.global.websocket.HttpSessionWebSocketLinks;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@RequiredArgsConstructor
public class HostLogin {
    private final HostSessions sessions;
    private final SecurityContextRepository securityContextRepository;

    public void signIn(LoginResponse account, HttpServletRequest request, HttpServletResponse response) {
        var principal = new HostPrincipal(account.userId(), account.email());
        var authentication = UsernamePasswordAuthenticationToken.authenticated(
                principal, null, List.of(new SimpleGrantedAuthority("ROLE_HOST")));
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);

        HttpSession existing = request.getSession(false);
        HttpSession session = request.getSession(true);
        synchronized (session) {
            if (existing != null) {
                session.removeAttribute(HttpSessionWebSocketLinks.SESSION_ATTRIBUTE);
                request.changeSessionId();
            }
            sessions.bind(session, account.userId());
            SecurityContextHolder.setContext(context);
            securityContextRepository.saveContext(context, request, response);
        }
    }
}

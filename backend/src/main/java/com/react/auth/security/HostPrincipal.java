package com.react.auth.security;

import com.react.global.exception.BusinessException;
import com.react.global.exception.ErrorCode;
import org.springframework.security.core.Authentication;

import java.io.Serializable;
import java.security.Principal;

public record HostPrincipal(long userId, String email) implements Principal, Serializable {
    @Override
    public String getName() {
        return email;
    }

    public static long requireUserId(Authentication authentication) {
        if (authentication != null && authentication.isAuthenticated()
                && authentication.getPrincipal() instanceof HostPrincipal host
                && authentication.getAuthorities().stream().anyMatch(a -> "ROLE_HOST".equals(a.getAuthority()))) {
            return host.userId();
        }
        throw new BusinessException(ErrorCode.UNAUTHENTICATED);
    }
}

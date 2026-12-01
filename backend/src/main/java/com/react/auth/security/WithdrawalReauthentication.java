package com.react.auth.security;

import jakarta.servlet.http.HttpSession;

import java.time.Duration;
import java.time.Instant;

public final class WithdrawalReauthentication {
    private static final String ATTRIBUTE = WithdrawalReauthentication.class.getName();
    private static final Duration TTL = Duration.ofMinutes(5);

    private WithdrawalReauthentication() {}

    public static void grant(HttpSession session, long userId, String provider) {
        grant(session, userId, provider, Instant.now());
    }

    static void grant(HttpSession session, long userId, String provider, Instant confirmedAt) {
        synchronized (session) {
            session.setAttribute(ATTRIBUTE, new Grant(session.getId(), userId, provider, confirmedAt.plus(TTL)));
        }
    }

    public static void clear(HttpSession session) {
        synchronized (session) {
            session.removeAttribute(ATTRIBUTE);
        }
    }

    public static boolean verified(HttpSession session, long userId, String provider) {
        return check(session, userId, provider, false);
    }

    public static boolean consume(HttpSession session, long userId, String provider) {
        return check(session, userId, provider, true);
    }

    private static boolean check(HttpSession session, long userId, String provider, boolean consume) {
        if (session == null) return false;
        synchronized (session) {
            try {
                if (!(session.getAttribute(ATTRIBUTE) instanceof Grant grant)) return false;
                if (!grant.until().isAfter(Instant.now()) || !grant.sessionId().equals(session.getId())) {
                    session.removeAttribute(ATTRIBUTE);
                    return false;
                }
                if (grant.userId() != userId || !grant.provider().equals(provider)) return false;
                if (consume) session.removeAttribute(ATTRIBUTE);
                return true;
            } catch (IllegalStateException expiredSession) {
                return false;
            }
        }
    }

    private record Grant(String sessionId, long userId, String provider, Instant until) {}
}

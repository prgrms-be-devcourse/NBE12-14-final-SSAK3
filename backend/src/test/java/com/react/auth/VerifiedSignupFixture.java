package com.react.auth;

import com.react.auth.entity.User;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;

public final class VerifiedSignupFixture {
    private VerifiedSignupFixture() {}

    public static Map<String, Object> request(JdbcClient jdbc, String email, String password, String name) {
        String proof = UUID.randomUUID().toString();
        jdbc.sql("""
                INSERT INTO auth_mail_challenges(subject_key, token_hash, expires_at)
                VALUES (SHA2(CONCAT('signup/', ?), 256), SHA2(?, 256), UTC_TIMESTAMP(6) + INTERVAL 10 MINUTE)
                """).params(email.strip().toLowerCase(Locale.ROOT), proof).update();
        return Map.of("email", email, "password", password, "name", name, "verificationToken", proof,
                "termsVersion", User.TERMS_VERSION, "privacyVersion", User.PRIVACY_VERSION);
    }
}

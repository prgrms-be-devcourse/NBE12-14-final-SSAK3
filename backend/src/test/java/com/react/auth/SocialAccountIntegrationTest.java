package com.react.auth;

import com.react.auth.dto.SocialSignupRequest;
import com.react.auth.entity.User;
import com.react.auth.service.SocialAccountService;
import com.react.auth.service.SocialProviderClient.Profile;
import com.react.auth.service.SocialProviderClient.Provider;
import com.react.global.exception.BusinessException;
import com.react.global.exception.ErrorCode;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

import javax.sql.DataSource;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class SocialAccountIntegrationTest {
    @Autowired SocialAccountService accounts;
    @Autowired JdbcClient jdbc;
    @Autowired DataSource source;

    @BeforeEach
    void migrateTestDatabase() {
        assertThat(jdbc.sql("SELECT DATABASE()").query(String.class).single()).endsWith("_test");
        Flyway.configure().dataSource(source).load().migrate();
    }

    @Test
    void requiresVerifiedNewAddressAndKeepsProviderIdentitySeparateFromEmail() {
        String subject = UUID.randomUUID().toString();
        String email = subject + "@example.com";
        String proof = UUID.randomUUID().toString();
        var google = new Profile(Provider.GOOGLE, subject, "", "");
        var form = new SocialSignupRequest("김강연", email, proof, User.TERMS_VERSION, User.PRIVACY_VERSION, "pending");
        assertThatThrownBy(() -> accounts.register(google, form)).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVALID_EMAIL_VERIFICATION));
        assertThat(accounts.find(google)).isEmpty();

        jdbc.sql("""
                INSERT INTO auth_mail_challenges (subject_key, token_hash, expires_at)
                VALUES (SHA2(?,256), SHA2(?,256), UTC_TIMESTAMP(6) + INTERVAL 10 MINUTE)
                """).params("signup/" + email, proof).update();
        var created = accounts.register(google, form);
        try {
            assertThat(accounts.find(new Profile(Provider.GOOGLE, subject, "", "changed@example.com")))
                    .contains(created);
            var naver = new Profile(Provider.NAVER, subject, created.name(), created.email());
            assertThat(accounts.find(naver)).isEmpty();
            assertThatThrownBy(() -> accounts.register(naver, form)).isInstanceOfSatisfying(BusinessException.class,
                    e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.EMAIL_ALREADY_EXISTS));
            assertThat(accounts.find(naver)).isEmpty();
            assertThat(jdbc.sql("SELECT terms_version FROM users WHERE id=?").param(created.userId())
                    .query(String.class).single()).isEqualTo(User.TERMS_VERSION);
        } finally {
            jdbc.sql("DELETE FROM users WHERE id=?").param(created.userId()).update();
        }
        assertThat(accounts.find(google)).isEmpty();
    }
}

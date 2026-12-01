package com.react.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.react.auth.dto.LoginResponse;
import com.react.auth.entity.User;
import com.react.auth.repository.UserRepository;
import com.react.auth.security.HostLogin;
import com.react.auth.service.AccountMailer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import javax.sql.DataSource;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "app.auth.public-url=https://studio.example.test")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SocialPasswordSetupIntegrationTest {
    private static final String RESET_SUBJECT = "비밀번호 재설정";
    @Autowired JdbcClient jdbc;
    @Autowired DataSource source;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired HostLogin login;
    @Autowired PasswordEncoder passwords;
    @MockitoBean AccountMailer mail;

    @BeforeEach
    void migrateTestDatabase() {
        assertThat(jdbc.sql("SELECT DATABASE()").query(String.class).single()).endsWith("_test");
        Flyway.configure().dataSource(source).load().migrate();
    }

    @Test
    void firstPasswordRequiresBothTheSocialHostSessionAndMailboxThenNormalResetWorks() throws Exception {
        User owner = createSocialUser();
        User other = createSocialUser();
        try {
            String email = owner.getEmail();
            var address = Map.of("email", email);
            var ownerSession = socialSession(owner);
            var otherSession = socialSession(other);
            call("account/find", address, null, 202);
            verify(mail).sendRecoveryAfterCommit(email, "가입 이메일 안내", null);
            call("password/forgot", address, null, 202);
            verify(mail).sendRecoveryAfterCommit(email, RESET_SUBJECT, null);

            // 익명 요청 직후에도 소유자 세션에서는 첫 비밀번호를 설정할 수 있다.
            call("password/forgot", address, ownerSession, 202);
            String token = deliveredToken(email);
            var setup = Map.of("token", token, "password", "FirstPassword1!");
            call("password/forgot", address, otherSession, 429);
            call("password/reset", setup, null, 400);
            call("password/reset", setup, otherSession, 400);
            assertThat(users.findById(owner.getId()).orElseThrow().isEmailPasswordSetupRequired()).isTrue();
            call("password/reset", setup, ownerSession, 204);
            assertThat(ownerSession.isInvalid()).isTrue();
            assertThat(otherSession.isInvalid()).isFalse();
            assertThat(users.findById(owner.getId()).orElseThrow().isEmailPasswordSetupRequired()).isFalse();
            call("login", Map.of("email", email, "password", "FirstPassword1!"), null, 200);
            call("password/reset", setup, null, 400);

            clearInvocations(mail);
            call("password/forgot", address, null, 202);
            call("password/reset", Map.of("token", deliveredToken(email), "password", "NextPassword2!"), null, 204);
            call("login", Map.of("email", email, "password", "NextPassword2!"), null, 200);
        } finally {
            users.deleteById(other.getId());
            users.deleteById(owner.getId());
        }
    }

    @Test
    void otherHostCannotRequestFirstPasswordEvenWithFreshRateLimit() throws Exception {
        User owner = createSocialUser();
        User other = createSocialUser();
        try {
            call("password/forgot", Map.of("email", owner.getEmail()), socialSession(other), 202);
            verify(mail).sendRecoveryAfterCommit(owner.getEmail(), RESET_SUBJECT, null);
            assertThat(jdbc.sql("select count(*) from auth_mail_challenges where user_id=?")
                    .param(owner.getId()).query(Long.class).single()).isZero();
        } finally {
            users.deleteById(other.getId());
            users.deleteById(owner.getId());
        }
    }

    private User createSocialUser() {
        User user = new User(UUID.randomUUID() + "@example.test", passwords.encode(UUID.randomUUID().toString()), "강연자");
        user.requireEmailPasswordSetup();
        return users.saveAndFlush(user);
    }

    private MockHttpSession socialSession(User user) {
        var request = new MockHttpServletRequest();
        login.signIn(new LoginResponse(user.getId(), user.getEmail(), user.getName(), true),
                request, new MockHttpServletResponse());
        SecurityContextHolder.clearContext();
        return (MockHttpSession) request.getSession(false);
    }

    private String deliveredToken(String email) {
        var body = ArgumentCaptor.forClass(String.class);
        verify(mail, atLeastOnce()).sendRecoveryAfterCommit(eq(email), eq(RESET_SUBJECT), body.capture());
        var link = Pattern.compile("/reset-password#token=([A-Za-z0-9_-]+)").matcher(body.getValue());
        assertThat(link.find()).isTrue();
        return link.group(1);
    }

    private void call(String action, Map<String, String> body, MockHttpSession session, int expected) throws Exception {
        var request = post("/api/v1/auth/" + action).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(body));
        if (session != null) request.session(session);
        mvc.perform(request).andExpect(status().is(expected));
    }
}

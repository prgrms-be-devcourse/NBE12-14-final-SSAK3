package com.react.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.react.auth.entity.SocialIdentity;
import com.react.auth.entity.User;
import com.react.auth.repository.SocialIdentityRepository;
import com.react.auth.repository.UserRepository;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import javax.sql.DataSource;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@SpringBootTest(properties = {"app.auth.mail-from=studio@example.test", "app.auth.public-url=https://studio.example.test"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AccountEmailIntegrationTest {
    private static final String PASSWORD = "Fixture123!";
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcClient jdbc;
    @Autowired DataSource dataSource;
    @Autowired UserRepository users;
    @Autowired SocialIdentityRepository identities;
    @Autowired PasswordEncoder passwords;
    @MockitoBean JavaMailSender sender;
    private final BlockingQueue<SimpleMailMessage> inbox = new LinkedBlockingQueue<>();

    @BeforeEach
    void prepare() {
        assertThat(jdbc.sql("SELECT DATABASE()").query(String.class).single()).endsWith("_test");
        Flyway.configure().dataSource(dataSource).load().migrate();
        doAnswer(call -> {
            inbox.add(call.getArgument(0));
            return null;
        }).when(sender).send(any(SimpleMailMessage.class));
    }

    @Test
    void signupRequiresCurrentConsentAndOneProofBoundToTheVerifiedAddress() throws Exception {
        String email = address();
        String code = sendCode(email);
        assertThat(status("email/send", Map.of("email", email))).isEqualTo(429);
        String proof = verify(email, code);
        assertThat(status("email/verify", Map.of("email", email, "code", code))).isEqualTo(400);
        assertThat(status("signup", signup(address(), proof, User.TERMS_VERSION))).isEqualTo(400);
        assertThat(status("signup", signup(email, proof, "old"))).isEqualTo(400);
        assertThat(status("signup", signup(email, proof, User.TERMS_VERSION))).isEqualTo(201);
        User user = users.findByEmail(email).orElseThrow();
        assertThat(user.getTermsVersion()).isEqualTo(User.TERMS_VERSION);
        assertThat(user.getPrivacyVersion()).isEqualTo(User.PRIVACY_VERSION);
        assertThat(user.getTermsAcceptedAt()).isNotNull();
        assertThat(status("email/send", Map.of("email", email))).isEqualTo(409);
        assertThat(challengeCount(email, "signup")).isZero();
    }

    @Test
    void attemptsExpirationAndResendingInvalidateOldCredentials() throws Exception {
        String email = address();
        String code = sendCode(email);
        String wrong = code.equals("000000") ? "111111" : "000000";
        for (int i = 0; i < 5; i++) {
            assertThat(status("email/verify", Map.of("email", email, "code", wrong))).isEqualTo(400);
        }
        assertThat(status("email/verify", Map.of("email", email, "code", code))).isEqualTo(429);

        allowResend(email, "signup");
        String proof = verify(email, sendCode(email));
        allowResend(email, "signup");
        String next = sendCode(email);
        assertThat(status("signup", signup(email, proof, User.TERMS_VERSION))).isEqualTo(400);
        expire(email, "signup");
        assertThat(status("email/verify", Map.of("email", email, "code", next))).isEqualTo(400);
        allowResend(email, "signup");
        String expiredProof = verify(email, sendCode(email));
        expire(email, "signup");
        assertThat(status("signup", signup(email, expiredProof, User.TERMS_VERSION))).isEqualTo(400);
    }

    @Test
    void failedDeliveryRollsBackCodeAndResendCooldown() throws Exception {
        String email = address();
        doThrow(new MailSendException("fixture failure")).when(sender).send(any(SimpleMailMessage.class));
        assertThat(status("email/send", Map.of("email", email))).isEqualTo(503);
        assertThat(challengeCount(email, "signup")).isZero();
    }

    @Test
    void accountRecoverySendsOnlyToAnExactRegisteredAddress() throws Exception {
        String email = "a-" + address();
        users.saveAndFlush(new User(email, passwords.encode(PASSWORD), "강연자"));
        String other = "á" + email.substring(1);
        for (String action : new String[]{"account/find", "password/forgot"}) {
            assertThat(status(action, Map.of("email", other))).isEqualTo(202);
            assertThat(status(action, Map.of("email", email))).isEqualTo(202);
            assertThat(nextMail().getTo()).containsExactly(email);
            assertThat(status(action, Map.of("email", other))).isEqualTo(429);
            assertThat(status(action, Map.of("email", email))).isEqualTo(429);
        }
        assertThat(inbox).isEmpty();
    }

    @Test
    void passwordResetWorksForSocialAccountsRevokesSessionsAndConsumesEachLinkOnce() throws Exception {
        String email = address();
        User user = users.saveAndFlush(new User(email, passwords.encode(PASSWORD), "강연자"));
        identities.saveAndFlush(new SocialIdentity(user, "google", UUID.randomUUID().toString()));
        var login = request("login", Map.of("email", email, "password", PASSWORD));
        assertThat(login.getResponse().getStatus()).isEqualTo(200);
        var session = (MockHttpSession) login.getRequest().getSession(false);
        String first = resetLink(email);
        allowResend(email, "reset");
        String second = resetLink(email);
        Map<String, String> reset = Map.of("token", second, "password", "Updated123!");
        assertThat(status("password/reset", Map.of("token", first, "password", "Updated123!"))).isEqualTo(400);
        assertThat(status("password/reset", Map.of("token", second, "password", "한".repeat(25)))).isEqualTo(400);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            java.util.concurrent.Callable<Integer> change = () -> { start.await(); return status("password/reset", reset); };
            Future<Integer> a = pool.submit(change);
            Future<Integer> b = pool.submit(change);
            start.countDown();
            assertThat(new int[]{a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)})
                    .containsExactlyInAnyOrder(204, 400);
        }
        assertThat(session.isInvalid()).isTrue();
        assertThat(status("login", Map.of("email", email, "password", PASSWORD))).isEqualTo(401);
        assertThat(status("login", Map.of("email", email, "password", "Updated123!"))).isEqualTo(200);
        String expired = resetLink(email);
        expire(email, "reset");
        assertThat(status("password/reset", Map.of("token", expired, "password", PASSWORD))).isEqualTo(400);
    }

    private String address() { return UUID.randomUUID() + "@example.test"; }

    private Map<String, String> signup(String email, String proof, String termsVersion) {
        return Map.of("email", email, "name", "강연자", "password", PASSWORD, "verificationToken", proof,
                "termsVersion", termsVersion, "privacyVersion", User.PRIVACY_VERSION);
    }

    private MvcResult request(String action, Map<String, String> body) throws Exception {
        return mvc.perform(post("/api/v1/auth/" + action).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(body))).andReturn();
    }

    private int status(String action, Map<String, String> body) throws Exception {
        return request(action, body).getResponse().getStatus();
    }

    private SimpleMailMessage nextMail() throws InterruptedException {
        SimpleMailMessage message = inbox.poll(5, TimeUnit.SECONDS);
        assertThat(message).isNotNull();
        return message;
    }

    private String sendCode(String email) throws Exception {
        assertThat(status("email/send", Map.of("email", email))).isEqualTo(204);
        var code = Pattern.compile("(?<![0-9])[0-9]{6}(?![0-9])").matcher(nextMail().getText());
        assertThat(code.find()).isTrue();
        return code.group();
    }

    private String verify(String email, String code) throws Exception {
        var response = request("email/verify", Map.of("email", email, "code", code)).getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        return json.readTree(response.getContentAsByteArray()).at("/data/verificationToken").asText();
    }

    private String resetLink(String email) throws Exception {
        assertThat(status("password/forgot", Map.of("email", email))).isEqualTo(202);
        var link = Pattern.compile("https://studio\\.example\\.test/reset-password#token=([A-Za-z0-9_-]+)")
                .matcher(nextMail().getText());
        assertThat(link.find()).isTrue();
        return link.group(1);
    }

    private long challengeCount(String email, String purpose) {
        return jdbc.sql("SELECT COUNT(*) FROM auth_mail_challenges WHERE subject_key=SHA2(?,256)")
                .param(purpose + "/" + email).query(Long.class).single();
    }

    private void allowResend(String email, String purpose) {
        jdbc.sql("UPDATE auth_mail_challenges SET resend_after=UTC_TIMESTAMP(6) WHERE subject_key=SHA2(?,256)")
                .param(purpose + "/" + email).update();
    }

    private void expire(String email, String purpose) {
        jdbc.sql("UPDATE auth_mail_challenges SET expires_at=UTC_TIMESTAMP(6) WHERE subject_key=SHA2(?,256)")
                .param(purpose + "/" + email).update();
    }
}

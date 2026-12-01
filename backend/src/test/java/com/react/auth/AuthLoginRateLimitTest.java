package com.react.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.react.auth.entity.User;
import com.react.auth.repository.UserRepository;
import com.react.auth.service.AuthService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import javax.sql.DataSource;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AuthLoginRateLimitTest {

    private static final String LOGIN_URL =
            "/api/v1/auth/login";

    private static final String PASSWORD =
            "ExamplePassword123!";

    private static final String PREFIX =
            "test:auth:integration:" + UUID.randomUUID();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {

        registry.add(
                "app.auth.login-rate-limit.enabled",
                () -> true
        );

        registry.add(
                "app.auth.login-rate-limit.key-prefix",
                () -> PREFIX
        );
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    UserRepository userRepository;

    @Autowired
    PasswordEncoder passwordEncoder;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    DataSource dataSource;

    @Autowired
    JdbcClient jdbc;

    @MockitoSpyBean
    AuthService authService;

    private String email;

    @BeforeEach
    void setUp() {

        String database = jdbc.sql("SELECT DATABASE()")
                .query(String.class)
                .single();

        assertThat(database).endsWith("_test");

        Flyway.configure()
                .dataSource(dataSource)
                .load()
                .migrate();

        email = "rate-limit-" + UUID.randomUUID()
                + "@example.com";

        userRepository.saveAndFlush(
                new User(
                        email,
                        passwordEncoder.encode(PASSWORD),
                        "로그인 제한 테스트"
                )
        );
    }

    @AfterEach
    void cleanup() {

        var keys = redis.keys(PREFIX + ":*");

        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
    }

    @Test
    void 다섯번_실패하면_이후_요청은_인증_전에_차단된다()
            throws Exception {

        String ip = "192.0.2.10";

        for (int i = 0; i < 5; i++) {

            login(email, "WrongPassword123!", ip)
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code")
                            .value("INVALID_CREDENTIALS"));
        }

        clearInvocations(authService);

        login(email, "WrongPassword123!", ip)
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code")
                        .value("TOO_MANY_REQUESTS"));

        // 잠금 중에는 올바른 비밀번호도 제한
        login(email, PASSWORD, ip)
                .andExpect(status().isTooManyRequests());

        // 기존 DB 조회 및 BCrypt 검증 경로를 호출하지 않음
        verify(authService, never()).login(any());

        // 다른 IP는 독립적으로 로그인 가능
        login(email, PASSWORD, "192.0.2.11")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.authenticated")
                        .value(true));
    }

    private ResultActions login(
            String email,
            String password,
            String ip
    ) throws Exception {

        return mvc.perform(
                post(LOGIN_URL)
                        .with(csrf())
                        .with(request -> {
                            request.setRemoteAddr(ip);
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                                objectMapper.writeValueAsString(
                                        Map.of(
                                                "email", email,
                                                "password", password
                                        )
                                )
                        )
        );
    }
}

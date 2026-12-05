package com.react.auth;

import com.react.auth.entity.User;
import com.react.auth.repository.UserRepository;
import com.react.auth.security.HostPrincipal;
import com.react.auth.service.WarmupAccountService;
import com.react.report.repository.ReportRequestRepository;
import com.react.room.dto.CreateRoomRequest;
import com.react.room.service.LectureRoomService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import javax.sql.DataSource;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
class WarmupAccountServiceIntegrationTest {

    private static final String PASSWORD = "a".repeat(48);

    @Autowired DataSource dataSource;
    @Autowired JdbcClient jdbc;
    @Autowired WarmupAccountService accounts;
    @Autowired UserRepository users;
    @Autowired PasswordEncoder passwords;
    @Autowired LectureRoomService rooms;
    @Autowired ReportRequestRepository reports;

    @BeforeEach
    void setup() {
        assertThat(jdbc.sql("SELECT DATABASE()").query(String.class).single())
                .isEqualTo("react_test");

        Flyway.configure().dataSource(dataSource).load().migrate();
    }

    @Test
    void 로그인이나_강연방_생성_전에_실패해도_계정을_정리한다() {
        String email = warmupEmail();

        long userId = accounts.create(email, PASSWORD);

        try {
            User user = users.findById(userId).orElseThrow();

            assertThat(user.isWarmupAccount()).isTrue();
            assertThat(passwords.matches(PASSWORD, user.getPasswordHash())).isTrue();

            // 계정 생성 응답 유실로 재실행하더라도 중복 생성하지 않는다.
            assertThat(accounts.create(email, PASSWORD)).isEqualTo(userId);

            assertThat(accounts.cleanup(email, PASSWORD)).isZero();

            assertThat(users.findById(userId)).isEmpty();

            // 이미 정리된 계정의 정리 명령을 재실행해도 안전하다.
            assertThat(accounts.cleanup(email, PASSWORD)).isZero();
        } finally {
            accounts.cleanup(email, PASSWORD);
        }
    }

    @Test
    void 강연방_생성_응답이_유실되거나_LIVE_상태에서_실패해도_정리한다() {
        String email = warmupEmail();

        long userId = accounts.create(email, PASSWORD);

        try {
            var authentication = authentication(userId, email);

            var room = rooms.create(
                    new CreateRoomRequest("WARMUP-TEST", "예열 복구 테스트"),
                    authentication
            );

            rooms.start(room.roomId(), authentication);

            assertThat(accounts.cleanup(email, PASSWORD)).isZero();

            assertThat(users.findById(userId)).isEmpty();

            assertThat(jdbc.sql("""
                            SELECT COUNT(*)
                            FROM lecture_rooms
                            WHERE id = ?
                            """)
                    .param(room.roomId())
                    .query(Integer.class).single()).isZero();
        } finally {
            accounts.cleanup(email, PASSWORD);
        }
    }

    @Test
    void 예열_계정과_이메일_형식이_같아도_일반_회원은_삭제하지_않는다() {
        String email = warmupEmail();

        User user = users.saveAndFlush(
                new User(
                        email,
                        passwords.encode(PASSWORD),
                        "일반 회원"
                )
        );

        try {
            assertThatThrownBy(() -> accounts.create(email, PASSWORD))
                    .isInstanceOf(IllegalStateException.class);

            assertThatThrownBy(() -> accounts.cleanup(email, PASSWORD))
                    .isInstanceOf(IllegalStateException.class);

            assertThat(users.findById(user.getId())).isPresent();
        } finally {
            users.deleteById(user.getId());
        }
    }

    @Test
    void 예열_계정의_비밀번호가_일치하지_않으면_삭제하지_않는다() {
        String email = warmupEmail();

        long userId = accounts.create(email, PASSWORD);

        try {
            assertThatThrownBy(() ->
                    accounts.cleanup(email, "b".repeat(48)))
                    .isInstanceOf(IllegalStateException.class);

            assertThat(users.findById(userId)).isPresent();
        } finally {
            accounts.cleanup(email, PASSWORD);
        }
    }

    @Test
    void 보고서가_생성됐더라도_정리하고_격리_실패를_확인할_수_있다() {
        String email = warmupEmail();

        long userId = accounts.create(email, PASSWORD);

        try {
            var authentication = authentication(userId, email);

            var room = rooms.create(
                    new CreateRoomRequest("WARMUP-REPORT", "보고서 격리 테스트"),
                    authentication
            );

            rooms.start(room.roomId(), authentication);
            rooms.end(room.roomId(), authentication);

            // 보고서 격리에 실패한 상황을 재현한다.
            reports.insertPending(room.roomId());

            assertThat(accounts.cleanup(email, PASSWORD)).isEqualTo(1);

            assertThat(reports.findByRoom(room.roomId())).isEmpty();
            assertThat(users.findById(userId)).isEmpty();
        } finally {
            accounts.cleanup(email, PASSWORD);
        }
    }

    private String warmupEmail() {
        String key = UUID.randomUUID()
                .toString()
                .replace("-", "")
                .substring(0, 24);

        return "warmup-" + key + "@example.test";
    }

    private UsernamePasswordAuthenticationToken authentication(
            long userId,
            String email
    ) {
        return UsernamePasswordAuthenticationToken.authenticated(
                new HostPrincipal(userId, email),
                null,
                List.of(new SimpleGrantedAuthority("ROLE_HOST"))
        );
    }
}

package com.react.ai;

import com.react.ai.config.AudienceAnalysisCallLimitProperties;
import com.react.ai.repository.AiLectureRoomLlmCallBudgetRepository;
import com.react.ai.service.AudienceAnalysisCallBudgetService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
class AudienceAnalysisCallBudgetIntegrationTest {
    @Autowired JdbcClient jdbc;
    @Autowired DataSource dataSource;
    @Autowired AudienceAnalysisCallBudgetService budget;
    @Autowired AiLectureRoomLlmCallBudgetRepository budgets;

    @BeforeEach
    void migrate() {
        assertThat(jdbc.sql("SELECT DATABASE()").query(String.class).single()).isEqualTo("react_test");
        Flyway.configure().dataSource(dataSource).load().migrate();
    }

    @Test
    void 천번째_호출_예약은_허용되고_천일번째는_차단된다() {
        long roomId = insertRoom();

        for (int call = 0; call < 1_000; call++) {
            assertThat(budget.tryReserve(roomId)).isTrue();
        }

        assertThat(budget.tryReserve(roomId)).isFalse();
        assertThat(budgets.reservedCallCount(roomId)).isEqualTo(1_000);
    }

    @Test
    void 강연방별_예산은_서로_독립적이고_새_서비스에서도_유지된다() {
        long firstRoomId = insertRoom();
        long secondRoomId = insertRoom();
        AudienceAnalysisCallBudgetService restarted = new AudienceAnalysisCallBudgetService(
                budgets, new AudienceAnalysisCallLimitProperties(2));

        assertThat(restarted.tryReserve(firstRoomId)).isTrue();
        assertThat(restarted.tryReserve(firstRoomId)).isTrue();
        assertThat(restarted.tryReserve(firstRoomId)).isFalse();
        assertThat(restarted.tryReserve(secondRoomId)).isTrue();

        assertThat(budgets.reservedCallCount(firstRoomId)).isEqualTo(2);
        assertThat(budgets.reservedCallCount(secondRoomId)).isEqualTo(1);
    }

    @Test
    void 동시_예약도_조건부_UPDATE로_상한을_초과하지_않는다() throws Exception {
        long roomId = insertRoom();
        int limit = 20;
        budgets.ensureRoom(roomId);
        ExecutorService executor = Executors.newFixedThreadPool(8);
        try {
            var tasks = new ArrayList<Callable<Boolean>>();
            for (int index = 0; index < 80; index++) {
                tasks.add(() -> budgets.reserveOne(roomId, limit));
            }
            int reserved = 0;
            for (Future<Boolean> future : executor.invokeAll(tasks)) {
                if (future.get()) {
                    reserved++;
                }
            }

            assertThat(reserved).isEqualTo(limit);
            assertThat(budgets.reservedCallCount(roomId)).isEqualTo(limit);
        } finally {
            executor.shutdownNow();
        }
    }

    private long insertRoom() {
        String key = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO users(email, password_hash, name, created_at) VALUES (?, 'hash', 'host', NOW())")
                .param(key + "@example.com").update();
        long hostId = jdbc.sql("SELECT id FROM users WHERE email = ?").param(key + "@example.com")
                .query(Long.class).single();
        jdbc.sql("""
                INSERT INTO lecture_rooms(host_user_id, title, join_code, status, created_at, started_at)
                VALUES (?, 'Gemini 호출 예산 테스트', ?, 'LIVE', NOW(), NOW())
                """).params(hostId, key).update();
        return jdbc.sql("SELECT id FROM lecture_rooms WHERE join_code = ?").param(key).query(Long.class).single();
    }
}

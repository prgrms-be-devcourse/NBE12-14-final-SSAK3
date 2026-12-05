package com.react.auth;

import com.react.ai.repository.AiAnalysisFinalizationRepository;
import com.react.ai.repository.AiAnalysisTargetRoomRepository;
import com.react.global.exception.BusinessException;
import com.react.report.repository.ReportRequestRepository;
import com.react.report.service.ReportRequestService;
import com.react.room.service.LectureRoomService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;

import javax.sql.DataSource;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
class WarmupIsolationIntegrationTest {

    @Autowired DataSource dataSource;
    @Autowired JdbcClient jdbc;
    @Autowired LectureRoomService rooms;
    @Autowired AiAnalysisTargetRoomRepository liveRooms;
    @Autowired AiAnalysisFinalizationRepository finalizations;
    @Autowired ReportRequestRepository reports;
    @Autowired ReportRequestService reportRequests;

    @BeforeEach
    void setup() {
        assertThat(jdbc.sql("SELECT DATABASE()").query(String.class).single())
                .isEqualTo("react_test");
        Flyway.configure().dataSource(dataSource).load().migrate();
    }

    @Test
    void 예열_계정의_강연방은_AI_분석과_보고서_생성에서_제외한다() {
        String key = UUID.randomUUID().toString();
        String email = "warmup-" + key + "@example.test";
        String normalEmail = key + "@example.com";

        long warmupUser = createUser(email, true);
        long normalUser = createUser(normalEmail, false);

        long warmupRoom = createRoom(warmupUser, key + "-warmup");
        long normalRoom = createRoom(normalUser, key + "-normal");

        try {
            assertThat(liveRooms.findLiveRoomsWithStartedAt())
                    .extracting(AiAnalysisTargetRoomRepository.LiveRoom::roomId)
                    .contains(normalRoom)
                    .doesNotContain(warmupRoom);

            rooms.end(warmupRoom,
                    new TestingAuthenticationToken(email, null, "ROLE_HOST"));

            assertThat(jdbc.sql("""
                            SELECT report_receipt_due
                            FROM lecture_rooms
                            WHERE id = ?
                            """)
                    .param(warmupRoom)
                    .query(Boolean.class).single()).isFalse();

            jdbc.sql("""
                    UPDATE lecture_rooms
                    SET status = 'ENDED', ended_at = NOW()
                    WHERE id = ?
                    """).param(normalRoom).update();

            assertThat(finalizations.findCandidates(Integer.MAX_VALUE))
                    .extracting(AiAnalysisFinalizationRepository.EndedRoom::roomId)
                    .contains(normalRoom)
                    .doesNotContain(warmupRoom);

            reportRequests.requestEndedRoom(warmupRoom);
            reportRequests.recoverReceipt(warmupRoom);

            assertThat(reports.findByRoom(warmupRoom)).isEmpty();

            assertThatThrownBy(() -> reportRequests.request(warmupRoom, email))
                    .isInstanceOf(BusinessException.class);

            assertThat(reports.findByRoom(warmupRoom)).isEmpty();
        } finally {
            jdbc.sql("DELETE FROM lecture_rooms WHERE id IN (?, ?)")
                    .params(warmupRoom, normalRoom).update();
            jdbc.sql("DELETE FROM users WHERE id IN (?, ?)")
                    .params(warmupUser, normalUser).update();
        }
    }

    private long createUser(String email, boolean warmup) {
        jdbc.sql("""
                INSERT INTO users(
                    email, password_hash, name, created_at, warmup_account
                )
                VALUES (?, 'hash', 'host', NOW(), ?)
                """).params(email, warmup).update();

        return jdbc.sql("SELECT id FROM users WHERE email = ?")
                .param(email).query(Long.class).single();
    }

    private long createRoom(long userId, String joinCode) {
        jdbc.sql("""
                INSERT INTO lecture_rooms(
                    host_user_id, title, join_code, status, created_at, started_at
                )
                VALUES (?, '강연', ?, 'LIVE', NOW(), NOW())
                """).params(userId, joinCode).update();

        return jdbc.sql("SELECT id FROM lecture_rooms WHERE join_code = ?")
                .param(joinCode).query(Long.class).single();
    }
}

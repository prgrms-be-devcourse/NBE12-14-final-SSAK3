package com.react.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.react.auth.entity.User;
import com.react.auth.repository.UserRepository;
import com.react.report.repository.ReportAttemptRepository;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import javax.sql.DataSource;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AccountWithdrawalIntegrationTest {
    private static final String URL = "/api/v1/auth/me/withdrawal";
    private static final String PASSWORD = "test-password-123!";
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired DataSource dataSource;
    @Autowired JdbcClient jdbc;
    @Autowired UserRepository users;
    @Autowired PasswordEncoder passwords;
    @Autowired ReportAttemptRepository attempts;
    private User host;
    private MockHttpSession session;

    @BeforeEach
    void setup() throws Exception {
        assertThat(jdbc.sql("SELECT DATABASE()").query(String.class).single()).isEqualTo("react_test");
        Flyway.configure().dataSource(dataSource).load().migrate();
        host = newHost();
        session = login(host.getEmail());
    }

    @Test
    void 탈퇴_확정은_현재_비밀번호와_최신_강연방_목록을_검증한다() throws Exception {
        long room = room(host, "READY");
        String token = preview().required("confirmationToken").asText();
        confirm(token, "wrong").andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_PASSWORD"));
        jdbc.sql("DELETE FROM lecture_rooms WHERE id=?").param(room).update();
        long replacement = room(host, "READY");
        confirm(token, PASSWORD).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("WITHDRAWAL_CHANGED"));
        String latest = preview().required("confirmationToken").asText();
        jdbc.sql("UPDATE lecture_rooms SET status='LIVE' WHERE id=?").param(replacement).update();
        confirm(latest, PASSWORD).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("LIVE_ROOM_EXISTS"));
        assertThat(preview().path("liveRoomId").asLong()).isEqualTo(replacement);
        assertThat(users.existsById(host.getId())).isTrue();
    }

    @Test
    void 본인_방의_전체_기록만_삭제하고_늦은_보고서_응답의_삭제를_재개한다() throws Exception {
        User other = newHost();
        long keptRoom = room(other, "ENDED");
        long ended = room(host, "ENDED");
        long second = room(host, "ENDED");
        room(host, "READY");
        long report = report(ended);
        long secondReport = report(second);
        var known = attempts.reserve(report, "{}").orElseThrow();
        String knownId = "resp_" + UUID.randomUUID();
        attempts.attach(known.attemptKey(), knownId).orElseThrow();
        var delayed = attempts.reserve(secondReport, "{}").orElseThrow();
        addLectureRecords(ended);

        JsonNode plan = preview();
        assertThat(plan.path("endedCount").asInt()).isEqualTo(2);
        assertThat(plan.path("readyCount").asInt()).isOne();
        assertThat(plan.path("reportCount").asInt()).isEqualTo(2);
        confirm(plan.required("confirmationToken").asText(), PASSWORD).andExpect(status().isAccepted());
        assertThat(users.existsById(host.getId())).isFalse();
        assertThat(jdbc.sql("SELECT id FROM lecture_rooms WHERE host_user_id=?").param(host.getId()).query(Long.class).list()).isEmpty();
        assertThat(jdbc.sql("SELECT id FROM lecture_rooms WHERE id=?").param(keptRoom).query(Long.class).single()).isEqualTo(keptRoom);
        assertThat(attempts.attach(delayed.attemptKey(), "resp_" + delayed.attemptKey())).isEmpty();
        assertThat(attempts.dueDeletes(100)).contains(knownId, "resp_" + delayed.attemptKey());
        attempts.finishDelete(knownId);
        attempts.finishDelete("resp_" + delayed.attemptKey());
        assertThat(jdbc.sql("SELECT COUNT(*) FROM withdrawn_report_attempts WHERE attempt_key IN (?, ?)")
                .params(known.attemptKey().toString(), delayed.attemptKey().toString()).query(Integer.class).single()).isZero();
        var replacement = users.saveAndFlush(new User(host.getEmail(), passwords.encode(PASSWORD), "새 강연자"));
        assertThat(replacement.getId()).isNotEqualTo(host.getId());
    }

    private void addLectureRecords(long room) {
        long participant = insert("""
                INSERT INTO lecture_participants(lecture_room_id,nickname,participant_token_hash,joined_at)
                VALUES(?,'청중',UUID(),NOW())
                """, room);
        long message = insert("INSERT INTO chat_messages(lecture_room_id,participant_id,content,received_at) VALUES(?,?,'질문',NOW())",
                room, participant);
        insert("INSERT INTO chat_messages(lecture_room_id,host_user_id,content,received_at) VALUES(?,?,'답변',NOW())", room, host.getId());
        long analysis = insert("""
                INSERT INTO ai_analyses(lecture_room_id,window_start_at,window_end_at,status,created_at)
                VALUES(?,NOW(),NOW(),'COMPLETED',NOW())
                """, room);
        long group = insert("""
                INSERT INTO ai_topic_groups(analysis_id,topic,category,summary,created_at,answered_by_user_id)
                VALUES(?,'주제','QUESTION','요약',NOW(),?)
                """, analysis, host.getId());
        insert("INSERT INTO ai_topic_group_messages(topic_group_id,chat_message_id) VALUES(?,?)", group, message);
        long poll = insert("INSERT INTO polls(lecture_room_id,question,status,created_at,closes_at) VALUES(?,'투표','CLOSED',NOW(),NOW())", room);
        long option = insert("INSERT INTO poll_options(poll_id,content,display_order) VALUES(?,'선택',1)", poll);
        insert("INSERT INTO poll_responses(poll_id,poll_option_id,participant_id,responded_at) VALUES(?,?,?,NOW())", poll, option, participant);
        long stt = insert("INSERT INTO stt_sessions(lecture_room_id,status,started_at) VALUES(?,'STOPPED',NOW())", room);
        insert("""
                INSERT INTO stt_segments(stt_session_id,segment_key,transcript,segment_start_at,segment_end_at,received_at)
                VALUES(?,UUID(),'발언',NOW(),NOW(),NOW())
                """, stt);
        insert("INSERT INTO stt_gaps(stt_session_id,event_key,started_at,reason) VALUES(?,UUID(),NOW(),'ERROR')", stt);
    }

    @Test
    void PDF_신청_테이블이_설치된_경우_본인_신청부터_삭제한다() throws Exception {
        // V19가 없는 브랜치에서도 PDF 신청과 보고서 사이의 삭제 순서를 검증한다.
        boolean installed = jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM information_schema.tables
                              WHERE table_schema=DATABASE() AND table_name='report_exports')
                """).query(Boolean.class).single();
        if (!installed) {
            jdbc.sql("""
                    CREATE TABLE report_exports(
                        id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, host_user_id BIGINT NOT NULL,
                        request_key CHAR(36) NOT NULL, created_at DATETIME NOT NULL, expires_at DATETIME NOT NULL,
                        FOREIGN KEY(host_user_id) REFERENCES users(id))
                    """).update();
        }
        try {
            if (!installed) {
                jdbc.sql("""
                        CREATE TABLE report_export_items(
                            id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, export_id BIGINT NOT NULL,
                            report_id BIGINT NOT NULL, dispatch_after DATETIME NOT NULL,
                            FOREIGN KEY(export_id) REFERENCES report_exports(id) ON DELETE CASCADE,
                            FOREIGN KEY(report_id) REFERENCES lecture_reports(id))
                        """).update();
            }
            User other = newHost();
            long ownExport = export(host);
            long otherExport = export(other);
            confirm(preview().required("confirmationToken").asText(), PASSWORD).andExpect(status().isAccepted());
            assertThat(jdbc.sql("SELECT COUNT(*) FROM report_export_items WHERE export_id=?").param(ownExport)
                    .query(Integer.class).single()).isZero();
            assertThat(jdbc.sql("SELECT COUNT(*) FROM report_export_items WHERE export_id=?").param(otherExport)
                    .query(Integer.class).single()).isOne();
        } finally {
            if (!installed) {
                jdbc.sql("DROP TABLE IF EXISTS report_export_items").update();
                jdbc.sql("DROP TABLE report_exports").update();
            }
        }
    }

    private long export(User user) {
        long report = report(room(user, "ENDED"));
        long header = insert("""
                INSERT INTO report_exports(host_user_id,request_key,created_at,expires_at) VALUES(?,UUID(),NOW(),NOW())
                """, user.getId());
        insert("INSERT INTO report_export_items(export_id,report_id,dispatch_after) VALUES(?,?,NOW())", header, report);
        return header;
    }

    private User newHost() {
        return users.saveAndFlush(new User(UUID.randomUUID() + "@example.com", passwords.encode(PASSWORD), "강연자"));
    }

    private long room(User owner, String state) {
        return insert("INSERT INTO lecture_rooms(host_user_id,title,join_code,status,created_at) VALUES(?,'강연',UUID(),?,NOW())",
                owner.getId(), state);
    }

    private long report(long room) {
        return insert("INSERT INTO lecture_reports(lecture_room_id,status,created_at) VALUES(?,'PENDING',NOW())", room);
    }

    private long insert(String sql, Object... params) {
        var key = new GeneratedKeyHolder();
        jdbc.sql(sql).params(params).update(key);
        return key.getKey().longValue();
    }

    private MockHttpSession login(String email) throws Exception {
        return (MockHttpSession) mvc.perform(post("/api/v1/auth/login").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("email", email, "password", PASSWORD))))
                .andExpect(status().isOk()).andReturn().getRequest().getSession(false);
    }

    private JsonNode preview() throws Exception {
        byte[] body = mvc.perform(get(URL).session(session)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        return json.readTree(body).required("data");
    }

    private ResultActions confirm(String token, String password) throws Exception {
        return mvc.perform(post(URL).session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("confirmationToken", token, "password", password))));
    }
}

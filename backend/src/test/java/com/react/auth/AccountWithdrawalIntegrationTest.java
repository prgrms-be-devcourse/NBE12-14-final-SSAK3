package com.react.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.react.auth.entity.SocialIdentity;
import com.react.auth.entity.User;
import com.react.auth.repository.SocialIdentityRepository;
import com.react.auth.repository.UserRepository;
import com.react.auth.security.WithdrawalReauthentication;
import com.react.report.repository.ReportAttemptRepository;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
    @Autowired SocialIdentityRepository identities;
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
        JsonNode plan = preview();
        assertThat(plan.required("socialProvider").isNull()).isTrue();
        assertThat(plan.required("socialReauthenticated").asBoolean()).isFalse();
        String token = plan.required("confirmationToken").asText();
        confirm(token, null).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_INPUT"));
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

    @ParameterizedTest
    @ValueSource(strings = {"google", "naver"})
    void 소셜_탈퇴는_같은_세션과_계정의_연결된_제공자_확인을_요구한다(String provider) throws Exception {
        long userId = host.getId();
        identities.saveAndFlush(new SocialIdentity(host, provider, UUID.randomUUID().toString()));
        JsonNode plan = preview();
        String token = plan.required("confirmationToken").asText();
        assertThat(plan.required("socialProvider").asText()).isEqualTo(provider);
        assertThat(plan.required("socialReauthenticated").asBoolean()).isFalse();
        // 이메일 로그인이 가능한 소셜 회원도 비밀번호만으로는 탈퇴할 수 없다.
        expectReauthentication(confirm(token, PASSWORD));

        MockHttpSession otherSession = login(host.getEmail());
        WithdrawalReauthentication.grant(otherSession, userId, provider);
        expectReauthentication(confirm(token, null));
        WithdrawalReauthentication.grant(session, userId, provider.equals("naver") ? "google" : "naver");
        expectReauthentication(confirm(token, null));
        WithdrawalReauthentication.grant(session, userId + 1, provider);
        expectReauthentication(confirm(token, null));
        assertThat(users.existsById(userId)).isTrue();

        WithdrawalReauthentication.grant(session, userId, provider);
        assertThat(preview().required("socialReauthenticated").asBoolean()).isTrue();
        long liveRoom = room(host, "LIVE");
        confirm(token, null).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("LIVE_ROOM_EXISTS"));
        jdbc.sql("UPDATE lecture_rooms SET status='ENDED' WHERE id=?").param(liveRoom).update();
        confirm(token, null).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("WITHDRAWAL_CHANGED"));
        var latest = preview();
        assertThat(latest.required("socialReauthenticated").asBoolean()).isTrue();
        confirm(latest.required("confirmationToken").asText(), null).andExpect(status().isAccepted());
        assertThat(users.existsById(userId)).isFalse();
        assertThat(identities.findByUserId(userId)).isEmpty();
        assertThat(session.isInvalid()).isTrue();
        assertThat(otherSession.isInvalid()).isTrue();
    }

    private void expectReauthentication(ResultActions confirm) throws Exception {
        confirm.andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("SOCIAL_REAUTHENTICATION_REQUIRED"));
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
        jdbc.sql("""
                INSERT INTO ai_lecture_room_llm_call_budgets
                (lecture_room_id, reserved_call_count, created_at, updated_at)
                VALUES (?, 1, NOW(), NOW()), (?, 1, NOW(), NOW())
                """).params(ended, keptRoom).update();

        JsonNode plan = preview();
        assertThat(plan.path("endedCount").asInt()).isEqualTo(2);
        assertThat(plan.path("readyCount").asInt()).isOne();
        assertThat(plan.path("reportCount").asInt()).isEqualTo(2);
        confirm(plan.required("confirmationToken").asText(), PASSWORD).andExpect(status().isAccepted());
        assertThat(jdbc.sql("SELECT COUNT(*) FROM ai_lecture_room_llm_call_budgets WHERE lecture_room_id=?")
                .param(ended).query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM ai_lecture_room_llm_call_budgets WHERE lecture_room_id=?")
                .param(keptRoom).query(Integer.class).single()).isOne();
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
    void 탈퇴하면_본인의_PDF_신청과_재시도_기록만_삭제한다() throws Exception {
        User other = newHost();
        long ownExport = export(host);
        long otherExport = export(other);
        confirm(preview().required("confirmationToken").asText(), PASSWORD).andExpect(status().isAccepted());
        assertThat(jdbc.sql("SELECT COUNT(*) FROM report_export_items WHERE export_id=?").param(ownExport)
                .query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM report_export_retries WHERE export_id=?").param(ownExport)
                .query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM report_export_items WHERE export_id=?").param(otherExport)
                .query(Integer.class).single()).isOne();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM report_export_retries WHERE export_id=?").param(otherExport)
                .query(Integer.class).single()).isOne();
    }

    private long export(User user) {
        long report = report(room(user, "ENDED"));
        long header = insert("""
                INSERT INTO report_exports(host_user_id,request_key,created_at,expires_at) VALUES(?,UUID(),NOW(),NOW())
                """, user.getId());
        insert("INSERT INTO report_export_items(export_id,report_id,dispatch_after) VALUES(?,?,NOW())", header, report);
        jdbc.sql("INSERT INTO report_export_retries(export_id,request_key) VALUES(?,UUID())").param(header).update();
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
        Map<String, String> body = password == null ? Map.of("confirmationToken", token)
                : Map.of("confirmationToken", token, "password", password);
        return mvc.perform(post(URL).session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(body)));
    }
}

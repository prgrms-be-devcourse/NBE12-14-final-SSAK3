package com.react.poll;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.react.poll.dto.CreatePollRequest;
import com.react.poll.dto.PollView;
import com.react.poll.entity.PollType;
import com.react.poll.service.PollService;
import com.react.room.service.LectureParticipantService;
import jakarta.servlet.http.Cookie;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.react.room.RecordingNotice.CURRENT_VERSION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/** 방별 청중 쿠키를 사용하는 투표 응답 API의 인증, 중복 요청과 선택 변경을 검증한다. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PollRespondApiTest {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcClient jdbc;
    @Autowired DataSource dataSource;
    @Autowired PollService service;
    @MockitoSpyBean LectureParticipantService participants;
    private long room;
    private String joinCode;
    private String hostEmail;
    private PollView poll;

    @BeforeEach
    void prepare() {
        assertThat(jdbc.sql("SELECT DATABASE()").query(String.class).single()).endsWith("_test");
        Flyway.configure().dataSource(dataSource).load().migrate();
        hostEmail = UUID.randomUUID() + "@example.com";
        long host = insert("INSERT INTO users(email,password_hash,name,created_at) VALUES (?, 'hash', '강연자', ?)",
                hostEmail, LocalDateTime.now(SEOUL));
        room = newRoom(host);
        joinCode = joinCodeOf(room);
        poll = service.create(room, hostEmail, new CreatePollRequest(PollType.UNDERSTANDING, null, null, 60));
    }

    @Test
    void participantCookieRespondsAndChangesChoice() throws Exception {
        Cookie cookie = join(joinCode, room);

        MvcResult first = respond(room, poll.pollId(), optionId(0), cookie);
        assertThat(first.getResponse().getStatus()).isEqualTo(200);
        assertThat(data(first).path("changed").asBoolean()).isTrue();
        assertThat(data(first).path("optionId").asLong()).isEqualTo(optionId(0));

        MvcResult changed = respond(room, poll.pollId(), optionId(1), cookie);
        assertThat(changed.getResponse().getStatus()).isEqualTo(200);
        assertThat(data(changed).path("changed").asBoolean()).isTrue();
        assertThat(data(changed).path("optionId").asLong()).isEqualTo(optionId(1));
        assertThat(data(first).path("participantId").asLong()).isEqualTo(data(changed).path("participantId").asLong());

        // 저장 시각이 초 단위이므로 같은 초의 잘못된 재저장도 구별할 수 있게 기존 시각을 앞당긴다.
        jdbc.sql("UPDATE poll_responses SET responded_at = responded_at - INTERVAL 5 SECOND WHERE poll_id = ?")
                .param(poll.pollId()).update();
        String mine = "/api/v1/rooms/{r}/polls/" + poll.pollId() + "/responses/me";
        JsonNode savedAt = data(get(room, mine, cookie)).required("respondedAt");
        assertThat(savedAt.isTextual()).isTrue();
        MvcResult same = respond(room, poll.pollId(), optionId(1), cookie);
        assertThat(same.getResponse().getStatus()).isEqualTo(200);
        assertThat(data(same).path("changed").asBoolean()).isFalse();
        assertThat(data(same).required("respondedAt")).isEqualTo(savedAt);
        assertThat(data(get(room, mine, cookie)).required("respondedAt")).isEqualTo(savedAt);
        assertThat(responses()).isEqualTo(1);
    }

    @Test
    void concurrentIdenticalFirstResponsesStoreOneAnswer() throws Exception {
        Cookie cookie = join(joinCode, room);
        long choice = optionId(0);
        var together = new CyclicBarrier(2);
        Callable<MvcResult> click = () -> {
            together.await(5, TimeUnit.SECONDS);
            return respond(room, poll.pollId(), choice, cookie);
        };
        var workers = Executors.newFixedThreadPool(2);
        try {
            var firstClick = workers.submit(click);
            var secondClick = workers.submit(click);
            MvcResult first = firstClick.get(10, TimeUnit.SECONDS);
            MvcResult second = secondClick.get(10, TimeUnit.SECONDS);
            assertThat(first.getResponse().getStatus()).isEqualTo(200);
            assertThat(second.getResponse().getStatus()).isEqualTo(200);
            JsonNode firstBody = data(first);
            JsonNode secondBody = data(second);
            assertThat(List.of(firstBody.required("changed").booleanValue(), secondBody.required("changed").booleanValue()))
                    .containsExactlyInAnyOrder(true, false);
            assertThat(firstBody.required("optionId").longValue()).isEqualTo(choice);
            assertThat(secondBody.required("optionId").longValue()).isEqualTo(choice);
            assertThat(firstBody.required("respondedAt").isTextual()).isTrue();
            assertThat(secondBody.required("respondedAt")).isEqualTo(firstBody.required("respondedAt"));
            assertThat(responses()).isEqualTo(1);
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void changingChoiceAfterClosureReturnsConflictAndPreservesAnswer() throws Exception {
        Cookie cookie = join(joinCode, room);
        MvcResult first = respond(room, poll.pollId(), optionId(0), cookie);
        assertThat(first.getResponse().getStatus()).isEqualTo(200);
        service.close(room, poll.pollId(), hostEmail);

        MvcResult rejected = respond(room, poll.pollId(), optionId(1), cookie);
        assertThat(rejected.getResponse().getStatus()).isEqualTo(409);
        assertThat(json.readTree(rejected.getResponse().getContentAsString()).required("code").asText())
                .isEqualTo("POLL_CLOSED");
        String mine = "/api/v1/rooms/{r}/polls/" + poll.pollId() + "/responses/me";
        JsonNode saved = data(get(room, mine, cookie));
        assertThat(saved.required("optionId").longValue()).isEqualTo(optionId(0));
        assertThat(saved.required("respondedAt")).isEqualTo(data(first).required("respondedAt"));
        assertThat(responses()).isEqualTo(1);
    }

    @Test
    void withoutCookieIsUnauthenticatedAndNothingIsSaved() throws Exception {
        MvcResult result = respond(room, poll.pollId(), optionId(0));

        assertThat(result.getResponse().getStatus()).isEqualTo(401);
        assertThat(responses()).isZero();
    }

    @Test
    void cookieOfAnotherRoomIsRejected() throws Exception {
        long otherRoom = newRoom(jdbc.sql("SELECT host_user_id FROM lecture_rooms WHERE id = ?")
                .param(room).query(Long.class).single());
        Cookie other = join(joinCodeOf(otherRoom), otherRoom);
        // 다른 방 토큰을 이 방 쿠키 이름에 실어 보내도 참여자 소속이 달라 받지 않는다.
        Cookie forged = new Cookie("PARTICIPANT_SESSION_" + room, other.getValue());

        MvcResult result = respond(room, poll.pollId(), optionId(0), forged);

        assertThat(result.getResponse().getStatus()).isEqualTo(403);
        assertThat(responses()).isZero();
    }

    @Test
    void participantIsVerifiedInsideTheResponseTransaction() throws Exception {
        Cookie cookie = join(joinCode, room);
        AtomicReference<String> seen = new AtomicReference<>();
        doAnswer(invocation -> {
            // 참여자 확인이 응답 저장 트랜잭션(쓰기, READ_COMMITTED) 안에서 실행되어야 커넥션을 한 번만 빌린다.
            seen.set(TransactionSynchronizationManager.isActualTransactionActive()
                    + "/" + TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                    + "/" + TransactionSynchronizationManager.getCurrentTransactionIsolationLevel());
            return invocation.callRealMethod();
        }).when(participants).me(anyLong(), any());

        MvcResult result = respond(room, poll.pollId(), optionId(0), cookie);

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(seen.get()).isEqualTo("true/false/" + java.sql.Connection.TRANSACTION_READ_COMMITTED);
        assertThat(responses()).isEqualTo(1);
    }

    @Test
    void missingCookieIsCheckedBeforeMissingOptionId() throws Exception {
        MvcResult result = mvc.perform(put("/api/v1/rooms/{r}/polls/{p}/responses/me", room, poll.pollId())
                .with(csrf()).contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(401);
        assertThat(responses()).isZero();
    }

    @Test
    void missingOptionIdIsBadRequestAndRequestWithoutCsrfIsForbidden() throws Exception {
        Cookie cookie = join(joinCode, room);

        MvcResult missing = mvc.perform(put("/api/v1/rooms/{r}/polls/{p}/responses/me", room, poll.pollId())
                .with(csrf()).cookie(cookie).contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn();
        assertThat(missing.getResponse().getStatus()).isEqualTo(400);

        MvcResult noCsrf = mvc.perform(put("/api/v1/rooms/{r}/polls/{p}/responses/me", room, poll.pollId())
                .cookie(cookie).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("optionId", optionId(0))))).andReturn();
        assertThat(noCsrf.getResponse().getStatus()).isEqualTo(403);
        assertThat(responses()).isZero();
    }

    @Test
    void participantListsPollsWithoutResultsAndOtherRoomCookieIsRejected() throws Exception {
        Cookie cookie = join(joinCode, room);
        respond(room, poll.pollId(), optionId(0), cookie);

        MvcResult list = get(room, "/api/v1/rooms/{r}/polls", cookie);
        assertThat(list.getResponse().getStatus()).isEqualTo(200);
        JsonNode first = data(list).path("polls").get(0);
        assertThat(first.path("pollId").asLong()).isEqualTo(poll.pollId());
        assertThat(first.path("options")).hasSize(3);
        assertThat(first.path("closesAt").asText()).isNotEmpty();
        // 청중에게는 응답 인원·선택 결과를 내려주지 않는다.
        assertThat(first.toString()).doesNotContain("count", "percentage", "totalParticipants");

        assertThat(get(room, "/api/v1/rooms/{r}/polls").getResponse().getStatus()).isEqualTo(401);

        long otherRoom = newRoom(jdbc.sql("SELECT host_user_id FROM lecture_rooms WHERE id = ?")
                .param(room).query(Long.class).single());
        Cookie other = join(joinCodeOf(otherRoom), otherRoom);
        Cookie forged = new Cookie("PARTICIPANT_SESSION_" + room, other.getValue());
        assertThat(get(room, "/api/v1/rooms/{r}/polls", forged).getResponse().getStatus()).isEqualTo(403);
    }

    @Test
    void myResponseRestoresChoiceAndIsEmptyBeforeAnswering() throws Exception {
        Cookie cookie = join(joinCode, room);
        String path = "/api/v1/rooms/{r}/polls/" + poll.pollId() + "/responses/me";

        JsonNode empty = data(get(room, path, cookie));
        assertThat(empty.path("pollId").asLong()).isEqualTo(poll.pollId());
        assertThat(empty.path("optionId").isNull()).isTrue();
        assertThat(empty.path("respondedAt").isNull()).isTrue();

        respond(room, poll.pollId(), optionId(1), cookie);
        MvcResult restored = get(room, path, cookie);
        assertThat(restored.getResponse().getStatus()).isEqualTo(200);
        assertThat(data(restored).path("optionId").asLong()).isEqualTo(optionId(1));
        assertThat(data(restored).path("respondedAt").asText()).isNotEmpty();

        assertThat(get(room, path).getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    void myResponseOfPollInAnotherRoomIsNotFound() throws Exception {
        long otherRoom = newRoom(jdbc.sql("SELECT host_user_id FROM lecture_rooms WHERE id = ?")
                .param(room).query(Long.class).single());
        Cookie cookie = join(joinCodeOf(otherRoom), otherRoom);

        MvcResult result = get(otherRoom, "/api/v1/rooms/{r}/polls/" + poll.pollId() + "/responses/me", cookie);

        assertThat(result.getResponse().getStatus()).isEqualTo(404);
    }

    private MvcResult get(long roomId, String path, Cookie... cookies) throws Exception {
        var request = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path, roomId);
        if (cookies.length > 0) {
            request.cookie(cookies);
        }
        return mvc.perform(request).andReturn();
    }

    private Cookie join(String code, long roomId) throws Exception {
        MvcResult result = mvc.perform(post("/api/v1/public/rooms/{joinCode}/participants", code)
                .with(csrf())
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("nickname", "청중", "recordingNoticeVersion", CURRENT_VERSION)))).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(201);
        String name = "PARTICIPANT_SESSION_" + roomId;
        String first = result.getResponse().getHeader(HttpHeaders.SET_COOKIE).split(";", 2)[0];
        return new Cookie(name, first.substring(name.length() + 1));
    }

    private MvcResult respond(long roomId, long pollId, long optionId, Cookie... cookies) throws Exception {
        var request = put("/api/v1/rooms/{r}/polls/{p}/responses/me", roomId, pollId)
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("optionId", optionId)));
        if (cookies.length > 0) {
            request.cookie(cookies);
        }
        return mvc.perform(request).andReturn();
    }

    private JsonNode data(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsString()).path("data");
    }

    private long optionId(int index) {
        return poll.options().get(index).optionId();
    }

    private long responses() {
        return jdbc.sql("SELECT COUNT(*) FROM poll_responses WHERE poll_id = ?").param(poll.pollId())
                .query(Long.class).single();
    }

    private String joinCodeOf(long roomId) {
        return jdbc.sql("SELECT join_code FROM lecture_rooms WHERE id = ?").param(roomId).query(String.class).single();
    }

    private long newRoom(long host) {
        return insert("""
                INSERT INTO lecture_rooms(host_user_id,title,join_code,status,created_at)
                VALUES (?, 'test', ?, 'LIVE', ?)
                """, host, UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase(),
                LocalDateTime.now(SEOUL));
    }

    private long insert(String sql, Object... params) {
        var keys = new GeneratedKeyHolder();
        jdbc.sql(sql).params(params).update(keys);
        return keys.getKey().longValue();
    }
}

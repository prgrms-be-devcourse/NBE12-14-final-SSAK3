package com.react.room;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.react.auth.entity.User;
import com.react.auth.repository.UserRepository;
import com.react.room.entity.LectureRoom;
import com.react.room.repository.LectureRoomRepository;
import com.react.room.service.LectureParticipantService;
import jakarta.servlet.http.Cookie;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.messaging.MessageHandler;
import org.springframework.messaging.SubscribableChannel;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static com.react.room.RecordingNotice.CURRENT_VERSION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ConfusionSignalApiTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired DataSource dataSource;
    @Autowired JdbcClient jdbc;
    @Autowired UserRepository users;
    @Autowired LectureRoomRepository rooms;
    @Autowired LectureParticipantService participants;
    @Autowired PlatformTransactionManager transactions;
    @Autowired @Qualifier("brokerChannel") SubscribableChannel brokerChannel;
    private User host;
    private LectureRoom room;
    private Cookie cookie;
    private String countUrl;
    private String myUrl;

    @BeforeEach
    void prepare() {
        assertThat(jdbc.sql("SELECT DATABASE()").query(String.class).single()).endsWith("_test");
        Flyway.configure().dataSource(dataSource).load().migrate();
        host = newHost();
        room = newRoom();
        cookie = join(room);
        countUrl = "/api/v1/rooms/" + room.getId() + "/confusion-signals";
        myUrl = countUrl + "/me";
    }

    @Test
    void liveParticipantsCanSubmitAndRestoreTheirOwnSignalAndOnlyOwnerReadsCount() throws Exception {
        mvc.perform(post(myUrl).with(csrf()).cookie(cookie))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ROOM_NOT_LIVE"));
        room.start();
        rooms.saveAndFlush(room);
        mvc.perform(get(myUrl).cookie(cookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.expiresAt").isEmpty());
        mvc.perform(post(myUrl).cookie(cookie)).andExpect(status().isForbidden());
        var response = mvc.perform(post(myUrl).with(csrf()).cookie(cookie)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        var receipt = json.readTree(response).required("data");
        long expiresAt = receipt.required("expiresAt").longValue();
        assertThat(expiresAt - receipt.required("serverTime").longValue()).isEqualTo(60_000);
        mvc.perform(post(myUrl).with(csrf()).cookie(cookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.expiresAt").value(expiresAt));
        mvc.perform(get(myUrl).cookie(cookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.expiresAt").value(expiresAt));
        mvc.perform(get(countUrl).with(user(host.getEmail()).roles("HOST")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.count").value(1))
                .andExpect(jsonPath("$.data.revision").isNumber())
                .andExpect(jsonPath("$.data.participantId").doesNotExist());

        room.end();
        rooms.saveAndFlush(room);
        mvc.perform(post(myUrl).with(csrf()).cookie(cookie))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ROOM_NOT_LIVE"));
    }

    @Test
    void roomSessionAndRoleBoundariesApplyToEachEndpoint() throws Exception {
        Cookie foreignToken = new Cookie(cookie.getName(), join(newRoom()).getValue());
        mvc.perform(post(myUrl).with(csrf())).andExpect(status().isUnauthorized());
        mvc.perform(post(myUrl).with(csrf()).cookie(foreignToken)).andExpect(status().isForbidden());
        mvc.perform(get(myUrl).cookie(foreignToken)).andExpect(status().isForbidden());
        mvc.perform(get(countUrl).cookie(cookie)).andExpect(status().isUnauthorized());
        mvc.perform(get(countUrl).with(user(newHost().getEmail()).roles("HOST")))
                .andExpect(status().isForbidden());
    }

    @Test
    void concurrentParticipantsAndRetriesSendOneCountPerPersonAndOneHighlight() throws Exception {
        room.start();
        rooms.saveAndFlush(room);
        List<Cookie> clicks = List.of(cookie, cookie, cookie, join(room), join(room), join(room), join(room), join(room));
        var start = new CyclicBarrier(clicks.size());
        var frames = new ConcurrentLinkedQueue<JsonNode>();
        String destination = "/topic/rooms/" + room.getId() + "/confusion-signals";
        MessageHandler collect = message -> {
            if (destination.equals(SimpMessageHeaderAccessor.getDestination(message.getHeaders()))) {
                try {
                    frames.add(json.readTree((byte[]) message.getPayload()));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        };
        brokerChannel.subscribe(collect);
        try (var workers = Executors.newFixedThreadPool(clicks.size())) {
            List<Future<Long>> responses = new ArrayList<>();
            for (Cookie participant : clicks) {
                responses.add(workers.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    MvcResult result = mvc.perform(post(myUrl).with(csrf()).cookie(participant))
                            .andExpect(status().isOk()).andReturn();
                    return json.readTree(result.getResponse().getContentAsByteArray()).at("/data/expiresAt").longValue();
                }));
            }
            List<Long> expiries = new ArrayList<>();
            for (var response : responses) {
                expiries.add(response.get(10, TimeUnit.SECONDS));
            }
            assertThat(expiries.subList(0, 3)).containsOnly(expiries.getFirst());
            mvc.perform(get(countUrl).with(user(host.getEmail()).roles("HOST")))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.count").value(6));
            var byRevision = frames.stream()
                    .sorted(Comparator.comparingLong(frame -> frame.at("/data/revision").longValue())).toList();
            assertThat(byRevision).extracting(frame -> frame.at("/data/count").intValue()).containsExactly(1, 2, 3, 4, 5, 6);
            assertThat(byRevision).extracting(frame -> frame.required("thresholdReached").booleanValue())
                    .containsExactly(false, false, true, false, false, false);
        } finally {
            brokerChannel.unsubscribe(collect);
        }
    }

    @ParameterizedTest(name = "signalFirst={0}")
    @ValueSource(booleans = {true, false})
    void signalAndRoomEndRespectWhicheverRequestLockedTheRoomFirst(boolean signalFirst) throws Exception {
        room.start();
        rooms.saveAndFlush(room);
        var signal = post(myUrl).with(csrf()).cookie(cookie);
        var end = post("/api/v1/rooms/{roomId}/end", room.getId()).with(csrf()).with(user(host.getEmail()).roles("HOST"));
        var started = new CountDownLatch(1);
        try (var worker = Executors.newSingleThreadExecutor()) {
            var transaction = transactions.getTransaction(new DefaultTransactionDefinition());
            Future<MvcResult> waiting;
            try {
                mvc.perform(signalFirst ? signal : end).andExpect(status().isOk());
                MockHttpServletRequestBuilder second = signalFirst ? end : signal;
                waiting = worker.submit(() -> {
                    started.countDown();
                    return mvc.perform(second).andReturn();
                });
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> waiting.get(300, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                transactions.commit(transaction);
            } finally {
                if (!transaction.isCompleted()) {
                    transactions.rollback(transaction);
                }
            }
            var response = waiting.get(10, TimeUnit.SECONDS).getResponse();
            assertThat(response.getStatus()).isEqualTo(signalFirst ? 200 : 409);
            if (!signalFirst) {
                assertThat(json.readTree(response.getContentAsByteArray()).required("code").textValue())
                        .isEqualTo("ROOM_NOT_LIVE");
            }
        }
        mvc.perform(post(myUrl).with(csrf()).cookie(cookie)).andExpect(status().isConflict());
        mvc.perform(get(countUrl).with(user(host.getEmail()).roles("HOST"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.count").value(signalFirst ? 1 : 0));
    }

    private User newHost() {
        return users.saveAndFlush(new User(UUID.randomUUID() + "@example.com", "hash", "강연자"));
    }

    private LectureRoom newRoom() {
        return rooms.saveAndFlush(new LectureRoom(host, "헷갈림 신호", null, UUID.randomUUID().toString()));
    }

    private Cookie join(LectureRoom target) {
        var participant = participants.join(target.getJoinCode(), "청중", UUID.randomUUID().toString(), Map.of(), CURRENT_VERSION);
        return new Cookie("PARTICIPANT_SESSION_" + target.getId(), participant.rawToken());
    }
}

package com.react.poll;

import com.react.poll.dto.CreatePollRequest;
import com.react.poll.dto.PollResultView;
import com.react.poll.dto.PollView;
import com.react.poll.entity.PollType;
import com.react.poll.service.PollService;
import com.react.room.service.LectureRoomService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 투표 마감·강연 종료가 잠금을 기다리는 동안 커밋된 응답과 투표를 놓치지 않는지 확인한다.
 * 기다린 뒤의 조회가 트랜잭션 시작 무렵의 스냅숏을 읽으면, 그 사이 커밋된 응답이 마감 분모에서 빠져 응답률이 100%를 넘거나,
 * 그 사이 만들어진 투표가 종료된 강연방에 열린 채로 남는다.
 * WebSocket 접속이 없는 테스트라 마감 분모는 응답자 수와 같다.
 */
@SpringBootTest
@ActiveProfiles("test")
class PollCloseSnapshotTest {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    @Autowired JdbcClient jdbc;
    @Autowired DataSource dataSource;
    @Autowired PollService service;
    @Autowired LectureRoomService roomService;
    @Autowired PlatformTransactionManager transactionManager;
    private String hostEmail;
    private long room;
    private final CountDownLatch release = new CountDownLatch(1);

    @BeforeEach
    void prepare() {
        assertThat(jdbc.sql("SELECT DATABASE()").query(String.class).single()).endsWith("_test");
        Flyway.configure().dataSource(dataSource).load().migrate();
        hostEmail = UUID.randomUUID() + "@example.com";
        long host = insert("INSERT INTO users(email,password_hash,name,created_at) VALUES (?, 'hash', '강연자', ?)",
                hostEmail, LocalDateTime.now(SEOUL));
        room = insert("""
                INSERT INTO lecture_rooms(host_user_id,title,join_code,status,created_at,started_at)
                VALUES (?, 'test', ?, 'LIVE', ?, ?)
                """, host, UUID.randomUUID().toString(), LocalDateTime.now(SEOUL), LocalDateTime.now(SEOUL));
    }

    @AfterEach
    void releaseHeld() {
        release.countDown();
    }

    @Test
    void 수동_마감은_기다리는_동안_커밋된_응답을_분모에_넣는다() throws Exception {
        PollView poll = newPoll();
        CompletableFuture<Void> held = holdResponse(poll, newParticipant());

        CompletableFuture<Void> closing = CompletableFuture.runAsync(() -> service.close(room, poll.pollId(), hostEmail));
        assertWaiting(closing);
        release.countDown();
        held.get(5, TimeUnit.SECONDS);
        closing.get(5, TimeUnit.SECONDS);

        assertCounted(service.results(room, poll.pollId(), hostEmail), 1);
    }

    @Test
    void 시간_만료_마감은_기다리는_동안_커밋된_응답을_분모에_넣는다() throws Exception {
        PollView poll = newPoll();
        // 응답을 붙잡아 둔 사이에 제한 시간이 지나도록 마감 시각을 2초 뒤로 당긴다.
        jdbc.sql("UPDATE polls SET closes_at = ? WHERE id = ?")
                .params(LocalDateTime.now(SEOUL).plusSeconds(2), poll.pollId()).update();
        CompletableFuture<Void> held = holdResponse(poll, newParticipant());
        Thread.sleep(3_000);

        // 테스트 프로파일은 만료 스케줄러를 끄므로 스케줄러가 부르는 closeIfExpired 를 직접 부른다.
        CompletableFuture<Boolean> expiring = CompletableFuture.supplyAsync(() -> service.closeIfExpired(room, poll.pollId()));
        assertWaiting(expiring);
        release.countDown();
        held.get(5, TimeUnit.SECONDS);
        assertThat(expiring.get(5, TimeUnit.SECONDS)).isTrue();
        assertThat(status(poll)).isEqualTo("CLOSED");

        assertCounted(service.results(room, poll.pollId(), hostEmail), 1);
    }

    @Test
    void 강연_종료는_기다리는_동안_커밋된_응답을_분모에_넣는다() throws Exception {
        PollView poll = newPoll();
        CompletableFuture<Void> held = holdResponse(poll, newParticipant());

        CompletableFuture<Void> ending = CompletableFuture.runAsync(() -> roomService.end(room, host()));
        assertWaiting(ending);
        release.countDown();
        held.get(5, TimeUnit.SECONDS);
        ending.get(5, TimeUnit.SECONDS);

        assertCounted(service.results(room, poll.pollId(), hostEmail), 1);
    }

    @Test
    void 강연_종료는_기다리는_동안_만들어진_투표도_마감한다() throws Exception {
        CountDownLatch created = new CountDownLatch(1);
        CompletableFuture<Void> creating = CompletableFuture.runAsync(() ->
                new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                    service.create(room, hostEmail, new CreatePollRequest(PollType.UNDERSTANDING, null, null, 60));
                    created.countDown();
                    await(release);
                }));
        assertThat(created.await(5, TimeUnit.SECONDS)).isTrue();

        CompletableFuture<Void> ending = CompletableFuture.runAsync(() -> roomService.end(room, host()));
        assertWaiting(ending);
        release.countDown();
        creating.get(5, TimeUnit.SECONDS);
        ending.get(5, TimeUnit.SECONDS);

        assertThat(jdbc.sql("SELECT COUNT(*) FROM polls WHERE lecture_room_id = ? AND status = 'OPEN'")
                .param(room).query(Long.class).single()).isZero();
    }

    private static void assertCounted(PollResultView result, long respondents) {
        assertThat(result.respondedParticipants()).isEqualTo(respondents);
        assertThat(result.totalParticipants()).isEqualTo(respondents);
        assertThat(result.unrespondedParticipants()).isZero();
    }

    private static void assertWaiting(CompletableFuture<?> future) {
        assertThatThrownBy(() -> future.get(1, TimeUnit.SECONDS)).isInstanceOf(TimeoutException.class);
    }

    /** 응답을 저장하고 커밋하지 않은 채 붙잡아 둔다. 운영과 같은 READ_COMMITTED 트랜잭션에서 실행한다. */
    private CompletableFuture<Void> holdResponse(PollView poll, long participant) throws InterruptedException {
        CountDownLatch saved = new CountDownLatch(1);
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        CompletableFuture<Void> held = CompletableFuture.runAsync(() -> transaction.executeWithoutResult(status -> {
            service.respond(room, poll.pollId(), participant, poll.options().getFirst().optionId());
            saved.countDown();
            await(release);
        }));
        assertThat(saved.await(5, TimeUnit.SECONDS)).isTrue();
        return held;
    }

    private String status(PollView poll) {
        return jdbc.sql("SELECT status FROM polls WHERE id = ?").param(poll.pollId()).query(String.class).single();
    }

    private PollView newPoll() {
        return service.create(room, hostEmail, new CreatePollRequest(PollType.UNDERSTANDING, null, null, 60));
    }

    private UsernamePasswordAuthenticationToken host() {
        return UsernamePasswordAuthenticationToken.authenticated(hostEmail, null, List.of(new SimpleGrantedAuthority("ROLE_HOST")));
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private long newParticipant() {
        return insert("""
                INSERT INTO lecture_participants(lecture_room_id,nickname,participant_token_hash,joined_at)
                VALUES (?, '청중', ?, ?)
                """, room, UUID.randomUUID().toString(), LocalDateTime.now(SEOUL));
    }

    private long insert(String sql, Object... params) {
        var keys = new GeneratedKeyHolder();
        jdbc.sql(sql).params(params).update(keys);
        return keys.getKey().longValue();
    }
}

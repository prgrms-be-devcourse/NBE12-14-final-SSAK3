package com.react.poll;

import com.react.poll.dto.CreatePollRequest;
import com.react.poll.dto.PollView;
import com.react.poll.entity.PollType;
import com.react.poll.service.PollService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 응답 저장의 잠금 범위를 확인한다. 같은 투표라도 다른 청중의 응답은 서로 기다리지 않아 응답이 몰려도 DB 커넥션을 쥔 채
 * 줄 서지 않는다. 같은 청중의 동시 요청과 투표 마감은 진행 중인 응답이 커밋될 때까지 기다린다.
 */
@SpringBootTest
@ActiveProfiles("test")
class PollRespondLockTest {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    @Autowired JdbcClient jdbc;
    @Autowired DataSource dataSource;
    @Autowired PollService service;
    @Autowired PlatformTransactionManager transactionManager;
    private String hostEmail;
    private long room;
    private PollView poll;
    private final CountDownLatch release = new CountDownLatch(1);

    @BeforeEach
    void prepare() {
        assertThat(jdbc.sql("SELECT DATABASE()").query(String.class).single()).endsWith("_test");
        Flyway.configure().dataSource(dataSource).load().migrate();
        hostEmail = UUID.randomUUID() + "@example.com";
        long host = insert("INSERT INTO users(email,password_hash,name,created_at) VALUES (?, 'hash', '강연자', ?)",
                hostEmail, LocalDateTime.now(SEOUL));
        room = insert("""
                INSERT INTO lecture_rooms(host_user_id,title,join_code,status,created_at)
                VALUES (?, 'test', ?, 'LIVE', ?)
                """, host, UUID.randomUUID().toString(), LocalDateTime.now(SEOUL));
        poll = service.create(room, hostEmail, new CreatePollRequest(PollType.UNDERSTANDING, null, null, 60));
    }

    @AfterEach
    void releaseHeldResponse() {
        release.countDown();
    }

    @Test
    void 커밋_전인_응답이_있어도_다른_청중의_응답은_기다리지_않는다() throws Exception {
        long first = newParticipant();
        long second = newParticipant();
        CompletableFuture<Void> held = holdResponse(first, optionId(0));

        // 이전에는 투표 행 쓰기 잠금 때문에 앞 응답이 커밋될 때까지 커넥션을 쥔 채 기다렸다.
        CompletableFuture.runAsync(() -> service.respond(room, poll.pollId(), second, optionId(1)))
                .get(3, TimeUnit.SECONDS);

        release.countDown();
        held.get(5, TimeUnit.SECONDS);
        assertThat(responses()).isEqualTo(2);
    }

    @Test
    void 같은_청중의_동시_응답은_앞_응답이_커밋될_때까지_기다리고_마지막_선택만_남는다() throws Exception {
        long participant = newParticipant();
        CompletableFuture<Void> held = holdResponse(participant, optionId(0));

        CompletableFuture<Void> again = CompletableFuture.runAsync(() ->
                service.respond(room, poll.pollId(), participant, optionId(2)));
        assertThatThrownBy(() -> again.get(1, TimeUnit.SECONDS)).isInstanceOf(TimeoutException.class);

        release.countDown();
        held.get(5, TimeUnit.SECONDS);
        again.get(5, TimeUnit.SECONDS);
        assertThat(responses()).isEqualTo(1);
        assertThat(savedOption(participant)).isEqualTo(optionId(2));
    }

    @Test
    void 마감은_진행_중인_응답이_커밋될_때까지_기다리고_그_응답을_집계에_넣는다() throws Exception {
        long participant = newParticipant();
        CompletableFuture<Void> held = holdResponse(participant, optionId(1));

        CompletableFuture<Void> closing = CompletableFuture.runAsync(() -> service.close(room, poll.pollId(), hostEmail));
        assertThatThrownBy(() -> closing.get(1, TimeUnit.SECONDS)).isInstanceOf(TimeoutException.class);

        release.countDown();
        held.get(5, TimeUnit.SECONDS);
        closing.get(5, TimeUnit.SECONDS);
        assertThat(service.results(room, poll.pollId(), hostEmail).respondedParticipants()).isEqualTo(1);
    }

    /** 응답을 저장하고 커밋하지 않은 채 붙잡아 둔다. 운영과 같은 READ_COMMITTED 트랜잭션에서 실행한다. */
    private CompletableFuture<Void> holdResponse(long participant, long option) throws InterruptedException {
        CountDownLatch saved = new CountDownLatch(1);
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        CompletableFuture<Void> held = CompletableFuture.runAsync(() -> transaction.executeWithoutResult(status -> {
            service.respond(room, poll.pollId(), participant, option);
            saved.countDown();
            await(release);
        }));
        assertThat(saved.await(5, TimeUnit.SECONDS)).isTrue();
        return held;
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private long optionId(int index) {
        return poll.options().get(index).optionId();
    }

    private long responses() {
        return jdbc.sql("SELECT COUNT(*) FROM poll_responses WHERE poll_id = ?").param(poll.pollId()).query(Long.class).single();
    }

    private long savedOption(long participant) {
        return jdbc.sql("SELECT poll_option_id FROM poll_responses WHERE poll_id = ? AND participant_id = ?")
                .params(poll.pollId(), participant).query(Long.class).single();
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

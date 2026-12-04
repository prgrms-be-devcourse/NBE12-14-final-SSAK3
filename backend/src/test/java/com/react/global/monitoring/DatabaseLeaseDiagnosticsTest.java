package com.react.global.monitoring;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mysql.cj.jdbc.JdbcConnection;
import com.react.chat.controller.ChatStompController;
import com.react.chat.dto.ChatSendRequest;
import com.react.chat.service.ChatBroadcastBatcher;
import com.react.chat.service.ChatMessageService;
import com.react.chat.service.ChatSendRateLimitService;
import com.react.global.exception.BusinessException;
import com.react.global.websocket.StompActor;
import com.react.global.websocket.StompActorResolver;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.LoggerFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

import java.lang.management.ManagementFactory;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@EnabledIfEnvironmentVariable(named = "TEST_MYSQL_PASSWORD", matches = ".+")
class DatabaseLeaseDiagnosticsTest {
    private final Logger logger = (Logger) LoggerFactory.getLogger(DatabaseLeaseDiagnostics.class);
    private final ListAppender<ILoggingEvent> events = new ListAppender<>();
    private final HikariDataSource target = new HikariDataSource();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @BeforeEach
    void configurePool() {
        events.start();
        logger.addAppender(events);
        String host = System.getenv().getOrDefault("TEST_MYSQL_HOST", "localhost");
        String port = System.getenv().getOrDefault("TEST_MYSQL_PORT", "3306");
        String database = System.getenv().getOrDefault("TEST_MYSQL_DB", "react_test");
        target.setJdbcUrl("jdbc:mysql://" + host + ":" + port + "/" + database + "?allowPublicKeyRetrieval=true&useSSL=false");
        target.setUsername(System.getenv().getOrDefault("TEST_MYSQL_USER", "react_test"));
        target.setPassword(System.getenv("TEST_MYSQL_PASSWORD"));
        target.setMaximumPoolSize(1);
        target.setConnectionTimeout(250);
        // 최초 물리 연결 생성은 아래의 대여/반납 검사와 구분한다.
        try (var ignored = target.getConnection()) {
            assertThat(ignored.isClosed()).isFalse();
        } catch (SQLException failure) {
            throw new AssertionError("Test MySQL connection failed", failure);
        }
    }

    @AfterEach
    void releaseResources() {
        RequestContextHolder.resetRequestAttributes();
        logger.detachAppender(events);
        events.stop();
        target.close();
        registry.close();
    }

    private HikariDataSource observe(int rateLimit) {
        var diagnostics = new DatabaseLeaseDiagnostics(0, rateLimit, 1);
        diagnostics.bindTo(registry);
        return (HikariDataSource) diagnostics.postProcessAfterInitialization(target, "dataSource");
    }

    @Test
    void recordsMysqlSessionOnceAndOnlyTheMappedRoute() throws Exception {
        var source = observe(200);
        var request = new MockHttpServletRequest("PUT", "/rooms/private-room-id");
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/rooms/{roomId}");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        long serverId;
        long beforeClose;
        Connection lease = source.getConnection();
        try (lease; var statement = lease.createStatement(); var result = statement.executeQuery("SELECT CONNECTION_ID()")) {
            assertThat(result.next()).isTrue();
            serverId = result.getLong(1);
            assertThat(lease.unwrap(JdbcConnection.class).getId()).isEqualTo(serverId);
            assertThat(lease.unwrap(Connection.class)).isSameAs(lease);
            assertThat(source.getHikariPoolMXBean().getActiveConnections()).isEqualTo(1);
            assertThatThrownBy(source::getConnection).isInstanceOf(SQLException.class);
            beforeClose = System.currentTimeMillis();
        }
        long afterClose = System.currentTimeMillis();
        lease.close();
        assertThat(source.getHikariPoolMXBean().getActiveConnections()).isZero();
        assertThat(source.unwrap(HikariDataSource.class).getHikariPoolMXBean()).isSameAs(target.getHikariPoolMXBean());
        var messages = events.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        assertThat(messages).hasSize(2);
        assertThat(messages.get(0)).contains("outcome=acquire_error", "acquired_ms=-1 close_start_ms=-1 returned_ms=-1", "mysql_id=-1");
        assertThat(messages.get(1)).contains("outcome=returned", "mysql_id=" + serverId + " ",
                "source=http method=PUT route=/rooms/{roomId}").doesNotContain("private-room-id", "SELECT");
        var times = Pattern.compile(" close_start_ms=(\\d+) returned_ms=(\\d+) ").matcher(messages.get(1));
        assertThat(times.find()).isTrue();
        long closeStart = Long.parseLong(times.group(1));
        assertThat(closeStart).isBetween(beforeClose, afterClose);
        assertThat(Long.parseLong(times.group(2))).isBetween(closeStart, afterClose);
        assertThat(registry.get("react.db.lease.diagnostics.enabled").gauge().value()).isEqualTo(1);
        assertThat(registry.get("react.db.lease.diagnostics.emitted").functionCounter().count()).isEqualTo(2);
    }

    @Test
    void attributesTransactionCleanupToTheStompHandlerAndService() {
        var source = observe(200);
        var advice = new TransactionInterceptor();
        advice.setTransactionManager(new JdbcTransactionManager(source));
        advice.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var service = new ProxyFactory(new ChatMessageService(mock(), mock()));
        service.setProxyTargetClass(true);
        service.addAdvice(advice);
        var actors = mock(StompActorResolver.class);
        var headers = SimpMessageHeaderAccessor.create(SimpMessageType.MESSAGE);
        when(actors.resolveChat(17, headers)).thenReturn(StompActor.participant(5));
        var handler = new ChatStompController(actors, (ChatMessageService) service.getProxy(),
                mock(ChatSendRateLimitService.class), mock(ChatBroadcastBatcher.class), mock(ChatMessageMetrics.class));

        // 입력 검사 실패로 서비스 본문을 이미 빠져나온 뒤, Spring의 트랜잭션 정리에서 반납한다.
        assertThatThrownBy(() -> handler.send(17, new ChatSendRequest(" "), headers)).isInstanceOf(BusinessException.class);
        assertThat(events.list).singleElement().satisfies(event -> assertThat(event.getFormattedMessage())
                .contains("source=stomp", "operation=ChatMessageService.saveFromParticipant", "stage=chat_handler"));
    }

    @Test
    void measuresCpuWorkWhileTheBorrowerHoldsTheConnection() throws Exception {
        var cpu = ManagementFactory.getThreadMXBean();
        assumeTrue(cpu.isCurrentThreadCpuTimeSupported() && cpu.isThreadCpuTimeEnabled());
        var source = observe(20);
        try (var lease = source.getConnection()) {
            long start = cpu.getCurrentThreadCpuTime();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (cpu.getCurrentThreadCpuTime() - start < TimeUnit.MILLISECONDS.toNanos(30)
                    && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
        }
        var measured = Pattern.compile(" held_cpu_us=(\\d+) ").matcher(events.list.getFirst().getFormattedMessage());
        assertThat(measured.find()).isTrue();
        assertThat(Long.parseLong(measured.group(1))).isGreaterThanOrEqualTo(30_000);
    }

    @Test
    void crossThreadReturnHasNoCpuAttributionAndSuppressedEventsAreCounted() throws Exception {
        var source = observe(1);
        var lease = source.getConnection();
        try (var executor = Executors.newSingleThreadExecutor()) {
            executor.submit(() -> { lease.close(); return null; }).get(5, TimeUnit.SECONDS);
        }
        assertThat(events.list.getFirst().getFormattedMessage()).contains("held_cpu_us=-1 held_runqueue_us=-1");
        try (var second = source.getConnection()) {
            assertThat(second.isClosed()).isFalse();
        }
        assertThat(registry.get("react.db.lease.diagnostics.dropped").functionCounter().count()).isEqualTo(1);
        assertThat(source.getHikariPoolMXBean().getActiveConnections()).isZero();
    }
}

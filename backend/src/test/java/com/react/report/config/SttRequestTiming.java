package com.react.report.config;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.util.ContentCachingResponseWrapper;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;

/** Opt-in timing for the synchronous STT reconnect scenario on the disposable load server. */
@TestConfiguration(proxyBeanMethods = false)
public class SttRequestTiming {
    @Bean
    @ConfigurationProperties("spring.datasource.hikari")
    TimedPool dataSource(DataSourceProperties properties) {
        return properties.initializeDataSourceBuilder().type(TimedPool.class).build();
    }

    @Bean
    FilterRegistrationBean<Filter> sttTimingFilter(TimedPool pool) {
        var registration = new FilterRegistrationBean<Filter>();
        registration.addUrlPatterns("/api/v1/auth/me", "/api/v1/rooms/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 1);
        registration.setFilter((req, res, chain) -> {
            var request = (HttpServletRequest) req;
            String path = request.getRequestURI();
            boolean profile = request.getMethod().equals("GET") && path.equals("/api/v1/auth/me");
            boolean segment = request.getMethod().equals("POST") &&
                    (path.endsWith("/segments") || path.endsWith("/segments/batch"));
            if (!(profile || segment)) {
                chain.doFilter(req, res);
                return;
            }
            // Small JSON responses only. Publish completed durations before response headers are committed.
            var response = new ContentCachingResponseWrapper((HttpServletResponse) res);
            var timing = new Timing();
            pool.current.set(timing);
            try {
                chain.doFilter(request, response);
                response.setHeader("Server-Timing", timing.header(System.nanoTime() - timing.startNanos));
                response.setHeader("X-Load-Servlet-Start-Ms", Long.toString(timing.startMillis));
                response.copyBodyToResponse();
            } finally {
                pool.current.remove();
            }
        });
        return registration;
    }

    @Bean
    WebMvcConfigurer sttTimingMvc(TimedPool pool) {
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(new HandlerInterceptor() {
                    @Override
                    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                        var timing = pool.current.get();
                        if (timing != null) {
                            timing.preMvc = System.nanoTime() - timing.startNanos;
                            timing.preMvcJdbc = timing.acquire + timing.sql + timing.commit + timing.jdbcOther;
                        }
                        return true;
                    }
                }).order(Ordered.HIGHEST_PRECEDENCE);
            }
        };
    }

    public static class TimedPool extends HikariDataSource {
        private final ThreadLocal<Timing> current = new ThreadLocal<>();

        @Override
        public Connection getConnection() throws SQLException {
            Timing timing = current.get();
            if (timing == null) return super.getConnection();
            long start = System.nanoTime();
            Connection connection;
            try {
                connection = super.getConnection();
            } finally {
                timing.acquire += System.nanoTime() - start;
            }
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                        String name = method.getName();
                        long begin = System.nanoTime();
                        Object result;
                        try {
                            result = invoke(connection, method, args);
                        } finally {
                            long elapsed = System.nanoTime() - begin;
                            if (name.equals("commit") || name.equals("rollback")) timing.commit += elapsed;
                            else timing.jdbcOther += elapsed;
                        }
                        if (result instanceof Statement statement &&
                                (name.equals("prepareStatement") || name.equals("prepareCall") || name.equals("createStatement"))) {
                            String sql = args != null && args.length > 0 && args[0] instanceof String text ? text : "";
                            return timedStatement(statement, sql, timing);
                        }
                        return result;
                    });
        }
    }

    private static Object timedStatement(Statement statement, String sql, Timing timing) {
        Class<?> type = statement instanceof CallableStatement ? CallableStatement.class :
                statement instanceof PreparedStatement ? PreparedStatement.class : Statement.class;
        boolean roomLock = sql.contains("FROM lecture_rooms") && sql.contains("FOR UPDATE");
        boolean segmentLookup = sql.contains("FROM stt_segments") && sql.contains("segment_key = ?");
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            long start = System.nanoTime();
            try {
                return invoke(statement, method, args);
            } finally {
                long elapsed = System.nanoTime() - start;
                if (method.getName().startsWith("execute")) {
                    timing.sql += elapsed;
                    if (roomLock) timing.roomLock += elapsed;
                    if (segmentLookup) timing.segmentLookup += elapsed;
                } else {
                    timing.jdbcOther += elapsed;
                }
            }
        });
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException ex) {
            throw ex.getCause();
        }
    }

    private static final class Timing {
        final long startMillis = System.currentTimeMillis();
        final long startNanos = System.nanoTime();
        long preMvc, preMvcJdbc, acquire, sql, commit, jdbcOther, roomLock, segmentLookup;

        String header(long server) {
            return "server;dur=" + millis(server) + ",preMvc;dur=" + millis(preMvc) +
                    ",preMvcJdbc;dur=" + millis(preMvcJdbc) + ",acquire;dur=" + millis(acquire) +
                    ",sql;dur=" + millis(sql) + ",commit;dur=" + millis(commit) +
                    ",jdbcOther;dur=" + millis(jdbcOther) + ",roomLock;dur=" + millis(roomLock) +
                    ",segmentLookup;dur=" + millis(segmentLookup);
        }

        private static double millis(long nanos) {
            return nanos / 1_000_000.0;
        }
    }
}

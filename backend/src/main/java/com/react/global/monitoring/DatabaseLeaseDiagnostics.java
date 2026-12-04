package com.react.global.monitoring;

import com.mysql.cj.jdbc.JdbcConnection;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** 기존 Hikari 풀을 감싸므로 자동 설정, 풀 수명과 기본 Hikari 지표는 원래 풀에서 관리한다. */
@Component
@ConditionalOnProperty(prefix = "react.diagnostics", name = "enabled", havingValue = "true")
final class DatabaseLeaseDiagnostics implements BeanPostProcessor, MeterBinder {
    private static final Logger log = LoggerFactory.getLogger(DatabaseLeaseDiagnostics.class);
    private final ThreadMXBean threads = ManagementFactory.getThreadMXBean();
    private final long slowNanos;
    private final int maxPerSecond;
    private final LinuxRunqueueSampler schedulerWait;
    private final AtomicLong emitted = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private long windowStart = System.nanoTime();
    private int windowCount;

    DatabaseLeaseDiagnostics(@Value("${react.diagnostics.slow-ms:50}") long slowMillis,
                             @Value("${react.diagnostics.max-per-second:200}") int maxPerSecond,
                             @Value("${react.diagnostics.sched-every:16}") int schedEvery) {
        if (slowMillis < 0 || maxPerSecond < 1) {
            throw new IllegalArgumentException("JDBC 진단 임계값은 0 이상, 초당 로그 수는 1 이상이어야 합니다.");
        }
        this.slowNanos = TimeUnit.MILLISECONDS.toNanos(slowMillis);
        this.maxPerSecond = maxPerSecond;
        this.schedulerWait = new LinuxRunqueueSampler(schedEvery);
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        Gauge.builder("react.db.lease.diagnostics.enabled", () -> 1).register(registry);
        FunctionCounter.builder("react.db.lease.diagnostics.emitted", emitted, AtomicLong::doubleValue).register(registry);
        FunctionCounter.builder("react.db.lease.diagnostics.dropped", dropped, AtomicLong::doubleValue).register(registry);
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (!(bean instanceof HikariDataSource)) {
            return bean;
        }
        var factory = new ProxyFactory(bean);
        factory.setProxyTargetClass(true);
        factory.addAdvice((MethodInterceptor) invocation -> {
            if ("getConnection".equals(invocation.getMethod().getName())) {
                return checkout(invocation);
            }
            if ("evictConnection".equals(invocation.getMethod().getName())) {
                Object connection = invocation.getArguments()[0];
                if (connection != null && Proxy.isProxyClass(connection.getClass())
                        && Proxy.getInvocationHandler(connection) instanceof Lease lease) {
                    invocation.getArguments()[0] = lease.delegate;
                }
            }
            return invocation.proceed();
        });
        return factory.getProxy();
    }

    private Object checkout(MethodInvocation invocation) throws Throwable {
        LeaseContext.Http http;
        try {
            http = LeaseContext.Http.atCheckout();
        } catch (RuntimeException unavailable) {
            http = LeaseContext.Http.NONE;
        }
        long startMs = System.currentTimeMillis();
        long start = System.nanoTime();
        Connection connection;
        try {
            connection = (Connection) invocation.proceed();
        } catch (SQLException failure) {
            record("acquire_error", http, true, startMs, -1, -1, -1, System.nanoTime() - start, -1, -1, -1, -1);
            throw failure;
        }
        long acquired = System.nanoTime();
        long acquiredMs = System.currentTimeMillis();
        try {
            Lease lease = new Lease(connection, http, startMs, acquiredMs, acquired, acquired - start);
            return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, lease);
        } catch (RuntimeException unavailable) {
            // 진단 부가 정보 생성이 실패하더라도 대여한 커넥션의 소유권은 호출자에게 전달한다.
            return connection;
        }
    }

    private static long mysqlId(Connection connection) {
        try {
            // Connector/J가 핸드셰이크에서 받은 세션 ID. 별도의 SQL을 실행하지 않는다.
            return connection.isWrapperFor(JdbcConnection.class) ? connection.unwrap(JdbcConnection.class).getId() : -1;
        } catch (SQLException | RuntimeException unavailable) {
            return -1;
        }
    }

    private long cpuNanos() {
        try {
            return threads.isCurrentThreadCpuTimeSupported() && threads.isThreadCpuTimeEnabled()
                    ? threads.getCurrentThreadCpuTime() : -1;
        } catch (UnsupportedOperationException | SecurityException unavailable) {
            return -1;
        }
    }

    private synchronized boolean permit(long now) {
        if (now - windowStart >= TimeUnit.SECONDS.toNanos(1)) {
            windowStart = now;
            windowCount = 0;
        }
        if (windowCount >= maxPerSecond) {
            dropped.incrementAndGet();
            return false;
        }
        windowCount++;
        emitted.incrementAndGet();
        return true;
    }

    private void record(String outcome, LeaseContext.Http http, boolean sameThread, long startMs, long acquiredMs,
                        long closeStartMs, long returnedMs, long acquire, long held, long cpuStart, long schedulerStart, long mysqlId) {
        if (Math.max(acquire, held) < slowNanos) {
            return;
        }
        long cpuEnd = sameThread && cpuStart >= 0 ? cpuNanos() : -1;
        long runqueue = schedulerWait.elapsed(schedulerStart, sameThread);
        if (!permit(System.nanoTime())) {
            return;
        }
        long cpu = cpuEnd < 0 ? -1 : cpuEnd - cpuStart;
        LeaseContext context;
        try {
            context = LeaseContext.classify(http, sameThread);
        } catch (RuntimeException unavailable) {
            context = LeaseContext.UNKNOWN;
        }
        log.info("REACT_DB_LEASE outcome={} acquire_start_ms={} acquired_ms={} close_start_ms={} returned_ms={} acquire_us={} held_us={}"
                        + " held_cpu_us={} held_runqueue_us={} mysql_id={} source={} method={} route={} operation={} stage={} dropped_total={}",
                outcome, startMs, acquiredMs, closeStartMs, returnedMs, micros(acquire), micros(held), micros(cpu), micros(runqueue), mysqlId,
                context.source(), context.method(), context.route(), context.operation(), context.stage(), dropped.get());
    }

    private static long micros(long nanos) {
        return nanos < 0 ? -1 : TimeUnit.NANOSECONDS.toMicros(nanos);
    }

    private final class Lease implements InvocationHandler {
        private final Connection delegate;
        private final LeaseContext.Http http;
        private final long startMs, acquiredMs, acquired, acquire, mysqlId;
        private final long threadId = Thread.currentThread().threadId();
        private final long cpuStart = cpuNanos();
        private final long schedulerStart = schedulerWait.start();
        private final AtomicBoolean returned = new AtomicBoolean();

        Lease(Connection delegate, LeaseContext.Http http, long startMs, long acquiredMs, long acquired, long acquire) {
            this.delegate = delegate;
            this.http = http;
            this.startMs = startMs;
            this.acquiredMs = acquiredMs;
            this.acquired = acquired;
            this.acquire = acquire;
            this.mysqlId = mysqlId(delegate);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            switch (method.getName()) {
                case "close" -> {
                    long closeStartMs = System.currentTimeMillis();
                    try {
                        delegate.close();
                    } catch (SQLException failure) {
                        finish("close_error", closeStartMs, -1);
                        throw failure;
                    }
                    if (returned.compareAndSet(false, true)) {
                        finish("returned", closeStartMs, System.currentTimeMillis());
                    }
                    return null;
                }
                case "equals" -> { return proxy == args[0]; }
                case "hashCode" -> { return System.identityHashCode(proxy); }
                case "unwrap" -> {
                    if (((Class<?>) args[0]).isInstance(proxy)) {
                        return proxy;
                    }
                }
                default -> { }
            }
            try {
                return method.invoke(delegate, args);
            } catch (InvocationTargetException failure) {
                throw failure.getCause();
            }
        }

        private void finish(String outcome, long closeStartMs, long returnedMs) {
            long held = System.nanoTime() - acquired;
            record(outcome, http, threadId == Thread.currentThread().threadId(), startMs, acquiredMs, closeStartMs, returnedMs,
                    acquire, held, cpuStart, schedulerStart, mysqlId);
        }
    }
}

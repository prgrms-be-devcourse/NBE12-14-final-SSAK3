package com.react.report.config;

import org.hibernate.SessionEventListener;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** Reports cumulative Hibernate JDBC checkout time for STT saves and poll responses during load tests. */
public class SttPoolTimingListener implements SessionEventListener {
    private static final String HEADER = "X-Load-Stt-Acquire-Nanos";
    private long started;

    @Override
    public void jdbcConnectionAcquisitionStart() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            var request = attributes.getRequest();
            var path = request.getRequestURI();
            boolean sttSave = "POST".equals(request.getMethod())
                    && (path.endsWith("/segments") || path.endsWith("/segments/batch"));
            boolean pollResponse = "PUT".equals(request.getMethod())
                    && path.contains("/polls/") && path.endsWith("/responses/me");
            if (sttSave || pollResponse) {
                started = System.nanoTime();
            }
        }
    }

    @Override
    public void jdbcConnectionAcquisitionEnd() {
        if (started == 0) return;
        long elapsed = System.nanoTime() - started;
        started = 0;
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            var response = attributes.getResponse();
            if (response != null && !response.isCommitted()) {
                String previous = response.getHeader(HEADER);
                long total = previous == null ? elapsed : Long.parseLong(previous) + elapsed;
                response.setHeader(HEADER, Long.toString(total));
            }
        }
    }
}

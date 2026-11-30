package com.react.report.config;

import org.hibernate.SessionEventListener;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** Reports cumulative JDBC checkout time to the load generator for each STT save request. */
public class SttPoolTimingListener implements SessionEventListener {
    private static final String HEADER = "X-Load-Stt-Acquire-Nanos";
    private long started;

    @Override
    public void jdbcConnectionAcquisitionStart() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            var request = attributes.getRequest();
            var path = request.getRequestURI();
            if ("POST".equals(request.getMethod()) && (path.endsWith("/segments") || path.endsWith("/segments/batch"))) {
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

package com.react.ai.e2e;

import com.react.ai.observability.AiAnalysisLatencyProbe;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/** 테스트 프로파일에서만 노출되는 로컬 E2E 측정 endpoint다. */
@RestController
@Profile("ai-e2e-latency")
@RequestMapping("/api/v1/internal/ai-e2e-latency")
public class AiE2eLatencyTraceController {
    private final AiE2eLatencyTraceStore traces;
    private final String token;

    public AiE2eLatencyTraceController(AiAnalysisLatencyProbe probe,
                                       @org.springframework.beans.factory.annotation.Value("${app.ai.e2e-latency.token}")
                                       String token) {
        if (!(probe instanceof AiE2eLatencyTraceStore store)) {
            throw new IllegalStateException("ai-e2e-latency trace 저장소가 활성화되지 않았습니다.");
        }
        this.traces = store;
        this.token = token;
    }

    @GetMapping("/time")
    public TimeResponse time(@RequestHeader("X-AI-E2E-Latency-Token") String requestToken) {
        verify(requestToken);
        return new TimeResponse(System.currentTimeMillis());
    }

    @GetMapping("/rooms/{roomId}")
    public AiE2eLatencyTraceStore.TraceSnapshot room(@PathVariable long roomId,
                                                      @RequestHeader("X-AI-E2E-Latency-Token") String requestToken) {
        verify(requestToken);
        return traces.snapshot(roomId);
    }

    @GetMapping("/rooms/{roomId}/analyses")
    public List<AiE2eLatencyTraceStore.TraceSnapshot> analyses(@PathVariable long roomId,
                                                                 @RequestHeader("X-AI-E2E-Latency-Token") String requestToken) {
        verify(requestToken);
        return traces.snapshots(roomId);
    }

    private void verify(String requestToken) {
        if (!token.equals(requestToken)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }

    public record TimeResponse(long epochMs) {
    }
}

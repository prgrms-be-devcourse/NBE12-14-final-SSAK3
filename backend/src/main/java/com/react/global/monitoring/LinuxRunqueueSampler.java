package com.react.global.monitoring;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ThreadLocalRandom;

/** 현재 플랫폼 스레드가 실행 준비 상태에서 CPU를 기다린 누적 시간(ns)을 표본 대여에서만 읽는다. */
record LinuxRunqueueSampler(int every, Path accounting, Path schedstat) {
    LinuxRunqueueSampler(int every) {
        this(every, "Linux".equals(System.getProperty("os.name")) ? Path.of("/proc/sys/kernel/sched_schedstats") : null,
                Path.of("/proc/thread-self/schedstat"));
    }

    LinuxRunqueueSampler {
        if (every < 0) {
            throw new IllegalArgumentException("JDBC 진단 스케줄러 표본 간격은 0 이상이어야 합니다.");
        }
    }

    long start() {
        if (accounting == null || every == 0 || Thread.currentThread().isVirtual()
                || (every > 1 && ThreadLocalRandom.current().nextInt(every) != 0)) {
            return -1;
        }
        return readWaitNanos();
    }

    long elapsed(long start, boolean sameThread) {
        if (start < 0 || !sameThread || Thread.currentThread().isVirtual()) {
            return -1;
        }
        long end = readWaitNanos();
        return end >= start ? end - start : -1;
    }

    private long readWaitNanos() {
        try {
            // schedstat 파일은 수집이 꺼진 커널에서도 0을 돌려줄 수 있다. 양쪽 시점의 활성 여부를 확인한다.
            if (!"1".equals(Files.readString(accounting, StandardCharsets.US_ASCII).strip())) {
                return -1;
            }
            String[] fields = Files.readString(schedstat, StandardCharsets.US_ASCII).strip().split("\\s+");
            return fields.length == 3 ? Long.parseLong(fields[1]) : -1;
        } catch (IOException | SecurityException | NumberFormatException unavailable) {
            return -1;
        }
    }
}

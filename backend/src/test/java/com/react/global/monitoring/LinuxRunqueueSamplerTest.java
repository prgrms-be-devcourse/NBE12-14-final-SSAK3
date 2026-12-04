package com.react.global.monitoring;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

class LinuxRunqueueSamplerTest {
    @TempDir Path proc;

    @Test
    void readsTheSecondFieldAsNanosecondsOnlyWhileAccountingIsEnabled() throws Exception {
        Path flag = Files.writeString(proc.resolve("sched_schedstats"), "1\n");
        Path stat = Files.writeString(proc.resolve("schedstat"), "999000 76000 21\n");
        var sampler = new LinuxRunqueueSampler(1, flag, stat);
        long start = sampler.start();
        assertThat(start).isEqualTo(76000);
        Files.writeString(stat, "6100000 99000 24\n");
        assertThat(sampler.elapsed(start, true)).isEqualTo(23000);
        assertThat(sampler.elapsed(start, false)).isEqualTo(-1);
        try (var virtual = Executors.newVirtualThreadPerTaskExecutor()) {
            assertThat(virtual.submit(sampler::start).get()).isEqualTo(-1);
        }
        assertThat(new LinuxRunqueueSampler(0, flag, stat).start()).isEqualTo(-1);
        Files.writeString(flag, "0\n");
        assertThat(sampler.elapsed(start, true)).isEqualTo(-1);
        assertThat(sampler.start()).isEqualTo(-1);
        Files.delete(flag);
        assertThat(sampler.start()).isEqualTo(-1);
    }

    @Test
    void missingMalformedOrResetCountersRemainUnknown() throws Exception {
        Path flag = Files.writeString(proc.resolve("sched_schedstats"), "1");
        Path stat = proc.resolve("schedstat");
        var sampler = new LinuxRunqueueSampler(1, flag, stat);
        assertThat(sampler.start()).isEqualTo(-1);
        Files.writeString(stat, "10 malformed 8");
        assertThat(sampler.start()).isEqualTo(-1);
        Files.writeString(stat, "10 500 8");
        assertThat(sampler.elapsed(9000, true)).isEqualTo(-1);
        assertThat(sampler.elapsed(500, true)).isZero();
    }
}

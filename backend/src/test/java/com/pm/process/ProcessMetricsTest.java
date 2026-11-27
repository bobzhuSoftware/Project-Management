package com.pm.process;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class ProcessMetricsTest {

    private static final long SECOND = 1_000_000_000L;
    private static final int CORES = Runtime.getRuntime().availableProcessors();

    @Test
    void cpuIsShareOfAllCoresSinceThePreviousSample() {
        ProcessMetrics m = new ProcessMetrics();
        assertThat(m.cpuPercent("a", 10 * SECOND, 100 * SECOND)).isNull();
        // Half a core-second of CPU in one wall second.
        assertThat(m.cpuPercent("a", 10 * SECOND + SECOND / 2, 101 * SECOND)).isCloseTo(50.0 / CORES, within(1e-9));
        // A sample right after the previous one reuses its value instead of a noisy one.
        assertThat(m.cpuPercent("a", 99 * SECOND, 101 * SECOND + 100_000_000L)).isCloseTo(50.0 / CORES, within(1e-9));
        // An exited child takes its CPU time with it: never negative.
        assertThat(m.cpuPercent("a", 1 * SECOND, 102 * SECOND)).isZero();
    }

    @Test
    void parsesPidAndWorkingSetLines() {
        assertThat(ProcessMetrics.parsePidValueLines(List.of("12 1048576", "  7  2048 ", "bad", "3 x", "")))
                .containsOnlyKeys(12L, 7L)
                .containsEntry(12L, 1_048_576L)
                .containsEntry(7L, 2_048L);
    }
}

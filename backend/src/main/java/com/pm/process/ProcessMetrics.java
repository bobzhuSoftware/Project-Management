package com.pm.process;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * CPU and memory of a launch's whole process tree. CPU is the share of all cores used since the
 * previous sample of the same launch (as Task Manager shows it); memory is the summed working set,
 * taken from a cached {@code Get-Process} snapshot that refreshes in the background.
 */
@Component
public class ProcessMetrics {

    /** {@code cpuPercent} is null on the first sample of a launch (nothing to compare against yet). */
    public record Usage(Double cpuPercent, Long memoryBytes) {}

    private record CpuSample(long cpuNanos, long atNanos, Double percent) {}

    /** Samples closer together than this reuse the previous percentage instead of a noisy one. */
    private static final long MIN_SAMPLE_GAP_NANOS = Duration.ofMillis(800).toNanos();
    private static final long MEMORY_TTL_MS = 3_000;
    private static final int CORES = Runtime.getRuntime().availableProcessors();

    private final Map<String, CpuSample> cpuSamples = new ConcurrentHashMap<>();
    private volatile Map<Long, Long> memoryByPid = Collections.emptyMap();
    private volatile long memoryTakenAt = 0L;
    private final AtomicBoolean memoryRefreshing = new AtomicBoolean();

    public Usage sample(String launchId, long rootPid) {
        List<ProcessHandle> tree = processTree(rootPid);
        if (tree.isEmpty()) {
            cpuSamples.remove(launchId);
            return new Usage(null, null);
        }
        long cpuNanos = tree.stream()
                .mapToLong(h -> h.info().totalCpuDuration().map(Duration::toNanos).orElse(0L))
                .sum();
        Double cpu = cpuPercent(launchId, cpuNanos, System.nanoTime());
        Map<Long, Long> memory = memorySnapshot();
        // A tree not in the snapshot yet (just started) is unknown, not 0 bytes.
        boolean known = tree.stream().anyMatch(h -> memory.containsKey(h.pid()));
        long bytes = tree.stream().mapToLong(h -> memory.getOrDefault(h.pid(), 0L)).sum();
        return new Usage(cpu, known ? bytes : null);
    }

    Double cpuPercent(String launchId, long cpuNanos, long nowNanos) {
        CpuSample prev = cpuSamples.get(launchId);
        if (prev != null && nowNanos - prev.atNanos() < MIN_SAMPLE_GAP_NANOS) return prev.percent();
        Double percent = null;
        if (prev != null) {
            // A child that exited takes its CPU time with it, so the total can shrink: clamp at 0.
            double used = Math.max(0, cpuNanos - prev.cpuNanos());
            percent = Math.min(100.0, used * 100.0 / ((double) (nowNanos - prev.atNanos()) * CORES));
        }
        cpuSamples.put(launchId, new CpuSample(cpuNanos, nowNanos, percent));
        return percent;
    }

    private static List<ProcessHandle> processTree(long rootPid) {
        List<ProcessHandle> tree = new ArrayList<>();
        ProcessHandle.of(rootPid).filter(ProcessHandle::isAlive).ifPresent(root -> {
            tree.add(root);
            root.descendants().forEach(tree::add);
        });
        return tree;
    }

    /** pid -> working set bytes. Only the first call waits; later ones refresh in the background. */
    private Map<Long, Long> memorySnapshot() {
        if (memoryTakenAt == 0L) {
            synchronized (this) {
                if (memoryTakenAt == 0L) {
                    memoryByPid = queryMemory();
                    memoryTakenAt = System.currentTimeMillis();
                }
            }
        } else if (System.currentTimeMillis() - memoryTakenAt >= MEMORY_TTL_MS && memoryRefreshing.compareAndSet(false, true)) {
            Thread t = new Thread(() -> {
                try {
                    memoryByPid = queryMemory();
                    memoryTakenAt = System.currentTimeMillis();
                } finally {
                    memoryRefreshing.set(false);
                }
            }, "pm-memory-snapshot");
            t.setDaemon(true);
            t.start();
        }
        return memoryByPid;
    }

    private static Map<Long, Long> queryMemory() {
        String script = "Get-Process | ForEach-Object { '{0} {1}' -f $_.Id, $_.WorkingSet64 }";
        return PortUtils.runPowerShell(script, 5).map(ProcessMetrics::parsePidValueLines).orElse(Collections.emptyMap());
    }

    static Map<Long, Long> parsePidValueLines(List<String> lines) {
        Map<Long, Long> result = new HashMap<>();
        for (String raw : lines) {
            String[] parts = raw.trim().split("\\s+");
            if (parts.length != 2) continue;
            try {
                result.put(Long.parseLong(parts[0]), Long.parseLong(parts[1]));
            } catch (NumberFormatException ignored) {}
        }
        return result;
    }
}

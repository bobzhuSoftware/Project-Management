package com.pm.process;

import lombok.extern.slf4j.Slf4j;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
public final class PortUtils {

    private PortUtils() {}

    /** Returns true if a TCP server is currently accepting connections on 127.0.0.1:port. */
    public static boolean isListening(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 200);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Kill any process listening on each of the given ports via PowerShell. Best-effort. */
    public static void killByPorts(List<Integer> ports) {
        if (ports == null || ports.isEmpty()) return;
        String portList = String.join(",", ports.stream().map(String::valueOf).toList());
        String script =
                "$ports=@(" + portList + ");" +
                "foreach($p in $ports){" +
                "  $c=Get-NetTCPConnection -LocalPort $p -State Listen -ErrorAction SilentlyContinue;" +
                "  if($c){ $c | Select-Object -ExpandProperty OwningProcess -Unique | ForEach-Object {" +
                "    try{ Stop-Process -Id $_ -Force -ErrorAction Stop; Write-Host \"killed $_ on $p\" }" +
                "    catch{ Write-Host \"failed $_ on ${p}: $($_.Exception.Message)\" } } }" +
                "}";
        runPowerShell(script, 15).ifPresent(lines -> lines.forEach(l -> log.debug("killByPorts: {}", l)));
    }

    /** Returns the set of listening TCP ports whose OwningProcess is in the given PID set. */
    public static List<Integer> listeningPortsOfPids(Collection<Long> pids) {
        if (pids == null || pids.isEmpty()) return Collections.emptyList();
        Map<Long, List<Integer>> snapshot = snapshotListeningByPid();
        return pids.stream()
                .flatMap(pid -> snapshot.getOrDefault(pid, List.of()).stream())
                .distinct()
                .sorted()
                .toList();
    }

    /** Cached snapshot: pid -> listening ports. Avoids spawning PowerShell per-project per-poll. */
    private static volatile Map<Long, List<Integer>> snapshotCache = Collections.emptyMap();
    private static volatile long snapshotCacheTs = 0L;
    private static final long SNAPSHOT_TTL_MS = 3_000;
    private static final Object snapshotLock = new Object();
    private static final AtomicBoolean refreshing = new AtomicBoolean();

    /**
     * Returns a snapshot of all currently-listening TCP ports grouped by OwningProcess. Only the very
     * first call waits for PowerShell; afterwards an expired snapshot is still returned immediately
     * while a single background refresh runs, so a poll never blocks on the ~1s PowerShell call.
     */
    public static Map<Long, List<Integer>> snapshotListeningByPid() {
        if (snapshotCacheTs == 0L) {
            synchronized (snapshotLock) {
                if (snapshotCacheTs == 0L) {
                    snapshotCache = querySnapshot();
                    snapshotCacheTs = System.currentTimeMillis();
                }
            }
            return snapshotCache;
        }
        if (System.currentTimeMillis() - snapshotCacheTs >= SNAPSHOT_TTL_MS && refreshing.compareAndSet(false, true)) {
            Thread t = new Thread(() -> {
                try {
                    snapshotCache = querySnapshot();
                    snapshotCacheTs = System.currentTimeMillis();
                } finally {
                    refreshing.set(false);
                }
            }, "pm-port-snapshot");
            t.setDaemon(true);
            t.start();
        }
        return snapshotCache;
    }

    private static Map<Long, List<Integer>> querySnapshot() {
        // Use single quotes + -f operator to avoid double-quote escaping issues
        // when Java's ProcessBuilder passes the script through Windows arg quoting.
        String script =
                "Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue | " +
                "ForEach-Object { '{0} {1}' -f $_.OwningProcess, $_.LocalPort }";
        return runPowerShell(script, 5).map(PortUtils::parsePidPortLines).orElse(Collections.emptyMap());
    }

    /** Parses {@code "<pid> <port>"} lines into pid -> ports, skipping anything malformed. */
    static Map<Long, List<Integer>> parsePidPortLines(List<String> lines) {
        Map<Long, List<Integer>> result = new HashMap<>();
        for (String raw : lines) {
            String line = raw.trim();
            int sp = line.indexOf(' ');
            if (sp <= 0) continue;
            try {
                long pid = Long.parseLong(line.substring(0, sp));
                int port = Integer.parseInt(line.substring(sp + 1).trim());
                result.computeIfAbsent(pid, k -> new ArrayList<>()).add(port);
            } catch (NumberFormatException ignored) {}
        }
        return result;
    }

    /**
     * Runs a PowerShell script and returns its output lines, or empty if it could not start or
     * did not finish within {@code timeoutSeconds} (it is killed then). Output is read on a daemon
     * thread so a hung child can't block the caller past the timeout.
     */
    static Optional<List<String>> runPowerShell(String script, long timeoutSeconds) {
        Process p = null;
        try {
            p = new ProcessBuilder("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", script)
                    .redirectErrorStream(true)
                    .start();
            List<String> lines = Collections.synchronizedList(new ArrayList<>());
            Thread reader = startReader(p, lines);
            if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                log.warn("PowerShell timed out after {}s; killed it", timeoutSeconds);
                return Optional.empty();
            }
            reader.join(1_000); // let the reader consume output still buffered after exit
            return Optional.of(List.copyOf(lines));
        } catch (IOException | InterruptedException e) {
            if (p != null) p.destroyForcibly();
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("PowerShell failed: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /** Drains a process's stdout into {@code sink} on a daemon thread. */
    private static Thread startReader(Process p, List<String> sink) {
        Thread reader = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), Charset.forName("GBK")))) {
                String line;
                while ((line = r.readLine()) != null) sink.add(line);
            } catch (IOException ignored) {}
        }, "pm-ps-read");
        reader.setDaemon(true);
        reader.start();
        return reader;
    }
}
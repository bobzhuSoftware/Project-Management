package com.pm.process;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

@Slf4j
final class ProcessTrees {

    private ProcessTrees() {}

    /**
     * Kill a process and everything it spawned. Descendants are snapshotted twice (a dying build
     * tool can spawn a last child), then the root is killed; {@code taskkill /T /F} is the fallback
     * if the root survives.
     */
    static void killTree(long pid) {
        Optional<ProcessHandle> root = ProcessHandle.of(pid);
        if (root.isEmpty()) return;
        ProcessHandle h = root.get();
        for (int pass = 0; pass < 2; pass++) {
            h.descendants().forEach(d -> {
                log.debug("destroyForcibly descendant pid={}", d.pid());
                d.destroyForcibly();
            });
        }
        log.debug("destroyForcibly root pid={}", h.pid());
        h.destroyForcibly();
        try {
            h.onExit().get(2, TimeUnit.SECONDS);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            if (!h.isAlive()) return;
            try {
                Process tk = new ProcessBuilder("taskkill", "/PID", String.valueOf(pid), "/T", "/F")
                        .redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .start();
                if (!tk.waitFor(5, TimeUnit.SECONDS)) tk.destroyForcibly();
            } catch (IOException | InterruptedException ex) {
                if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
                log.warn("taskkill fallback failed for pid={}: {}", pid, ex.getMessage());
            }
        }
    }
}

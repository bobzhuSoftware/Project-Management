package com.pm.process;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * State shared by {@link ProcessSupervisor} (launches) and {@link CommandRunner} (script commands):
 * the live processes keyed by launch / command id, one lock per id, and the shutdown flags that
 * tell exit callbacks to leave beans and the database alone.
 */
@Slf4j
@Component
public class ProcessRegistry {

    private final ConcurrentHashMap<String, ManagedProcess> live = new ConcurrentHashMap<>();
    private final Set<Process> transientProcesses = ConcurrentHashMap.newKeySet();
    /**
     * One lock per launch / command id, so a slow stop (stop command + port kill can take tens of
     * seconds) only serialises operations on that same launch instead of blocking every other one.
     */
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();
    /** Set once the JVM starts cascade-killing children, so their forced exits aren't reported as results. */
    private volatile boolean jvmShuttingDown = false;
    /** Set when this Spring context closes (incl. DevTools restart). */
    private volatile boolean contextClosed = false;

    Object lockFor(String id) {
        return locks.computeIfAbsent(id, k -> new Object());
    }

    /** The live process of a launch or script command, or null. */
    ManagedProcess get(String id) {
        return live.get(id);
    }

    public Optional<ManagedProcess> getLive(String id) {
        return Optional.ofNullable(live.get(id));
    }

    void put(String id, ManagedProcess mp) {
        live.put(id, mp);
    }

    /** Removes the entry only if it still belongs to {@code mp} (a quick restart may have replaced it). */
    void remove(String id, ManagedProcess mp) {
        live.remove(id, mp);
    }

    void removeDead() {
        live.forEach((id, mp) -> {
            if (!mp.isAlive()) live.remove(id, mp);
        });
    }

    /** Tracks a process outside the live map (a synchronous command) so PM exit still kills it. */
    void track(Process p) {
        transientProcesses.add(p);
    }

    void untrack(Process p) {
        transientProcesses.remove(p);
    }

    /** Handles of every process PM started and still knows about, for the kill-on-exit cascade. */
    List<ProcessHandle> allProcessHandles() {
        List<ProcessHandle> handles = new ArrayList<>();
        live.values().forEach(mp -> handles.add(mp.getProcess().toHandle()));
        transientProcesses.forEach(p -> handles.add(p.toHandle()));
        return handles;
    }

    boolean isJvmShuttingDown() {
        return jvmShuttingDown;
    }

    void markJvmShuttingDown() {
        jvmShuttingDown = true;
    }

    /** True once exit callbacks must not touch the database: JVM shutdown or Spring context closed. */
    boolean isShuttingDown() {
        return jvmShuttingDown || contextClosed;
    }

    @PreDestroy
    void onContextClose() {
        // Always runs on context close (including DevTools restart). Only release our own resources;
        // do NOT kill child processes here. The map is kept so the JVM exit hook (Ctrl+C), which can
        // run after this, still knows which processes to kill.
        log.info("Context close: detaching {} live process(es) — children keep running", live.size());
        contextClosed = true;
        live.values().forEach(ManagedProcess::close);
    }
}

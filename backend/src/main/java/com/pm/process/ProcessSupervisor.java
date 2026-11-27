package com.pm.process;

import com.pm.alerts.AlertService;
import com.pm.project.Launch;
import com.pm.project.Project;
import com.pm.project.ProjectStatus;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** Launch lifecycle: start / stop, runtime records for re-attach after a PM restart, status and port detection. */
@Slf4j
@Service
public class ProcessSupervisor {

    private final RuntimeStateRepository runtimeRepo;
    private final ShellCommandFactory shell;
    private final ProcessRegistry registry;
    private final AlertService alerts;
    /** Launches with a stop in progress; their exit is expected. */
    private final Set<String> stopping = ConcurrentHashMap.newKeySet();
    /** Re-attached launches seen alive by this PM, so their later death can be reported. */
    private final Set<String> attachedSeenAlive = ConcurrentHashMap.newKeySet();

    @Value("${pm.logs.dir}")
    private String logsDir;

    @Value("${pm.logs.ring-capacity:2000}")
    private int ringCapacity;

    @Value("${pm.shutdown.kill-children:true}")
    private boolean killChildrenOnShutdown;

    public ProcessSupervisor(RuntimeStateRepository runtimeRepo, ShellCommandFactory shell, ProcessRegistry registry,
                             AlertService alerts) {
        this.runtimeRepo = runtimeRepo;
        this.shell = shell;
        this.registry = registry;
        this.alerts = alerts;
    }

    @PostConstruct
    void onBoot() {
        log.info("ProcessSupervisor boot: {} runtime records found (killChildrenOnShutdown={})",
                runtimeRepo.count(), killChildrenOnShutdown);
        if (killChildrenOnShutdown) {
            // Register a JVM-level hook so we only cascade-kill on real JVM exit
            // (Ctrl+C, /api/_internal/shutdown, kill <pid>). Spring DevTools restart
            // tears down the application context but keeps the JVM alive, so this
            // hook will NOT fire on DevTools restart and child projects survive.
            Thread hook = new Thread(this::cascadeKillOnJvmExit, "pm-cascade-kill");
            Runtime.getRuntime().addShutdownHook(hook);
        }
    }

    /**
     * Kills every child PM manages (launches, script and synchronous commands, re-attached launches)
     * when {@code pm.shutdown.kill-children} is on. Call it before {@code SpringApplication.exit}:
     * closing the context closes the database, and the JVM hook alone would then miss launches
     * that were re-attached after a PM restart. Idempotent.
     */
    public void shutdownChildren() {
        if (!killChildrenOnShutdown) return;
        killAllChildren("PM exit");
    }

    /** Runs on JVM shutdown only (Ctrl+C, kill &lt;pid&gt;). Safe to assume Spring beans may already be closed. */
    private void cascadeKillOnJvmExit() {
        killAllChildren("JVM shutdown");
    }

    private void killAllChildren(String reason) {
        // Exits caused from here on are not results: don't record them as failed builds or crashes.
        registry.markJvmShuttingDown();
        try {
            // Live processes are killed through their own handle, which can't hit a reused PID.
            List<ProcessHandle> roots = new ArrayList<>(registry.allProcessHandles());
            // Launches re-attached after a PM restart are only known from their runtime records.
            // The database may already be closed during a JVM-only shutdown; then the live set is all we have.
            try {
                for (RuntimeStateEntity st : runtimeRepo.findAll()) {
                    if (registry.get(st.getLaunchId()) == null) ProcessHandle.of(st.getPid()).ifPresent(roots::add);
                }
            } catch (Exception ignored) {}

            List<ProcessHandle> alive = roots.stream().filter(ProcessHandle::isAlive).toList();
            if (alive.isEmpty()) return;
            log.info("{}: killing {} child process tree(s)", reason, alive.size());
            for (ProcessHandle h : alive) {
                h.descendants().forEach(ProcessHandle::destroyForcibly);
                h.destroyForcibly();
            }
        } catch (Throwable t) {
            // Also runs inside a shutdown hook, which must never throw.
            log.warn("{}: killing children failed: {}", reason, t.getMessage());
        }
    }

    /** Start a launch of a project. Throws if already running. */
    public ManagedProcess start(Launch launch, Project project) {
        synchronized (registry.lockFor(launch.getId())) {
            return doStart(launch, project);
        }
    }

    private ManagedProcess doStart(Launch launch, Project project) {
        ProjectStatus current = statusOf(launch.getId());
        if (current == ProjectStatus.RUNNING || current == ProjectStatus.ATTACHED) {
            throw new IllegalStateException("Launch already running: " + project.getName() + " / " + launch.getName());
        }

        File workDir = new File(project.getRootDirectory());
        if (!workDir.isDirectory()) {
            throw new IllegalArgumentException("Root directory does not exist: " + project.getRootDirectory());
        }

        ProcessBuilder pb = shell.forLaunch(launch.getStartCommand(), workDir);

        Process p;
        try {
            p = pb.start();
        } catch (IOException e) {
            throw new RuntimeException("Failed to start process: " + e.getMessage(), e);
        }

        ManagedProcess mp = new ManagedProcess(launch.getId(), p, new RingBuffer(ringCapacity), Paths.get(logsDir));
        registry.put(launch.getId(), mp);

        RuntimeStateEntity state = new RuntimeStateEntity();
        state.setLaunchId(launch.getId());
        state.setPid(p.pid());
        state.setStartedAt(mp.getStartedAt());
        state.setRecordedPorts(launch.getPorts());
        runtimeRepo.save(state);

        // Clean up as soon as the process exits on its own, so status reads never have to mutate.
        p.onExit().thenRun(() -> onLaunchExit(launch.getId(), mp));

        log.info("Started {} / {} (pid={}, cmd={})", project.getName(), launch.getName(), p.pid(), launch.getStartCommand());
        return mp;
    }

    /**
     * Evicts an exited launch and drops its runtime record. Only touches state that still belongs to
     * this process, so a quick restart of the same launch is never clobbered by the old exit.
     * {@link ManagedProcess#close()} is deliberately not called: the stdout pump drains the remaining
     * output and completes the subscribers on its own.
     */
    private void onLaunchExit(String launchId, ManagedProcess mp) {
        if (registry.isShuttingDown()) return;
        registry.remove(launchId, mp);
        deleteRuntimeRecordIfPid(launchId, mp.getPid());
        if (!mp.isCancelRequested()) {
            alerts.launchExited(launchId, mp.getProcess().exitValue());
        }
    }

    private void deleteRuntimeRecordIfPid(String launchId, long pid) {
        try {
            runtimeRepo.findById(launchId)
                    .filter(st -> st.getPid() == pid)
                    .ifPresent(runtimeRepo::delete);
        } catch (RuntimeException e) {
            log.debug("Could not purge runtime record of {}: {}", launchId, e.toString());
        }
    }

    /**
     * Safety net for state the exit callbacks can't cover: launches re-attached after a PM restart
     * (no {@link Process} to watch) and anything a callback missed.
     */
    @Scheduled(initialDelay = 2_000, fixedDelay = 10_000)
    void purgeStaleRuntimeState() {
        if (registry.isShuttingDown()) return;
        registry.removeDead();
        try {
            for (RuntimeStateEntity st : runtimeRepo.findAll()) {
                String id = st.getLaunchId();
                if (registry.get(id) != null || stopping.contains(id)) continue;
                boolean alive = ProcessHandle.of(st.getPid()).map(ProcessHandle::isAlive).orElse(false);
                if (alive) {
                    attachedSeenAlive.add(id);
                } else {
                    deleteRuntimeRecordIfPid(id, st.getPid());
                    log.debug("Purged stale runtime record of {} (pid={})", id, st.getPid());
                    // Records of processes already gone when this PM started (e.g. killed on the last
                    // exit) are just cleaned up; only a re-attached launch dying now is news.
                    if (attachedSeenAlive.remove(id)) alerts.launchExited(id, null);
                }
            }
        } catch (RuntimeException e) {
            log.debug("purgeStaleRuntimeState failed: {}", e.toString());
        }
    }

    /** Stop a launch: optional stop command -> kill process tree -> kill by ports. */
    public void stop(Launch launch, Project project) {
        synchronized (registry.lockFor(launch.getId())) {
            // Marks the exit as requested, so neither the exit callback nor the sweep raises an alert.
            stopping.add(launch.getId());
            attachedSeenAlive.remove(launch.getId());
            ManagedProcess mp = registry.get(launch.getId());
            if (mp != null) mp.markCancelRequested();
            try {
                doStop(launch, project);
            } finally {
                stopping.remove(launch.getId());
            }
        }
    }

    private void doStop(Launch launch, Project project) {
        ManagedProcess mp = registry.get(launch.getId());
        Optional<RuntimeStateEntity> stateOpt = runtimeRepo.findById(launch.getId());

        // 1) Run user-provided stop command if any.
        if (launch.getStopCommand() != null && !launch.getStopCommand().isBlank()) {
            try {
                ProcessBuilder pb = shell.forCommand(launch.getStopCommand(), new File(project.getRootDirectory()));
                pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
                Process p = pb.start();
                p.waitFor(20, TimeUnit.SECONDS);
                if (p.isAlive()) p.destroyForcibly();
            } catch (IOException | InterruptedException e) {
                log.warn("stopCommand failed for {} / {}: {}", project.getName(), launch.getName(), e.getMessage());
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            }
        }

        // 2) Destroy process tree via ProcessHandle.
        Long pid = mp != null ? mp.getPid() : stateOpt.map(RuntimeStateEntity::getPid).orElse(null);
        if (pid != null) {
            ProcessTrees.killTree(pid);
        }

        // 3) Belt-and-braces: kill anything still listening on declared ports.
        List<Integer> ports = launch.getPorts();
        if (ports != null && !ports.isEmpty()) {
            PortUtils.killByPorts(ports);
        }

        // 4) Cleanup. The exit callback may be purging the same record concurrently, so go through
        // the race-tolerant helper instead of deleting the (possibly already gone) entity directly.
        if (mp != null) {
            mp.close();
            registry.remove(launch.getId(), mp);
        }
        stateOpt.ifPresent(st -> deleteRuntimeRecordIfPid(launch.getId(), st.getPid()));
        log.info("Stopped {} / {} (pid={})", project.getName(), launch.getName(), pid);
    }

    /**
     * Resolve current status. Read-only: exited processes are cleaned up by their exit callback and
     * by {@link #purgeStaleRuntimeState()}, never here.
     */
    public ProjectStatus statusOf(String launchId) {
        ManagedProcess mp = registry.get(launchId);
        if (mp != null) {
            return mp.isAlive() ? ProjectStatus.RUNNING : ProjectStatus.STOPPED;
        }
        boolean attached = runtimeRepo.findById(launchId)
                .flatMap(st -> ProcessHandle.of(st.getPid()))
                .map(ProcessHandle::isAlive)
                .orElse(false);
        return attached ? ProjectStatus.ATTACHED : ProjectStatus.STOPPED;
    }

    public Optional<ManagedProcess> getLive(String launchId) {
        return Optional.ofNullable(registry.get(launchId));
    }

    public Optional<RuntimeStateEntity> getRuntimeState(String projectId) {
        return runtimeRepo.findById(projectId);
    }

    /** TTL cache: projectId -> (timestamp, ports). Avoids running PowerShell on every poll. */
    private final java.util.concurrent.ConcurrentHashMap<String, long[]> portCacheTs = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, List<Integer>> portCache = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long PORT_CACHE_TTL_MS = 5_000;

    /** Detect the actual TCP ports that the launch's process tree is listening on. */
    public List<Integer> detectListeningPorts(String launchId) {
        ManagedProcess mp = registry.get(launchId);
        Long pid = mp != null
                ? mp.getPid()
                : runtimeRepo.findById(launchId).map(RuntimeStateEntity::getPid).orElse(null);
        if (pid == null) return List.of();

        long now = System.currentTimeMillis();
        long[] ts = portCacheTs.get(launchId);
        if (ts != null && now - ts[0] < PORT_CACHE_TTL_MS) {
            List<Integer> cached = portCache.get(launchId);
            if (cached != null) return cached;
        }

        Optional<ProcessHandle> root = ProcessHandle.of(pid);
        if (root.isEmpty()) return List.of();
        java.util.Set<Long> pids = new java.util.HashSet<>();
        pids.add(pid);
        root.get().descendants().forEach(d -> pids.add(d.pid()));

        List<Integer> ports = PortUtils.listeningPortsOfPids(pids);
        // Filter out Windows dynamic/ephemeral range (49152-65535).
        // Anything in there is almost always an internal socket (H2 AUTO_SERVER,
        // language runtime IPC, debug agent, etc.) — not a service the user
        // would point a browser at. Registered ports (those configured on the
        // launch) are still shown verbatim because they come from launch.getPorts(),
        // not from this detection path.
        List<Integer> filtered = ports.stream()
                .filter(p -> p > 0 && p < 49152)
                .toList();
        portCache.put(launchId, filtered);
        portCacheTs.put(launchId, new long[]{now});
        return filtered;
    }

}

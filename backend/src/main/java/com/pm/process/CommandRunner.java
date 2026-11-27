package com.pm.process;

import com.pm.project.Project;
import com.pm.project.ProjectCommand;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Runs a project's maintenance commands: synchronously with a timeout, or as a background script with live logs. */
@Slf4j
@Service
public class CommandRunner {

    /** How a script command ended; lets callers tell a failed build from a stopped or timed-out one. */
    public record CommandExit(int exitCode, boolean cancelled, boolean timedOut) {}

    /** Snapshot of a running command. {@code lastOutputAt} is null for synchronous commands (no live output). */
    public record CommandRunState(Instant startedAt, Instant lastOutputAt) {}

    /** A synchronous (non-script) command in flight, tracked so it can be cancelled from another request. */
    private static final class SyncRun {
        final Process process;
        final Instant startedAt = Instant.now();
        volatile boolean cancelled;

        SyncRun(Process process) {
            this.process = process;
        }
    }

    /**
     * Run one of the project's maintenance commands synchronously. When the command requires it,
     * the caller must ensure no launch of this project is running so build artifacts
     * (target/, node_modules, ...) are not locked. Returns the combined stdout/stderr.
     * Deliberately not {@code synchronized}: a long command must not block start/stop of other
     * launches. It is tracked in {@link #syncRuns} so {@link #stopCommand} can cancel it, and a
     * timeout kills the whole process tree rather than just the PowerShell wrapper.
     */
    public String runCommand(Project project, ProjectCommand command) {
        if (command.getCommand() == null || command.getCommand().isBlank()) {
            throw new IllegalStateException("No command configured for: " + command.getName());
        }
        if (isCommandRunning(command.getId())) {
            throw new IllegalStateException("Command '" + command.getName() + "' is already running.");
        }

        File workDir = new File(project.getRootDirectory());
        if (!workDir.isDirectory()) {
            throw new IllegalArgumentException("Root directory does not exist: " + project.getRootDirectory());
        }

        int timeoutSeconds = command.getTimeoutSeconds() != null && command.getTimeoutSeconds() > 0
                ? command.getTimeoutSeconds()
                : 120;

        ProcessBuilder pb = shell.forCommand(command.getCommand(), workDir);

        SyncRun run = null;
        try {
            Process p = pb.start();
            run = new SyncRun(p);
            registry.track(p);
            if (syncRuns.putIfAbsent(command.getId(), run) != null) {
                ProcessTrees.killTree(p.pid());
                throw new IllegalStateException("Command '" + command.getName() + "' is already running.");
            }
            java.util.concurrent.CompletableFuture<String> outputFuture = readAllAsync(p.getInputStream());
            boolean finished = p.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                ProcessTrees.killTree(p.pid());
                throw new CommandTimeoutException(
                        "Command '" + command.getName() + "' timed out after " + timeoutSeconds + "s for: " + project.getName());
            }
            if (run.cancelled) {
                throw new CommandCancelledException(
                        "Command '" + command.getName() + "' was stopped for: " + project.getName());
            }
            String output;
            try {
                output = outputFuture.get(5, TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException te) {
                output = "";
            }
            int exit = p.exitValue();
            if (exit != 0) {
                throw new CommandFailedException(
                        "Command '" + command.getName() + "' failed (exit " + exit + "):\n" + output, exit);
            }
            log.info("Ran command '{}' on {} (cmd={})", command.getName(), project.getName(), command.getCommand());
            return output;
        } catch (IOException | InterruptedException | java.util.concurrent.ExecutionException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new RuntimeException(
                    "Command '" + command.getName() + "' failed for " + project.getName() + ": " + e.getMessage(), e);
        } finally {
            if (run != null) {
                syncRuns.remove(command.getId(), run);
                registry.untrack(run.process);
            }
        }
    }

    private final ShellCommandFactory shell;
    private final ProcessRegistry registry;
    private final ConcurrentHashMap<String, SyncRun> syncRuns = new ConcurrentHashMap<>();
    private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "pm-command-watchdog");
        t.setDaemon(true);
        return t;
    });

    @Value("${pm.logs.dir}")
    private String logsDir;

    @Value("${pm.logs.ring-capacity:2000}")
    private int ringCapacity;

    public CommandRunner(ShellCommandFactory shell, ProcessRegistry registry) {
        this.shell = shell;
        this.registry = registry;
    }

    @PreDestroy
    void onShutdown() {
        watchdog.shutdownNow();
    }

    /**
     * Run a long-running script command asynchronously: start it in the background as a managed
     * process, stream its output to the logs (keyed by command id), and return immediately. Unlike
     * {@link #runCommand} there is no default timeout — use this for builds that may take minutes.
     * An explicit {@code timeoutSeconds} on the command acts as a maximum run time, after which the
     * process tree is killed; it can also be stopped at any time via {@link #stopCommand}.
     * {@code onExit} (optional) receives how the script ended when it finishes; it is
     * not called when the JVM is shutting down.
     */
    public void runCommandAsync(Project project, ProjectCommand command, Consumer<CommandExit> onExit) {
        synchronized (registry.lockFor(command.getId())) {
            doRunCommandAsync(project, command, onExit);
        }
    }

    private void doRunCommandAsync(Project project, ProjectCommand command, Consumer<CommandExit> onExit) {
        if (command.getCommand() == null || command.getCommand().isBlank()) {
            throw new IllegalStateException("No command configured for: " + command.getName());
        }
        ManagedProcess existing = registry.get(command.getId());
        if (existing != null && existing.isAlive()) {
            throw new IllegalStateException("Command '" + command.getName() + "' is already running.");
        }

        File workDir = new File(project.getRootDirectory());
        if (!workDir.isDirectory()) {
            throw new IllegalArgumentException("Root directory does not exist: " + project.getRootDirectory());
        }

        ProcessBuilder pb = shell.forCommand(command.getCommand(), workDir);

        Process p;
        try {
            p = pb.start();
        } catch (IOException e) {
            throw new RuntimeException("Failed to start command '" + command.getName() + "': " + e.getMessage(), e);
        }

        ManagedProcess mp = new ManagedProcess(command.getId(), p, new RingBuffer(ringCapacity), Paths.get(logsDir));
        registry.put(command.getId(), mp);

        Integer timeout = command.getTimeoutSeconds();
        ScheduledFuture<?> timeoutTask = null;
        if (timeout != null && timeout > 0) {
            timeoutTask = watchdog.schedule(() -> {
                if (mp.isAlive()) {
                    mp.markTimedOut();
                    mp.note("[pm] timed out after " + timeout + "s — killing process tree");
                    ProcessTrees.killTree(mp.getPid());
                }
            }, timeout, TimeUnit.SECONDS);
        }
        final ScheduledFuture<?> timeoutTaskRef = timeoutTask;

        // Evict from the live registry once the script finishes; the archived log file remains.
        p.onExit().thenRun(() -> {
            if (timeoutTaskRef != null) timeoutTaskRef.cancel(false);
            registry.remove(command.getId(), mp);
            if (onExit != null && !registry.isJvmShuttingDown()) {
                try {
                    onExit.accept(new CommandExit(p.exitValue(), mp.isCancelRequested(), mp.isTimedOut()));
                } catch (RuntimeException e) {
                    log.warn("Exit callback for command '{}' failed: {}", command.getName(), e.toString());
                }
            }
        });

        log.info("Started script command '{}' on {} (pid={}, cmd={})",
                command.getName(), project.getName(), p.pid(), command.getCommand());
    }

    /**
     * Stop a running command (script or synchronous) by killing its whole process tree.
     * Not {@code synchronized} so it can never queue behind another long operation.
     * Returns true when something was actually running and got stopped.
     */
    public boolean stopCommand(String commandId) {
        boolean stopped = false;

        ManagedProcess mp = registry.get(commandId);
        if (mp != null && mp.isAlive()) {
            mp.markCancelRequested();
            mp.note("[pm] stop requested — killing process tree (pid=" + mp.getPid() + ")");
            ProcessTrees.killTree(mp.getPid());
            try {
                mp.getProcess().waitFor(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            stopped = true;
        }

        SyncRun run = syncRuns.get(commandId);
        if (run != null && run.process.isAlive()) {
            run.cancelled = true;
            ProcessTrees.killTree(run.process.pid());
            stopped = true;
        }

        if (stopped) log.info("Stopped command {}", commandId);
        return stopped;
    }

    /** True while a command (script or synchronous) is still running. */
    public boolean isCommandRunning(String commandId) {
        return commandRunState(commandId).isPresent();
    }

    public Optional<CommandRunState> commandRunState(String commandId) {
        ManagedProcess mp = registry.get(commandId);
        if (mp != null && mp.isAlive()) {
            return Optional.of(new CommandRunState(mp.getStartedAt(), mp.getLastOutputAt()));
        }
        SyncRun run = syncRuns.get(commandId);
        if (run != null && run.process.isAlive()) {
            return Optional.of(new CommandRunState(run.startedAt, null));
        }
        return Optional.empty();
    }

    /**
     * Reads a process's stdout fully on a daemon thread so a hung child cannot block the
     * caller past its waitFor timeout. The caller bounds the wait via waitFor + future timeout.
     */
    private static java.util.concurrent.CompletableFuture<String> readAllAsync(java.io.InputStream in) {
        return java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try {
                return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            } catch (IOException e) {
                return "";
            }
        });
    }
}

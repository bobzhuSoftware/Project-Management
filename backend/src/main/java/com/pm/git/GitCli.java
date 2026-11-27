package com.pm.git;

import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Low-level git access shared by the git services: runs the system {@code git} CLI (so the user's
 * credential helper / SSH key is reused) and a few small repository checks.
 */
final class GitCli {

    private GitCli() {}

    static final long GIT_PROCESS_TIMEOUT_SECONDS = 120;

    /** Network status checks (fetch during refresh) must fail fast, not hang. */
    static final long GIT_FETCH_TIMEOUT_SECONDS = 20;

    static final int DIFF_MAX_BYTES = 400_000;

    static final int COMMIT_MESSAGE_MAX = 500;

    static void runGit(File workDir, List<String> steps, String... args) throws GitCommandException {
        runGit(workDir, steps, GIT_PROCESS_TIMEOUT_SECONDS, false, args);
    }

    /**
     * Runs a git command. When {@code nonInteractive} is true the command is
     * forced to fail fast instead of blocking on any authentication prompt
     * (credential-helper GUI, SSH passphrase, host-key confirmation) — this is
     * what status/refresh fetches need so the UI never hangs.
     */
    static void runGit(File workDir, List<String> steps, long timeoutSeconds, boolean nonInteractive, String... args)
            throws GitCommandException {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        if (nonInteractive) {
            // Keep the credential helper enabled so *cached* credentials are still
            // used silently, but forbid it from popping an interactive GUI/prompt
            // that would block the process indefinitely.
            cmd.add("-c");
            cmd.add("credential.interactive=false");
        }
        for (String a : args) cmd.add(a);
        String pretty = String.join(" ", cmd);
        steps.add("$ " + pretty);

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(workDir);
        pb.redirectErrorStream(true);
        // Force English output so messages are stable for users to read.
        pb.environment().put("LC_ALL", "C");
        pb.environment().put("LANG", "C");
        // Disable interactive prompts; we cannot answer them.
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        // Keep SSH non-interactive so a passphrase / host-key prompt cannot hang us.
        pb.environment().put("GIT_SSH_COMMAND",
                "ssh -o BatchMode=yes -o StrictHostKeyChecking=accept-new -o ConnectTimeout=10");

        Process proc;
        try {
            proc = pb.start();
        } catch (IOException e) {
            throw new GitCommandException("Failed to launch git: " + e.getMessage(), "");
        }

        // Drain stdout on a background thread. Reading inline would block this
        // thread in read() whenever git stalls (e.g. waiting on auth), so the
        // waitFor timeout below could never fire and the request would hang.
        final StringBuilder sink = new StringBuilder();
        Thread reader = new Thread(() -> {
            String o = drain(proc.getInputStream());
            synchronized (sink) { sink.append(o); }
        }, "git-output-reader");
        reader.setDaemon(true);
        reader.start();

        boolean finished;
        try {
            finished = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            proc.destroyForcibly();
            throw new GitCommandException("Interrupted while running: " + pretty, joinReader(reader, sink));
        }
        if (!finished) {
            proc.destroyForcibly();
            throw new GitCommandException(
                    "Timed out after " + timeoutSeconds + "s running: " + pretty, joinReader(reader, sink));
        }
        String output = joinReader(reader, sink);
        if (!output.isBlank()) {
            steps.add(output.stripTrailing());
        }
        if (proc.exitValue() != 0) {
            String summary = firstNonBlankLine(output);
            throw new GitCommandException(pretty + " failed (" + proc.exitValue() + "): " + summary, output);
        }
    }

    /** Waits briefly for the output reader to finish, then returns what it captured. */
    static String joinReader(Thread reader, StringBuilder sink) {
        try {
            reader.join(2000);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        synchronized (sink) { return sink.toString(); }
    }

    static String drain(InputStream in) {
        try (in) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            return buf.toString();
        } catch (IOException e) {
            return "";
        }
    }

    static String firstNonBlankLine(String s) {
        if (s == null) return "";
        for (String line : s.split("\\R")) {
            String t = line.trim();
            if (!t.isEmpty()) return t;
        }
        return "";
    }

    /**
     * Runs git and returns captured stdout/stderr. Unlike {@link #runGit}, exit
     * code 1 is treated as success because {@code git diff} uses it to signal
     * "differences found". Output is capped at {@link #DIFF_MAX_BYTES}.
     */
    static String runGitCapture(File workDir, String... args) throws GitCommandException {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        for (String a : args) cmd.add(a);
        String pretty = String.join(" ", cmd);

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(workDir);
        pb.redirectErrorStream(true);
        pb.environment().put("LC_ALL", "C");
        pb.environment().put("LANG", "C");
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");

        Process proc;
        try {
            proc = pb.start();
        } catch (IOException e) {
            throw new GitCommandException("Failed to launch git: " + e.getMessage(), "");
        }

        String output = drainLimited(proc.getInputStream(), DIFF_MAX_BYTES);
        boolean finished;
        try {
            finished = proc.waitFor(GIT_PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            proc.destroyForcibly();
            throw new GitCommandException("Interrupted while running: " + pretty, output);
        }
        if (!finished) {
            proc.destroyForcibly();
            throw new GitCommandException("Timeout running: " + pretty, output);
        }
        int code = proc.exitValue();
        // git diff / diff --no-index: 0 = no differences, 1 = differences found.
        if (code != 0 && code != 1) {
            throw new GitCommandException(pretty + " failed (" + code + "): " + firstNonBlankLine(output), output);
        }
        return output;
    }

    static String drainLimited(InputStream in, long maxBytes) {
        try (in) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) > 0 && buf.size() < maxBytes) {
                buf.write(chunk, 0, n);
            }
            return buf.toString();
        } catch (IOException e) {
            return "";
        }
    }

    /** Runs {@code git fetch --prune}, discarding its step output. */
    static void fetchQuietly(File root) throws GitCommandException {
        runGit(root, new ArrayList<>(), GIT_FETCH_TIMEOUT_SECONDS, true, "fetch", "--prune");
    }

    static boolean isGitRepo(File root) {
        try (Repository repo = new FileRepositoryBuilder()
                .findGitDir(root)
                .readEnvironment()
                .build()) {
            return repo.getObjectDatabase().exists();
        } catch (Exception e) {
            return false;
        }
    }

    static String nullDevice() {
        return System.getProperty("os.name").toLowerCase().contains("win") ? "NUL" : "/dev/null";
    }

    /** Normalises a client-supplied path and rejects traversal / absolute paths. */
    static String sanitizeRelPath(String path) {
        String rel = path == null ? "" : path.replace('\\', '/').trim();
        if (rel.isEmpty() || rel.startsWith("/") || rel.contains("..") || rel.matches("^[A-Za-z]:.*")) {
            throw new IllegalArgumentException("Invalid path: " + path);
        }
        return rel;
    }
}

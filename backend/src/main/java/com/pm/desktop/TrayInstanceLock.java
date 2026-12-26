package com.pm.desktop;

import java.awt.Desktop;
import java.io.IOException;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps tray mode to a single running instance per data directory.
 *
 * <p>An OS file lock on {@code data/pm-tray.lock} is taken in {@code main()} before Spring starts and
 * held for the life of the process; the OS releases it on any exit (including a hard kill), so a
 * crash never leaves a stale lock. Once the web server is up, the owner records its port and PID in
 * {@code data/pm-tray.json} so a second launch (or start-tray.ps1) can hand off to it instead.
 */
public final class TrayInstanceLock {

    static final Path DATA_DIR = Paths.get("data");
    static final Path LOCK_FILE = DATA_DIR.resolve("pm-tray.lock");
    static final Path INFO_FILE = DATA_DIR.resolve("pm-tray.json");

    private static final Pattern PORT = Pattern.compile("\"port\"\\s*:\\s*(\\d+)");
    private static final Pattern PID = Pattern.compile("\"pid\"\\s*:\\s*(\\d+)");
    private static final Pattern HOST = Pattern.compile("\"host\"\\s*:\\s*\"([^\"]+)\"");

    // Strong references so the channel (and thus the lock) is never closed by GC.
    private static FileChannel channel;
    private static FileLock lock;

    private TrayInstanceLock() {
    }

    /** @return true if this process now owns the tray instance lock. */
    public static synchronized boolean tryAcquire() {
        if (lock != null) return true;
        try {
            Files.createDirectories(DATA_DIR);
            FileChannel ch = FileChannel.open(LOCK_FILE, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            FileLock l;
            try {
                l = ch.tryLock();
            } catch (OverlappingFileLockException e) {
                l = null;
            }
            if (l == null) {
                ch.close();
                return false;
            }
            channel = ch;
            lock = l;
            return true;
        } catch (IOException e) {
            // Can't tell either way; don't block startup over an unwritable lock file.
            System.err.println("[tray] Instance lock unavailable (" + e.getMessage() + "); continuing without it.");
            return true;
        }
    }

    /** Records where this (lock-owning) instance is serving, for later launches to find. */
    public static synchronized void publish(String host, int port) {
        if (lock == null) return;
        String json = String.format("{\"pid\": %d, \"port\": %d, \"host\": \"%s\"}%n",
                ProcessHandle.current().pid(), port, host);
        try {
            Files.writeString(INFO_FILE, json, StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.err.println("[tray] Failed to write " + INFO_FILE + ": " + e.getMessage());
        }
    }

    /** Removes the info file; the lock itself is released by the OS when the process exits. */
    public static synchronized void unpublish() {
        if (lock == null) return;
        try {
            Files.deleteIfExists(INFO_FILE);
        } catch (IOException ignored) {
            // Best effort: a stale file is ignored by readers once its PID is gone.
        }
    }

    /** URL of the running instance, if its info file is present and its process is alive. */
    static Optional<String> runningInstanceUrl() {
        try {
            if (!Files.exists(INFO_FILE)) return Optional.empty();
            String json = Files.readString(INFO_FILE, StandardCharsets.UTF_8);
            Matcher pid = PID.matcher(json);
            Matcher port = PORT.matcher(json);
            if (!pid.find() || !port.find()) return Optional.empty();
            if (ProcessHandle.of(Long.parseLong(pid.group(1))).map(ProcessHandle::isAlive).orElse(false)) {
                Matcher host = HOST.matcher(json);
                return Optional.of("http://" + (host.find() ? host.group(1) : "127.0.0.1") + ":" + port.group(1));
            }
        } catch (IOException | RuntimeException ignored) {
            // Unreadable / half-written file: treat as unknown.
        }
        return Optional.empty();
    }

    /**
     * Called when another instance already owns the lock: bring its UI up instead of starting a
     * second tray. If it is still booting (no info file yet) it opens the UI itself when ready.
     */
    public static void handOffToRunningInstance() {
        Optional<String> url = runningInstanceUrl();
        if (url.isEmpty()) {
            System.err.println("[tray] Another instance is starting; exiting.");
            return;
        }
        System.err.println("[tray] Already running at " + url.get() + "; opening it instead.");
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(URI.create(url.get()));
            }
        } catch (Exception e) {
            System.err.println("[tray] Failed to open " + url.get() + ": " + e.getMessage());
        }
    }
}

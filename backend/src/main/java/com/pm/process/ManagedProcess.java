package com.pm.process;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

/** A live, managed external process with log fan-out. */
@Slf4j
public class ManagedProcess {

    /** Matches ANSI CSI / SGR escape sequences (color codes, cursor moves, etc.). */
    private static final Pattern ANSI_ESCAPE = Pattern.compile("\u001B\\[[;?0-9]*[A-Za-z]");

    private static final Charset GBK = Charset.forName("GBK");

    @Getter private final String projectId;
    @Getter private final Process process;
    @Getter private final long pid;
    @Getter private final Instant startedAt;
    @Getter private final RingBuffer logs;
    /** Directory of the archived log files, named {@code <id>-<yyyy-MM-dd>.log}; null disables archiving. */
    private final Path logDir;

    private final List<SseEmitter> subscribers = new CopyOnWriteArrayList<>();
    private final Thread pumpThread;
    private final Object fileLock = new Object();
    /** Guarded by {@link #fileLock}: the open writer and the day it was opened for (rolls over at midnight). */
    private BufferedWriter fileWriter;
    private LocalDate fileDate;
    private boolean fileDone;
    private volatile boolean closed = false;
    /** Last time the process produced a line of output (or its start time); lets the UI flag a stuck command. */
    @Getter private volatile Instant lastOutputAt;
    @Getter private volatile boolean cancelRequested = false;
    @Getter private volatile boolean timedOut = false;

    public ManagedProcess(String projectId, Process process, RingBuffer logs, Path logDir) {
        this.projectId = projectId;
        this.process = process;
        this.pid = process.pid();
        this.startedAt = Instant.now();
        this.lastOutputAt = this.startedAt;
        this.logs = logs;
        this.logDir = logDir;

        this.pumpThread = new Thread(this::pumpStdout, "pm-stdout-" + projectId);
        this.pumpThread.setDaemon(true);
        this.pumpThread.start();
    }

    public void subscribe(SseEmitter emitter) {
        subscribers.add(emitter);
        emitter.onCompletion(() -> subscribers.remove(emitter));
        emitter.onTimeout(() -> subscribers.remove(emitter));
        emitter.onError(e -> subscribers.remove(emitter));

        // Replay current buffer
        for (String line : logs.snapshot()) {
            try {
                emitter.send(SseEmitter.event().name("log").data(line));
            } catch (IOException e) {
                subscribers.remove(emitter);
                return;
            }
        }
    }

    public boolean isAlive() {
        return process.isAlive();
    }

    public void markCancelRequested() {
        cancelRequested = true;
    }

    public void markTimedOut() {
        timedOut = true;
    }

    /** Appends a PM-generated line ("[pm] ...") to the live buffer, subscribers and the archived log file. */
    public void note(String line) {
        logs.add(line);
        writeToFile(line);
        flushFile();
        broadcast(line);
    }

    private void pumpStdout() {
        try (InputStream in = process.getInputStream()) {
            // Create today's file up front so a silent process still has an archived log.
            synchronized (fileLock) { writerForToday(); }

            ByteArrayOutputStream lineBuf = new ByteArrayOutputStream(512);
            byte[] chunk = new byte[8192];
            int n;
            while (!closed && (n = in.read(chunk)) != -1) {
                int start = 0;
                for (int i = 0; i < n; i++) {
                    if (chunk[i] == '\n') {
                        lineBuf.write(chunk, start, i - start);
                        emitLine(lineBuf);
                        start = i + 1;
                    }
                }
                lineBuf.write(chunk, start, n - start);
                // Flush once per burst rather than per line: only when no more output is waiting, so
                // the archived file is current whenever the process goes quiet.
                if (in.available() == 0) flushFile();
            }
            if (lineBuf.size() > 0) emitLine(lineBuf);
        } catch (IOException e) {
            log.warn("[{}] stdout pump error: {}", projectId, e.getMessage());
        } finally {
            String exitLine = "[pm] process exited with code " + (process.isAlive() ? "?" : process.exitValue());
            logs.add(exitLine);
            writeToFile(exitLine);
            synchronized (fileLock) {
                closeWriter();
                fileDone = true;
            }
            broadcast(exitLine);
            subscribers.forEach(SseEmitter::complete);
            subscribers.clear();
        }
    }

    private void emitLine(ByteArrayOutputStream lineBuf) {
        byte[] bytes = lineBuf.toByteArray();
        lineBuf.reset();
        // Drop trailing CR (CRLF terminators).
        if (bytes.length > 0 && bytes[bytes.length - 1] == '\r') {
            bytes = Arrays.copyOf(bytes, bytes.length - 1);
        }
        String line = decodeSmart(bytes);
        String clean = stripAnsi(line);
        lastOutputAt = Instant.now();
        logs.add(clean);
        writeToFile(clean);
        broadcast(clean);
    }

    /** Try UTF-8 strict; on malformed bytes fall back to GBK (Windows CN system locale). */
    private static String decodeSmart(byte[] bytes) {
        if (bytes.length == 0) return "";
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException e) {
            return new String(bytes, GBK);
        }
    }

    /**
     * Returns the writer for today's file, rolling over to a new file when the date changes. If the
     * file can't be opened the writer stays null until the next day, so a broken path isn't retried per line.
     * Caller must hold {@link #fileLock}.
     */
    private BufferedWriter writerForToday() {
        if (fileDone || logDir == null) return null;
        LocalDate today = LocalDate.now();
        if (today.equals(fileDate)) return fileWriter;
        closeWriter();
        fileDate = today;
        Path file = logDir.resolve(projectId + "-" + today.format(DateTimeFormatter.ISO_DATE) + ".log");
        try {
            Files.createDirectories(logDir);
            fileWriter = Files.newBufferedWriter(
                    file,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.warn("[{}] cannot open log file {}: {}", projectId, file, e.getMessage());
        }
        return fileWriter;
    }

    /** Caller must hold {@link #fileLock}. */
    private void closeWriter() {
        if (fileWriter == null) return;
        try {
            fileWriter.close();
        } catch (IOException ignored) {
        } finally {
            fileWriter = null;
        }
    }

    private void writeToFile(String line) {
        synchronized (fileLock) {
            BufferedWriter w = writerForToday();
            if (w == null) return;
            try {
                w.write(DateTimeFormatter.ISO_INSTANT.format(Instant.now()));
                w.write(" ");
                w.write(line);
                w.newLine();
            } catch (IOException ignored) {}
        }
    }

    private void flushFile() {
        synchronized (fileLock) {
            if (fileWriter == null) return;
            try {
                fileWriter.flush();
            } catch (IOException ignored) {}
        }
    }

    private void broadcast(String line) {
        for (SseEmitter emitter : subscribers) {
            try {
                emitter.send(SseEmitter.event().name("log").data(line));
            } catch (IOException e) {
                subscribers.remove(emitter);
            }
        }
    }

    public void close() {
        closed = true;
        subscribers.forEach(SseEmitter::complete);
        subscribers.clear();
    }

    private static String stripAnsi(String s) {
        if (s == null || s.isEmpty()) return s;
        return ANSI_ESCAPE.matcher(s).replaceAll("");
    }
}

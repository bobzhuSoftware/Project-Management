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
import java.time.ZoneId;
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

    private static final DateTimeFormatter FILE_STAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss-SSS").withZone(ZoneId.systemDefault());

    /**
     * SSE event sent right before a log stream completes on purpose. Clients must close on it:
     * EventSource otherwise treats the completion as a dropped connection and reconnects, replaying the log.
     */
    public static final String END_EVENT = "end";

    @Getter private final String projectId;
    @Getter private final Process process;
    @Getter private final long pid;
    @Getter private final Instant startedAt;
    @Getter private final RingBuffer logs;
    /**
     * This run's archived log file, {@code <id>-<yyyy-MM-dd_HH-mm-ss-SSS>.log} (local start time, so names
     * sort chronologically); null when archiving is disabled. Each run gets its own file.
     */
    @Getter private final Path logFile;

    private final List<SseEmitter> subscribers = new CopyOnWriteArrayList<>();
    private final Thread pumpThread;
    private final Object fileLock = new Object();
    /** Guarded by {@link #fileLock}. */
    private BufferedWriter fileWriter;
    private boolean fileOpened;
    private boolean fileDone;
    private volatile boolean closed = false;
    /** Set once no more output will come; later subscribers get the buffer and then {@link #END_EVENT}. */
    private volatile boolean ended = false;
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
        this.logFile = logDir == null ? null : logDir.resolve(logFileName(projectId, startedAt));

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
        // The process may have exited while replaying; its pump won't see this subscriber any more.
        if (ended) endSubscriber(emitter);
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
            // Create the file up front so a silent process still has an archived log.
            synchronized (fileLock) { writer(); }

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
            ended = true;
            endSubscribers();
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

    static String logFileName(String id, Instant startedAt) {
        return id + "-" + FILE_STAMP.format(startedAt) + ".log";
    }

    /**
     * Returns the writer for this run's file, opening it on first use. If the file can't be opened the
     * writer stays null, so a broken path isn't retried per line. Caller must hold {@link #fileLock}.
     */
    private BufferedWriter writer() {
        if (fileDone || logFile == null) return null;
        if (fileOpened) return fileWriter;
        fileOpened = true;
        try {
            Files.createDirectories(logFile.getParent());
            fileWriter = Files.newBufferedWriter(
                    logFile,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.warn("[{}] cannot open log file {}: {}", projectId, logFile, e.getMessage());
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
            BufferedWriter w = writer();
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
        ended = true;
        endSubscribers();
    }

    private void endSubscribers() {
        for (SseEmitter emitter : subscribers) endSubscriber(emitter);
    }

    /**
     * Sends {@link #END_EVENT} and completes the stream. Only the caller that removes the emitter
     * does so, so a subscriber racing with process exit is ended exactly once.
     */
    private void endSubscriber(SseEmitter emitter) {
        if (!subscribers.remove(emitter)) return;
        try {
            emitter.send(SseEmitter.event().name(END_EVENT).data(""));
            emitter.complete();
        } catch (Exception ignored) {}
    }

    private static String stripAnsi(String s) {
        if (s == null || s.isEmpty()) return s;
        return ANSI_ESCAPE.matcher(s).replaceAll("");
    }
}

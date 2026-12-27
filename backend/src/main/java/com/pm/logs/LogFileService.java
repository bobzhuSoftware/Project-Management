package com.pm.logs;

import com.pm.process.ManagedProcess;
import com.pm.project.ProjectService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Archived log files of managed processes in {@code pm.logs.dir}, one per run
 * ({@code <ownerId>-<yyyy-MM-dd_HH-mm-ss-SSS>.log}; older installs wrote one per day, {@code <ownerId>-<date>.log}),
 * where the owner is a launch or a script command. Shared by the launch and command log endpoints.
 */
@Service
public class LogFileService {

    private static final int TAIL_LINES = 500;

    /**
     * Orders an owner's files newest first by name, whose timestamp ({@code <id>-<yyyy-MM-dd_HH-mm-ss-SSS>.log},
     * or legacy per-day {@code <id>-<yyyy-MM-dd>.log}) sorts chronologically. Modification time is not
     * used: on restart the old run's exit line can land after the new run's file was created.
     */
    private static final Comparator<Path> NEWEST_FIRST =
            Comparator.comparing((Path p) -> p.getFileName().toString()).reversed();

    public record LogFileEntry(String filename, long size, Instant modifiedAt) {}

    /** Wording of the archived-tail stream, which differs between launches and commands. */
    public record TailMessages(String noLogs, String showingTailOf, String end) {}

    private final Path dir;

    public LogFileService(@Value("${pm.logs.dir}") String logsDir) {
        this.dir = Paths.get(logsDir);
    }

    /** Archived files of the owner, newest run first. */
    public List<LogFileEntry> history(String ownerId) {
        return files(ownerId)
                .sorted(NEWEST_FIRST)
                .map(LogFileService::toEntry)
                .filter(Objects::nonNull)
                .toList();
    }

    /** The owner's most recent run (or, for legacy per-day files, day). */
    public Optional<Path> latest(String ownerId) {
        return files(ownerId).min(NEWEST_FIRST);
    }

    /**
     * One archived file of the owner, for streaming to the client. The name must belong to the
     * owner and may not leave the logs directory.
     */
    public Path resolve(String ownerId, String filename) {
        if (filename.contains("/") || filename.contains("\\") || filename.contains("..")) {
            throw new IllegalArgumentException("Invalid filename");
        }
        if (!filename.startsWith(ownerId + "-") || !filename.endsWith(".log")) {
            throw new IllegalArgumentException("Filename does not belong to " + ownerId);
        }
        Path file = dir.resolve(filename).normalize();
        if (!file.toAbsolutePath().startsWith(dir.toAbsolutePath().normalize())) {
            throw new IllegalArgumentException("Path escape detected");
        }
        if (!Files.isRegularFile(file)) {
            throw new ProjectService.NotFoundException("Log file not found: " + filename);
        }
        return file;
    }

    /**
     * Streams the last {@value #TAIL_LINES} lines of the owner's newest archived file to
     * {@code emitter} on a background thread, then completes it. Used when no live process exists.
     */
    public void streamLatestTail(SseEmitter emitter, String ownerId, TailMessages msg) {
        Thread t = new Thread(() -> {
            try {
                Path latest = latest(ownerId).orElse(null);
                if (latest == null) {
                    send(emitter, msg.noLogs());
                } else {
                    send(emitter, msg.showingTailOf() + latest.getFileName());
                    for (String line : tailLines(latest, TAIL_LINES)) {
                        send(emitter, line);
                    }
                    send(emitter, msg.end());
                }
                emitter.send(SseEmitter.event().name(ManagedProcess.END_EVENT).data(""));
                emitter.complete();
            } catch (Exception e) {
                try { emitter.completeWithError(e); } catch (Exception ignored) {}
            }
        }, "pm-log-tail-" + ownerId);
        t.setDaemon(true);
        t.start();
    }

    /**
     * The last {@code n} lines of a UTF-8 file, read backwards from the end so a large log is
     * never loaded whole. A trailing newline does not count as an empty last line.
     */
    static List<String> tailLines(Path file, int n) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            long end = raf.length();
            if (end > 0) {
                raf.seek(end - 1);
                if (raf.read() == '\n') {
                    end--;
                    if (end > 0) {
                        raf.seek(end - 1);
                        if (raf.read() == '\r') end--;
                    }
                }
            }
            long start = end;
            int newlines = 0;
            byte[] block = new byte[8192];
            scan:
            while (start > 0) {
                int len = (int) Math.min(block.length, start);
                raf.seek(start - len);
                raf.readFully(block, 0, len);
                for (int i = len - 1; i >= 0; i--) {
                    if (block[i] == '\n' && ++newlines == n) {
                        start = start - len + i + 1;
                        break scan;
                    }
                }
                start -= len;
            }
            byte[] bytes = new byte[(int) (end - start)];
            raf.seek(start);
            raf.readFully(bytes);
            if (bytes.length == 0) return List.of();
            return List.of(new String(bytes, StandardCharsets.UTF_8).split("\r?\n", -1));
        }
    }

    private static void send(SseEmitter emitter, String line) throws IOException {
        emitter.send(SseEmitter.event().name("log").data(line));
    }

    private Stream<Path> files(String ownerId) {
        if (!Files.isDirectory(dir)) return Stream.empty();
        String prefix = ownerId + "-";
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(Files::isRegularFile)
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.startsWith(prefix) && n.endsWith(".log");
                    })
                    .toList()
                    .stream();
        } catch (IOException e) {
            return Stream.empty();
        }
    }

    private static LogFileEntry toEntry(Path p) {
        try {
            return new LogFileEntry(p.getFileName().toString(), Files.size(p),
                    Files.getLastModifiedTime(p).toInstant());
        } catch (IOException e) {
            return null;
        }
    }
}

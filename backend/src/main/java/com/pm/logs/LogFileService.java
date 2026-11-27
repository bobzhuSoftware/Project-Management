package com.pm.logs;

import com.pm.project.ProjectService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Archived log files of managed processes ({@code <ownerId>-<date>.log} in {@code pm.logs.dir}),
 * where the owner is a launch or a script command. Shared by the launch and command log endpoints.
 */
@Service
public class LogFileService {

    private static final int TAIL_LINES = 500;

    public record LogFileEntry(String filename, long size, Instant modifiedAt) {}

    /** Wording of the archived-tail stream, which differs between launches and commands. */
    public record TailMessages(String noLogs, String showingTailOf, String end) {}

    private final Path dir;

    public LogFileService(@Value("${pm.logs.dir}") String logsDir) {
        this.dir = Paths.get(logsDir);
    }

    /** Archived files of the owner, newest first. */
    public List<LogFileEntry> history(String ownerId) {
        return files(ownerId)
                .map(LogFileService::toEntry)
                .filter(Objects::nonNull)
                .sorted(Comparator.comparing(LogFileEntry::modifiedAt).reversed())
                .toList();
    }

    public Optional<Path> latest(String ownerId) {
        return files(ownerId).max(Comparator.comparing(LogFileService::modifiedTime));
    }

    /**
     * Contents of one archived file. The name must belong to the owner and may not leave the
     * logs directory.
     */
    public String read(String ownerId, String filename) throws IOException {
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
        return Files.readString(file);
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
                    List<String> all = Files.readAllLines(latest, StandardCharsets.UTF_8);
                    for (int i = Math.max(0, all.size() - TAIL_LINES); i < all.size(); i++) {
                        send(emitter, all.get(i));
                    }
                    send(emitter, msg.end());
                }
                emitter.complete();
            } catch (Exception e) {
                try { emitter.completeWithError(e); } catch (Exception ignored) {}
            }
        }, "pm-log-tail-" + ownerId);
        t.setDaemon(true);
        t.start();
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

    private static FileTime modifiedTime(Path p) {
        try {
            return Files.getLastModifiedTime(p);
        } catch (IOException e) {
            return FileTime.fromMillis(0);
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

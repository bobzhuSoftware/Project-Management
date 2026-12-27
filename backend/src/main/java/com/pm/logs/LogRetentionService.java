package com.pm.logs;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;

/**
 * Deletes archived managed-process logs ({@code <id>-<start-time>.log}, {@code tunnel-*.log}) older than
 * {@code pm.logs.retention-days}. Only top-level files are touched, so PM's own rolling log under
 * {@code logs/backend/} (managed by logback) is left alone. This also reclaims the logs of deleted
 * projects, launches and commands.
 */
@Slf4j
@Component
public class LogRetentionService {

    @Value("${pm.logs.dir}")
    private String logsDir;

    @Value("${pm.logs.retention-days:14}")
    private int retentionDays;

    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(cron = "0 30 3 * * *")
    public void purgeExpired() {
        if (retentionDays <= 0) return;
        int deleted = purge(Paths.get(logsDir), Duration.ofDays(retentionDays), Instant.now());
        if (deleted > 0) {
            log.info("Log retention: deleted {} log file(s) older than {} day(s)", deleted, retentionDays);
        }
    }

    /** Deletes top-level {@code *.log} files in {@code dir} last modified before {@code now - maxAge}. */
    static int purge(Path dir, Duration maxAge, Instant now) {
        if (!Files.isDirectory(dir)) return 0;
        Instant cutoff = now.minus(maxAge);
        List<Path> expired;
        try (Stream<Path> s = Files.list(dir)) {
            expired = s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".log"))
                    .filter(p -> isOlderThan(p, cutoff))
                    .toList();
        } catch (IOException e) {
            log.warn("Log retention: cannot list {}: {}", dir, e.getMessage());
            return 0;
        }
        int deleted = 0;
        for (Path p : expired) {
            try {
                Files.deleteIfExists(p);
                deleted++;
            } catch (IOException e) {
                // Typically a file still held open by a running process; retried on the next run.
                log.debug("Log retention: cannot delete {}: {}", p, e.getMessage());
            }
        }
        return deleted;
    }

    private static boolean isOlderThan(Path p, Instant cutoff) {
        try {
            return Files.getLastModifiedTime(p).toInstant().isBefore(cutoff);
        } catch (IOException e) {
            return false;
        }
    }
}

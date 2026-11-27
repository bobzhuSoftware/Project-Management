package com.pm.logs;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class LogRetentionServiceTest {

    @TempDir
    Path dir;

    private Path file(String rel, Instant modified) throws IOException {
        Path p = dir.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, "x");
        Files.setLastModifiedTime(p, FileTime.from(modified));
        return p;
    }

    @Test
    void deletesOnlyExpiredTopLevelLogFiles() throws IOException {
        Instant now = Instant.parse("2026-11-27T12:00:00Z");
        Instant old = now.minus(Duration.ofDays(30));
        Path expired = file("abc-2026-10-28.log", old);
        Path expiredTunnel = file("tunnel-abc-2026-10-28.log", old);
        Path recent = file("abc-2026-11-27.log", now.minus(Duration.ofDays(1)));
        Path notALog = file("notes.txt", old);
        Path backendLog = file("backend/pm-backend.2026-10-28.0.log", old);

        int deleted = LogRetentionService.purge(dir, Duration.ofDays(14), now);

        assertThat(deleted).isEqualTo(2);
        assertThat(expired).doesNotExist();
        assertThat(expiredTunnel).doesNotExist();
        assertThat(recent).exists();
        assertThat(notALog).exists();
        assertThat(backendLog).exists();
    }

    @Test
    void missingDirectoryIsANoOp() {
        assertThat(LogRetentionService.purge(dir.resolve("missing"), Duration.ofDays(14), Instant.now())).isZero();
    }
}

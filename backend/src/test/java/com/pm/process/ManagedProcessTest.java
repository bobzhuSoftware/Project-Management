package com.pm.process;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class ManagedProcessTest {

    @TempDir
    Path logDir;

    @Test
    void splitsOutputIntoLinesAcrossReadChunksAndArchivesThem() throws Exception {
        // One line far longer than the 8 KB read chunk, between two short ones.
        Process p = new ProcessBuilder("cmd.exe", "/c",
                "echo first& powershell -NoProfile -Command \"Write-Output ('x' * 20000)\"& echo last")
                .redirectErrorStream(true)
                .start();
        ManagedProcess mp = new ManagedProcess("abc", p, new RingBuffer(100), logDir);
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();

        List<String> lines = awaitExitLine(mp);
        assertThat(lines).containsExactly("first", "x".repeat(20000), "last", "[pm] process exited with code 0");

        try (var files = Files.list(logDir)) {
            Path archived = files.findFirst().orElseThrow();
            assertThat(archived.getFileName().toString()).startsWith("abc-").endsWith(".log");
            List<String> fileLines = Files.readAllLines(archived);
            assertThat(fileLines).hasSize(4);
            assertThat(fileLines.get(1)).endsWith(" " + "x".repeat(20000));
            assertThat(fileLines.get(3)).endsWith(" [pm] process exited with code 0");
        }
    }

    private static List<String> awaitExitLine(ManagedProcess mp) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            List<String> lines = mp.getLogs().snapshot();
            if (!lines.isEmpty() && lines.get(lines.size() - 1).startsWith("[pm] process exited")) return lines;
            Thread.sleep(50);
        }
        return mp.getLogs().snapshot();
    }
}

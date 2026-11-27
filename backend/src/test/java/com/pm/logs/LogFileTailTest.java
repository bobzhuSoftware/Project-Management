package com.pm.logs;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class LogFileTailTest {

    @TempDir
    Path dir;

    private Path write(String content) throws IOException {
        Path p = dir.resolve("x.log");
        Files.writeString(p, content, StandardCharsets.UTF_8);
        return p;
    }

    @Test
    void returnsLastLinesForLfAndCrlfWithOrWithoutTrailingNewline() throws IOException {
        assertThat(LogFileService.tailLines(write("a\nb\nc\n"), 2)).containsExactly("b", "c");
        assertThat(LogFileService.tailLines(write("a\r\nb\r\nc\r\n"), 2)).containsExactly("b", "c");
        assertThat(LogFileService.tailLines(write("a\nb\nc"), 2)).containsExactly("b", "c");
        assertThat(LogFileService.tailLines(write("a\nb"), 10)).containsExactly("a", "b");
        assertThat(LogFileService.tailLines(write(""), 5)).isEmpty();
    }

    @Test
    void readsAcrossBlockBoundariesWithMultiByteText() throws IOException {
        String content = IntStream.range(0, 5000)
                .mapToObj(i -> "行 " + i + " " + "x".repeat(i % 50))
                .collect(Collectors.joining("\r\n", "", "\r\n"));

        List<String> tail = LogFileService.tailLines(write(content), 3);

        assertThat(tail).containsExactly(
                "行 4997 " + "x".repeat(47),
                "行 4998 " + "x".repeat(48),
                "行 4999 " + "x".repeat(49));
    }
}

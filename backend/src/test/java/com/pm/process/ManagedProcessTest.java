package com.pm.process;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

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

    @Test
    void eachRunWritesItsOwnLogFile() throws Exception {
        for (String word : List.of("one", "two")) {
            Process p = new ProcessBuilder("cmd.exe", "/c", "echo " + word).redirectErrorStream(true).start();
            ManagedProcess mp = new ManagedProcess("abc", p, new RingBuffer(100), logDir);
            assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
            awaitExitLine(mp);
            assertThat(Files.readAllLines(mp.getLogFile())).hasSize(2).first().asString().endsWith(" " + word);
            Thread.sleep(5);
        }
        try (var files = Files.list(logDir)) {
            assertThat(files.toList()).hasSize(2);
        }
    }

    @Test
    void subscriberAfterExitGetsTheBufferThenAnEndEvent() throws Exception {
        Process p = new ProcessBuilder("cmd.exe", "/c", "echo hi").redirectErrorStream(true).start();
        ManagedProcess mp = new ManagedProcess("abc", p, new RingBuffer(100), logDir);
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        awaitExitLine(mp);
        Thread.sleep(200); // let the pump thread finish ending its (empty) subscriber list

        RecordingEmitter emitter = new RecordingEmitter();
        mp.subscribe(emitter);

        assertThat(emitter.events).containsExactly(
                "log:hi", "log:[pm] process exited with code 0", ManagedProcess.END_EVENT + ":");
        assertThat(emitter.completed).isTrue();
    }

    /** Captures "name:data" of each sent event instead of writing to a response. */
    private static class RecordingEmitter extends SseEmitter {
        final List<String> events = new ArrayList<>();
        boolean completed;

        @Override
        public void send(SseEventBuilder builder) {
            String raw = builder.build().stream().map(d -> String.valueOf(d.getData())).collect(Collectors.joining());
            String name = raw.replaceAll("(?s).*event:([^\\n]*)\\n.*", "$1");
            String data = raw.replaceAll("(?s).*data:([^\\n]*)\\n.*", "$1");
            events.add(name + ":" + data);
        }

        @Override
        public void complete() {
            completed = true;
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

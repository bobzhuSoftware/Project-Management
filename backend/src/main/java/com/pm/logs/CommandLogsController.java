package com.pm.logs;

import com.pm.process.ManagedProcess;
import com.pm.process.ProcessSupervisor;
import com.pm.project.ProjectService;
import com.pm.project.ProjectCommandRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

/** Live and archived logs of script-type project commands (keyed by command id). */
@RestController
@RequestMapping("/api/commands/{id}/logs")
@RequiredArgsConstructor
public class CommandLogsController {

    private static final MediaType UTF8_TEXT = new MediaType("text", "plain", StandardCharsets.UTF_8);
    private static final String NO_LOGS = "[pm] no running script and no archived logs for ";
    private static final String SHOWING_TAIL_OF = "[pm] script not running — showing tail of ";
    private static final String END_OF_TAIL = "[pm] (end of archived log — run the command again to resume live streaming)";

    private final ProjectCommandRepository repo;
    private final ProcessSupervisor supervisor;
    private final LogFileService logFiles;

    @GetMapping
    public List<String> tail(@PathVariable String id, @RequestParam(defaultValue = "500") int tail) {
        ManagedProcess mp = supervisor.getLive(id).orElse(null);
        return mp == null ? Collections.emptyList() : mp.getLogs().tail(tail);
    }

    /** Live output when the process runs, otherwise the tail of its newest archived file. */
    @GetMapping(path = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@PathVariable String id) {
        String name = requireName(id);
        SseEmitter emitter = new SseEmitter(0L); // no timeout
        ManagedProcess mp = supervisor.getLive(id).orElse(null);
        if (mp != null) {
            mp.subscribe(emitter);
        } else {
            logFiles.streamLatestTail(emitter, id, new LogFileService.TailMessages(NO_LOGS + name, SHOWING_TAIL_OF, END_OF_TAIL));
        }
        return emitter;
    }

    /** The newest archived file, complete (not limited to the live buffer). */
    @GetMapping("/download")
    public ResponseEntity<Resource> downloadLatest(@PathVariable String id) {
        requireName(id);
        Path latest = logFiles.latest(id).orElse(null);
        if (latest == null) return ResponseEntity.notFound().build();
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(UTF8_TEXT);
        headers.setContentDispositionFormData("attachment", latest.getFileName().toString());
        return new ResponseEntity<>(new FileSystemResource(latest), headers, 200);
    }

    @GetMapping("/history")
    public List<LogFileService.LogFileEntry> history(@PathVariable String id) {
        requireName(id);
        return logFiles.history(id);
    }

    /** One archived file, streamed from disk (inline, or as an attachment with {@code download=true}). */
    @GetMapping("/history/{filename}")
    public ResponseEntity<Resource> historyFile(@PathVariable String id,
                                                @PathVariable String filename,
                                                @RequestParam(defaultValue = "false") boolean download) {
        requireName(id);
        Path file = logFiles.resolve(id, filename);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(UTF8_TEXT);
        if (download) {
            headers.setContentDispositionFormData("attachment", filename);
        }
        return new ResponseEntity<>(new FileSystemResource(file), headers, 200);
    }

    private String requireName(String id) {
        return repo.findById(id)
                .orElseThrow(() -> new ProjectService.NotFoundException("Command not found: " + id))
                .getName();
    }
}
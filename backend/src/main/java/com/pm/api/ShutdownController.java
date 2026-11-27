package com.pm.api;

import com.pm.process.ProcessSupervisor;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/_internal")
@RequiredArgsConstructor
public class ShutdownController {

    private final ApplicationContext ctx;
    private final ProcessSupervisor supervisor;

    /** Stops PM: kills the managed children (when pm.shutdown.kill-children is on), then a clean Spring shutdown. */
    @PostMapping("/shutdown")
    public ResponseEntity<Map<String, Object>> shutdown() {
        // Reply first, then exit on a background thread.
        new Thread(() -> {
            try { Thread.sleep(200); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            supervisor.shutdownChildren();
            int code = SpringApplication.exit(ctx, () -> 0);
            System.exit(code);
        }, "pm-shutdown").start();
        return ResponseEntity.ok(Map.of("status", "shutting-down"));
    }
}

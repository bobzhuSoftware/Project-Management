package com.pm.git;

import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/projects/{id}/git")
@RequiredArgsConstructor
public class GitController {

    private final GitService gitService;
    private final GitStatusService statuses;
    private final GitDiffService diffs;

    @GetMapping("/status")
    public GitStatusDto status(@PathVariable String id,
                               @RequestParam(name = "refresh", defaultValue = "false") boolean refresh,
                               @RequestParam(name = "checkRemote", defaultValue = "false") boolean checkRemote) {
        return statuses.status(id, refresh, checkRemote);
    }

    @GetMapping("/diff")
    public GitDiffDto diff(@PathVariable String id,
                           @RequestParam String path,
                           @RequestParam(name = "staged", defaultValue = "false") boolean staged) {
        return diffs.diff(id, path, staged);
    }

    @GetMapping("/incoming")
    public java.util.List<GitFileChange> incoming(@PathVariable String id) {
        return diffs.incoming(id);
    }

    @GetMapping("/incoming-diff")
    public GitDiffDto incomingDiff(@PathVariable String id, @RequestParam String path) {
        return diffs.incomingDiff(id, path);
    }

    @PostMapping("/sync")
    public GitSyncResultDto sync(@PathVariable String id, @RequestBody(required = false) SyncRequest body) {
        String message = body != null ? body.message : null;
        java.util.List<String> paths = body != null ? body.paths : null;
        return gitService.sync(id, message, paths);
    }

    @PostMapping("/pull")
    public GitSyncResultDto pull(@PathVariable String id,
                                 @RequestParam(name = "force", defaultValue = "false") boolean force) {
        return gitService.pull(id, force);
    }

    public static class SyncRequest {
        @Size(max = 500)
        public String message;
        /** Optional subset of paths to include. Null/empty = commit all changes. */
        public java.util.List<String> paths;
    }
}

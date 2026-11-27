package com.pm.git;

import com.pm.project.Project;
import com.pm.project.ProjectRepository;
import com.pm.project.ProjectService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import static com.pm.git.GitCli.*;

/** Per-file diffs of local changes and of what a pull would bring in, via the git CLI. */
@Slf4j
@Service
@RequiredArgsConstructor
public class GitDiffService {

    private final ProjectRepository projectRepo;

    /**
     * Returns the unified diff for a single changed file. {@code staged} selects
     * the index diff (git diff --cached) versus the working-tree diff (git diff).
     * Untracked files are rendered as an all-added diff via {@code --no-index}.
     */
    public GitDiffDto diff(String projectId, String path, boolean staged) {
        Project p = projectRepo.findById(projectId)
                .orElseThrow(() -> new ProjectService.NotFoundException("Project not found: " + projectId));

        File root = new File(p.getRootDirectory());
        if (!root.isDirectory() || !isGitRepo(root)) {
            throw new IllegalArgumentException("Not a git repository: " + p.getRootDirectory());
        }

        String rel = sanitizeRelPath(path);

        try {
            String out;
            if (isUntracked(root, rel)) {
                // git diff does not show untracked files; compare against the null device.
                out = runGitCapture(root, "diff", "--no-index", "--", nullDevice(), rel);
            } else if (staged) {
                out = runGitCapture(root, "diff", "--cached", "--", rel);
            } else {
                out = runGitCapture(root, "diff", "--", rel);
            }
            boolean truncated = out.length() >= DIFF_MAX_BYTES;
            boolean binary = out.contains("Binary files") || out.contains("GIT binary patch");
            return new GitDiffDto(rel, staged, binary, truncated, out);
        } catch (GitCommandException e) {
            throw new IllegalStateException("Failed to compute diff: " + e.getMessage());
        }
    }

    /**
     * Lists the files a pull would bring in — the diff between local HEAD and the
     * upstream tracking ref ({@code HEAD..@{u}}). Fetches first so the list
     * reflects the current remote; if the fetch fails (offline) the last-known
     * upstream ref is used instead. {@code staged} is always false on the
     * returned entries — these are incoming (not local) changes.
     */
    public List<GitFileChange> incoming(String projectId) {
        Project p = projectRepo.findById(projectId)
                .orElseThrow(() -> new ProjectService.NotFoundException("Project not found: " + projectId));

        File root = new File(p.getRootDirectory());
        if (!root.isDirectory() || !isGitRepo(root)) {
            throw new IllegalArgumentException("Not a git repository: " + p.getRootDirectory());
        }

        try {
            try {
                fetchQuietly(root);
            } catch (GitCommandException fetchErr) {
                log.debug("incoming(): fetch failed for {}: {}", p.getName(), fetchErr.getMessage());
            }
            String out = runGitCapture(root, "diff", "--name-status", "HEAD..@{u}");
            return parseNameStatus(out);
        } catch (GitCommandException e) {
            throw new IllegalStateException("Failed to list incoming changes: " + e.getMessage());
        }
    }

    /**
     * Returns the unified diff of a single incoming file — what a pull would
     * change for {@code path}, computed as {@code git diff HEAD..@{u} -- path}.
     */
    public GitDiffDto incomingDiff(String projectId, String path) {
        Project p = projectRepo.findById(projectId)
                .orElseThrow(() -> new ProjectService.NotFoundException("Project not found: " + projectId));

        File root = new File(p.getRootDirectory());
        if (!root.isDirectory() || !isGitRepo(root)) {
            throw new IllegalArgumentException("Not a git repository: " + p.getRootDirectory());
        }

        String rel = sanitizeRelPath(path);
        try {
            String out = runGitCapture(root, "diff", "HEAD..@{u}", "--", rel);
            boolean truncated = out.length() >= DIFF_MAX_BYTES;
            boolean binary = out.contains("Binary files") || out.contains("GIT binary patch");
            return new GitDiffDto(rel, false, binary, truncated, out);
        } catch (GitCommandException e) {
            throw new IllegalStateException("Failed to compute incoming diff: " + e.getMessage());
        }
    }

    /**
     * Parses {@code git diff --name-status} output into file-change entries.
     * Rename/copy lines carry the destination path in the third column.
     */
    static List<GitFileChange> parseNameStatus(String out) {
        List<GitFileChange> files = new ArrayList<>();
        for (String raw : out.split("\\R")) {
            String line = raw.strip();
            if (line.isEmpty()) {
                continue;
            }
            String[] parts = line.split("\\t");
            if (parts.length < 2) {
                continue;
            }
            char code = parts[0].charAt(0);
            String type = switch (code) {
                case 'A' -> "ADDED";
                case 'D' -> "DELETED";
                case 'R' -> "RENAMED";
                case 'C' -> "ADDED";
                default  -> "MODIFIED";
            };
            String filePath = ((code == 'R' || code == 'C') && parts.length >= 3) ? parts[2] : parts[1];
            files.add(new GitFileChange(filePath, type, false));
        }
        return files;
    }

    private boolean isUntracked(File root, String rel) {
        try {
            String out = runGitCapture(root, "status", "--porcelain", "--", rel);
            return out.startsWith("??");
        } catch (GitCommandException e) {
            return false;
        }
    }
}

package com.pm.git;

import com.pm.project.Project;
import com.pm.project.ProjectRepository;
import com.pm.project.ProjectService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static com.pm.git.GitCli.*;

/**
 * Sync (add / commit / push) and fast-forward pull via the system {@code git} CLI, so the user's
 * existing credential helper / SSH key is reused.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GitService {

    private final ProjectRepository projectRepo;
    private final GitStatusService statuses;

    /**
     * Commits and pushes local changes. When {@code paths} is null or empty the
     * whole working tree is committed ({@code git add -A}); otherwise only the
     * given paths are staged and committed ({@code git add -A -- paths} then
     * {@code git commit -- paths}), so any other changes — even ones already
     * staged — are left out of this commit.
     */
    public GitSyncResultDto sync(String projectId, String commitMessage, List<String> paths) {
        Project p = projectRepo.findById(projectId)
                .orElseThrow(() -> new ProjectService.NotFoundException("Project not found: " + projectId));

        String message = sanitizeMessage(commitMessage);
        File root = new File(p.getRootDirectory());
        if (!root.isDirectory()) {
            throw new IllegalArgumentException("Root directory does not exist: " + p.getRootDirectory());
        }
        if (!isGitRepo(root)) {
            throw new IllegalArgumentException("Not a git repository: " + p.getRootDirectory());
        }

        List<String> steps = new ArrayList<>();

        // 1. Check whether there is anything to commit
        GitStatusDto preStatus = statuses.computeStatus(p, false);
        boolean hasChanges = (preStatus.staged + preStatus.modified + preStatus.untracked + preStatus.conflicting) > 0;

        if (preStatus.conflicting > 0) {
            return GitSyncResultDto.fail(
                    "Repository has unresolved merge conflicts. Resolve them manually before syncing.",
                    steps, preStatus);
        }

        // Restrict the commit to the selected subset when the caller asked for it.
        boolean partial = paths != null && !paths.isEmpty();
        List<String> selected = partial ? normalizeSelectedPaths(paths, preStatus) : List.of();
        if (partial && selected.isEmpty()) {
            return GitSyncResultDto.fail(
                    "None of the selected files have changes to commit.", steps, preStatus);
        }

        try {
            if (hasChanges) {
                stageAndCommit(root, steps, message, partial ? selected : null);
            } else {
                steps.add("No local changes to commit.");
            }

            // 2. Refresh remote info, then check whether we are behind
            try {
                runGit(root, steps, GIT_FETCH_TIMEOUT_SECONDS, true, "fetch", "--prune");
            } catch (GitCommandException fetchErr) {
                steps.add("[warn] fetch failed: " + fetchErr.getMessage());
            }

            GitStatusDto midStatus = statuses.computeStatus(p, false);
            statuses.remember(projectId, midStatus);

            if (midStatus.behind > 0) {
                return GitSyncResultDto.fail(
                        "Remote has " + midStatus.behind + " new commit(s). Pull/merge manually before pushing.",
                        steps, midStatus);
            }

            if (midStatus.ahead > 0 || hasChanges) {
                if (!p.isPushEnabled()) {
                    steps.add("[blocked] Push is disabled for this project.");
                    GitStatusDto blockedStatus = statuses.computeStatus(p, false);
                    statuses.remember(projectId, blockedStatus);
                    return GitSyncResultDto.fail(
                            "Push is disabled for this project. Local changes were committed but not pushed. "
                                    + "Re-enable push to sync to remote.",
                            steps, blockedStatus);
                }
                runGit(root, steps, "push");
            } else {
                steps.add("Already up to date with remote — nothing to push.");
            }

            GitStatusDto postStatus = statuses.computeStatus(p, false);
            statuses.remember(projectId, postStatus);
            return GitSyncResultDto.ok(steps, postStatus);

        } catch (GitCommandException e) {
            GitStatusDto curr = statuses.computeStatus(p, false);
            statuses.remember(projectId, curr);
            return GitSyncResultDto.fail(e.getMessage(), steps, curr);
        }
    }

    /**
     * Fast-forwards the current branch to its upstream. When {@code force} is
     * true and the pull is blocked only because uncommitted local changes would
     * be overwritten, the exact blocking files are discarded (restored to HEAD)
     * and the fast-forward is retried, so the remote version wins for those
     * files while every other local change is left untouched. Local commits are
     * never discarded (this never runs {@code reset --hard}).
     */
    public GitSyncResultDto pull(String projectId, boolean force) {
        Project p = projectRepo.findById(projectId)
                .orElseThrow(() -> new ProjectService.NotFoundException("Project not found: " + projectId));

        File root = new File(p.getRootDirectory());
        if (!root.isDirectory()) {
            throw new IllegalArgumentException("Root directory does not exist: " + p.getRootDirectory());
        }
        if (!isGitRepo(root)) {
            throw new IllegalArgumentException("Not a git repository: " + p.getRootDirectory());
        }

        List<String> steps = new ArrayList<>();
        try {
            GitStatusDto pre = statuses.computeStatus(p, false);
            if (pre.conflicting > 0) {
                return GitSyncResultDto.fail(GitSyncResultDto.Reason.CONFLICTS,
                        "Repository has unresolved merge conflicts. Resolve them manually first.", steps, pre);
            }
            if (!pre.hasUpstream) {
                return GitSyncResultDto.fail(GitSyncResultDto.Reason.NO_UPSTREAM,
                        "Branch has no upstream to pull from.", steps, pre);
            }

            runGit(root, steps, GIT_FETCH_TIMEOUT_SECONDS, true, "fetch", "--prune");
            try {
                runGit(root, steps, "merge", "--ff-only", "@{u}");
            } catch (GitCommandException mergeErr) {
                if (!force || !discardBlockingFiles(root, steps, mergeErr)) {
                    throw mergeErr;
                }
                runGit(root, steps, "merge", "--ff-only", "@{u}");
            }

            GitStatusDto post = statuses.computeStatus(p, false);
            statuses.remember(projectId, post);
            return GitSyncResultDto.ok(steps, post);
        } catch (GitCommandException e) {
            GitStatusDto curr = statuses.computeStatus(p, false);
            statuses.remember(projectId, curr);
            String msg = e.getMessage();
            GitSyncResultDto.Reason reason = null;
            if (msg != null && msg.contains("Not possible to fast-forward")) {
                reason = GitSyncResultDto.Reason.DIVERGED;
                msg = "Local and remote branches have diverged \u2014 fast-forward pull not possible. "
                        + "Commit or stash your local commits and merge/rebase manually.";
            } else if (e.fullOutput != null && e.fullOutput.contains("would be overwritten by merge")) {
                reason = GitSyncResultDto.Reason.OVERWRITE_BLOCKED;
                List<String> blocked = parseOverwrittenFiles(e.fullOutput);
                if (!blocked.isEmpty()) {
                    StringBuilder sb = new StringBuilder(
                            "Pull blocked \u2014 your uncommitted local changes to these file(s) "
                                    + "would be overwritten:\n");
                    for (String f : blocked) {
                        sb.append("  \u2022 ").append(f).append('\n');
                    }
                    sb.append("\nCommit, stash, or discard these changes, then pull again \u2014 "
                            + "or use Force pull to overwrite them with the remote version.");
                    msg = sb.toString();
                }
            }
            return GitSyncResultDto.fail(reason, msg, steps, curr);
        }
    }

    /**
     * If {@code mergeErr} is the "local changes would be overwritten" failure,
     * discards the exact blocking files (restores them to HEAD so the merge can
     * fast-forward) and returns {@code true}. Returns {@code false} for any
     * other failure so the caller can rethrow it unchanged.
     */
    private boolean discardBlockingFiles(File root, List<String> steps, GitCommandException mergeErr)
            throws GitCommandException {
        if (mergeErr.fullOutput == null || !mergeErr.fullOutput.contains("would be overwritten by merge")) {
            return false;
        }
        List<String> blocked = parseOverwrittenFiles(mergeErr.fullOutput);
        if (blocked.isEmpty()) {
            return false;
        }
        List<String> args = new ArrayList<>(List.of("checkout", "HEAD", "--"));
        args.addAll(blocked);
        runGit(root, steps, args.toArray(new String[0]));
        return true;
    }

    /**
     * Extracts the exact file list git reports in its "Your local changes to the
     * following files would be overwritten by merge:" error. Only the lines
     * between that header and git's trailer ("Please commit..." / "Aborting")
     * are the blocking files; everything else is ignored.
     */
    static List<String> parseOverwrittenFiles(String output) {
        List<String> files = new ArrayList<>();
        boolean collecting = false;
        for (String raw : output.split("\\R")) {
            String line = raw.strip();
            if (line.endsWith("would be overwritten by merge:")) {
                collecting = true;
                continue;
            }
            if (!collecting) {
                continue;
            }
            if (line.isEmpty() || line.startsWith("Please commit") || line.startsWith("Aborting")) {
                break;
            }
            files.add(line);
        }
        return files;
    }

    private String sanitizeMessage(String raw) {
        if (raw == null) raw = "";
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            trimmed = "chore: sync from Project Management";
        }
        if (trimmed.length() > COMMIT_MESSAGE_MAX) {
            trimmed = trimmed.substring(0, COMMIT_MESSAGE_MAX);
        }
        // Strip control characters except \n and \t to prevent terminal escapes.
        StringBuilder sb = new StringBuilder(trimmed.length());
        for (char c : trimmed.toCharArray()) {
            if (c == '\n' || c == '\t' || c >= 0x20) sb.append(c);
        }
        return sb.toString();
    }

    /**
     * Validates the caller-selected paths and keeps only those that actually
     * have a pending change (so {@code git commit -- path} never fails on a
     * stale pathspec).
     */
    private List<String> normalizeSelectedPaths(List<String> paths, GitStatusDto status) {
        Set<String> changed = new HashSet<>();
        for (GitFileChange f : status.files) {
            changed.add(f.path);
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String raw : paths) {
            String rel = sanitizeRelPath(raw);
            if (changed.contains(rel)) {
                out.add(rel);
            }
        }
        return new ArrayList<>(out);
    }

    /**
     * Stages and commits changes. A null {@code selected} commits the whole
     * working tree; otherwise only the given paths are staged and committed so
     * any other change is left out of this commit.
     */
    private void stageAndCommit(File root, List<String> steps, String message, List<String> selected)
            throws GitCommandException {
        if (selected == null) {
            runGit(root, steps, "add", "-A");
            runGit(root, steps, "commit", "-m", message);
        } else {
            runGit(root, steps, concat(new String[] {"add", "-A", "--"}, selected));
            runGit(root, steps, concat(new String[] {"commit", "-m", message, "--"}, selected));
        }
    }

    private String[] concat(String[] head, List<String> tail) {
        List<String> all = new ArrayList<>(head.length + tail.size());
        Collections.addAll(all, head);
        all.addAll(tail);
        return all.toArray(new String[0]);
    }

}

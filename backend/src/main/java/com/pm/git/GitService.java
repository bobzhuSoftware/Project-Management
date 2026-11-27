package com.pm.git;

import com.pm.project.Project;
import com.pm.project.ProjectRepository;
import com.pm.project.ProjectService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.lib.BranchTrackingStatus;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Reads Git status via JGit; performs sync (add/commit/push) by invoking the
 * system `git` CLI so the user's existing credential helper / SSH key is reused.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GitService {

    private static final Duration STATUS_TTL = Duration.ofSeconds(30);
    private static final int COMMIT_MESSAGE_MAX = 500;
    private static final long GIT_PROCESS_TIMEOUT_SECONDS = 120;
    /** Network status checks (fetch during refresh) must fail fast, not hang. */
    private static final long GIT_FETCH_TIMEOUT_SECONDS = 20;
    private static final int DIFF_MAX_BYTES = 400_000;

    /** Marker line so we only ever touch pre-push hooks we created ourselves. */
    private static final String HOOK_MARKER = "PM-MANAGED-PUSH-HOOK";
    private static final String PRE_PUSH_SCRIPT =
            "#!/bin/sh\n"
            + "# " + HOOK_MARKER + "\n"
            + "echo \"Push is disabled for this project by Project Management.\" >&2\n"
            + "echo \"Re-enable push in the Project Management app to restore.\" >&2\n"
            + "exit 1\n";
    private static final String HOOK_BACKUP_SUFFIX = ".pm-backup";

    private final ProjectRepository projectRepo;

    private final Map<String, CachedStatus> cache = new ConcurrentHashMap<>();

    private record CachedStatus(GitStatusDto status, Instant cachedAt) {}

    /** Commit distances never change for a fixed (project, base, head) triple, so they are cached forever. */
    private static final int COMMIT_COUNT_CACHE_MAX = 500;
    private final Map<String, Integer> commitCountCache = new ConcurrentHashMap<>();

    private record CachedHead(String fingerprint, Optional<HeadInfo> head) {}

    /** readHead results per git directory, reused while the HEAD fingerprint is unchanged. */
    private final Map<Path, CachedHead> headCache = new ConcurrentHashMap<>();

    /**
     * The current HEAD of the project's repository; empty for a non-git directory or a repository
     * without commits. Served from a cache while the repository's HEAD fingerprint is unchanged, so
     * polling the project list doesn't open every repository each time.
     */
    public Optional<HeadInfo> readHead(Project p) {
        File root = new File(p.getRootDirectory());
        if (!root.isDirectory()) return Optional.empty();
        Path gitDir = findGitDir(root.toPath());
        String fingerprint = gitDir != null ? headFingerprint(gitDir) : null;
        if (fingerprint != null) {
            CachedHead cached = headCache.get(gitDir);
            if (cached != null && cached.fingerprint().equals(fingerprint)) return cached.head();
        }
        Optional<HeadInfo> head = readHeadUncached(p, root);
        if (fingerprint != null) headCache.put(gitDir, new CachedHead(fingerprint, head));
        return head;
    }

    /** The nearest {@code .git} directory at or above {@code dir}; null for worktrees/submodules ({@code .git} file) or no repo. */
    private static Path findGitDir(Path dir) {
        for (Path d = dir.toAbsolutePath(); d != null; d = d.getParent()) {
            Path git = d.resolve(Constants.DOT_GIT);
            if (Files.isDirectory(git)) return git;
            if (Files.exists(git)) return null;
        }
        return null;
    }

    /**
     * Changes whenever HEAD moves: HEAD's own text (branch or detached sha), plus the loose ref it
     * points to (whose content is the sha) or, once refs are packed, packed-refs' mtime.
     * Null when it can't be determined, which disables caching for that call.
     */
    static String headFingerprint(Path gitDir) {
        try {
            String head = Files.readString(gitDir.resolve(Constants.HEAD)).trim();
            StringBuilder fp = new StringBuilder(head);
            if (head.startsWith("ref: ")) {
                Path loose = gitDir.resolve(head.substring(5).trim());
                if (Files.isRegularFile(loose)) {
                    fp.append('|').append(Files.readString(loose).trim());
                }
            }
            Path packed = gitDir.resolve(Constants.PACKED_REFS);
            if (Files.exists(packed)) {
                fp.append('|').append(Files.getLastModifiedTime(packed).toMillis()).append(':').append(Files.size(packed));
            }
            return fp.toString();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private Optional<HeadInfo> readHeadUncached(Project p, File root) {
        try (Repository repo = new FileRepositoryBuilder().findGitDir(root).readEnvironment().build()) {
            ObjectId head = repo.resolve(Constants.HEAD);
            if (head == null) return Optional.empty();
            try (RevWalk walk = new RevWalk(repo)) {
                RevCommit commit = walk.parseCommit(head);
                String full = repo.getFullBranch();
                String branch = full != null && full.startsWith(Constants.R_HEADS) ? repo.getBranch() : null;
                String subject = commit.getShortMessage();
                if (subject.length() > COMMIT_MESSAGE_MAX) subject = subject.substring(0, COMMIT_MESSAGE_MAX);
                return Optional.of(new HeadInfo(head.name(), subject, branch));
            }
        } catch (Exception e) {
            log.debug("readHead failed for project {}: {}", p.getName(), e.toString());
            return Optional.empty();
        }
    }

    /**
     * Number of commits in {@code base..head}. Returns -1 when {@code base} is not an ancestor of
     * {@code head} (different branch, rewritten history) or cannot be read.
     */
    public int countCommitsBetween(Project p, String baseSha, String headSha) {
        if (baseSha == null || headSha == null) return -1;
        if (baseSha.equals(headSha)) return 0;
        String key = p.getId() + "|" + baseSha + "|" + headSha;
        Integer cached = commitCountCache.get(key);
        if (cached != null) return cached;

        int result = -1;
        File root = new File(p.getRootDirectory());
        try (Repository repo = new FileRepositoryBuilder().findGitDir(root).readEnvironment().build()) {
            try (RevWalk ancestry = new RevWalk(repo)) {
                RevCommit base = ancestry.parseCommit(ObjectId.fromString(baseSha));
                RevCommit head = ancestry.parseCommit(ObjectId.fromString(headSha));
                if (ancestry.isMergedInto(base, head)) {
                    try (RevWalk walk = new RevWalk(repo)) {
                        walk.markStart(walk.parseCommit(head));
                        walk.markUninteresting(walk.parseCommit(base));
                        int count = 0;
                        for (RevCommit ignored : walk) count++;
                        result = count;
                    }
                }
            }
        } catch (Exception e) {
            log.debug("countCommitsBetween failed for project {}: {}", p.getName(), e.toString());
            return -1;
        }
        if (commitCountCache.size() >= COMMIT_COUNT_CACHE_MAX) commitCountCache.clear();
        commitCountCache.put(key, result);
        return result;
    }

    public GitStatusDto status(String projectId) {
        return status(projectId, false, false);
    }

    public GitStatusDto status(String projectId, boolean forceRefresh) {
        return status(projectId, forceRefresh, false);
    }

    public GitStatusDto status(String projectId, boolean forceRefresh, boolean checkRemote) {
        if (!forceRefresh) {
            CachedStatus cached = cache.get(projectId);
            // When the caller wants a remote-verified status, only reuse a cached
            // entry that was itself remote-verified — otherwise recompute.
            if (cached != null
                    && Duration.between(cached.cachedAt, Instant.now()).compareTo(STATUS_TTL) < 0
                    && (!checkRemote || cached.status.remoteChecked)) {
                return cached.status;
            }
        }
        Project p = projectRepo.findById(projectId)
                .orElseThrow(() -> new ProjectService.NotFoundException("Project not found: " + projectId));
        GitStatusDto dto = computeStatus(p, checkRemote);
        cache.put(projectId, new CachedStatus(dto, Instant.now()));
        return dto;
    }

    public GitSyncResultDto sync(String projectId, String commitMessage) {
        return sync(projectId, commitMessage, null);
    }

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
        GitStatusDto preStatus = computeStatus(p, false);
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

            GitStatusDto midStatus = computeStatus(p, false);
            cache.put(projectId, new CachedStatus(midStatus, Instant.now()));

            if (midStatus.behind > 0) {
                return GitSyncResultDto.fail(
                        "Remote has " + midStatus.behind + " new commit(s). Pull/merge manually before pushing.",
                        steps, midStatus);
            }

            if (midStatus.ahead > 0 || hasChanges) {
                if (!p.isPushEnabled()) {
                    steps.add("[blocked] Push is disabled for this project.");
                    GitStatusDto blockedStatus = computeStatus(p, false);
                    cache.put(projectId, new CachedStatus(blockedStatus, Instant.now()));
                    return GitSyncResultDto.fail(
                            "Push is disabled for this project. Local changes were committed but not pushed. "
                                    + "Re-enable push to sync to remote.",
                            steps, blockedStatus);
                }
                runGit(root, steps, "push");
            } else {
                steps.add("Already up to date with remote — nothing to push.");
            }

            GitStatusDto postStatus = computeStatus(p, false);
            cache.put(projectId, new CachedStatus(postStatus, Instant.now()));
            return GitSyncResultDto.ok(steps, postStatus);

        } catch (GitCommandException e) {
            GitStatusDto curr = computeStatus(p, false);
            cache.put(projectId, new CachedStatus(curr, Instant.now()));
            return GitSyncResultDto.fail(e.getMessage(), steps, curr);
        }
    }

    /**
     * Fast-forwards the current branch to its upstream. Uses {@code merge
     * --ff-only} so it never creates a merge commit or leaves the working tree
     * in a conflicted state; if the branch has diverged the user is told to
     * resolve it manually.
     */
    public GitSyncResultDto pull(String projectId) {
        return pull(projectId, false);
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
            GitStatusDto pre = computeStatus(p, false);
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

            GitStatusDto post = computeStatus(p, false);
            cache.put(projectId, new CachedStatus(post, Instant.now()));
            return GitSyncResultDto.ok(steps, post);
        } catch (GitCommandException e) {
            GitStatusDto curr = computeStatus(p, false);
            cache.put(projectId, new CachedStatus(curr, Instant.now()));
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

    /** Normalises a client-supplied path and rejects traversal / absolute paths. */
    private String sanitizeRelPath(String path) {
        String rel = path == null ? "" : path.replace('\\', '/').trim();
        if (rel.isEmpty() || rel.startsWith("/") || rel.contains("..") || rel.matches("^[A-Za-z]:.*")) {
            throw new IllegalArgumentException("Invalid path: " + path);
        }
        return rel;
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

    /**
     * Enforces the project's push policy at the Git level by writing (or
     * removing) a {@code pre-push} hook. When push is disabled the hook makes
     * every {@code git push} from any client (terminal, IDE, this app) fail
     * fast; enabling push removes the hook and restores any hook the user had
     * before. Only touches hooks we created (identified by {@link #HOOK_MARKER}).
     * No-op when the project directory is not a git repository.
     */
    public void applyPushHook(Project p) {
        File root = new File(p.getRootDirectory());
        if (!root.isDirectory() || !isGitRepo(root)) {
            return;
        }
        try (Repository repo = new FileRepositoryBuilder()
                .findGitDir(root)
                .readEnvironment()
                .build()) {
            File gitDir = repo.getDirectory();
            if (gitDir == null) {
                return;
            }
            File hooksDir = new File(gitDir, "hooks");
            Path hook = new File(hooksDir, "pre-push").toPath();
            Path backup = new File(hooksDir, "pre-push" + HOOK_BACKUP_SUFFIX).toPath();

            if (p.isPushEnabled()) {
                restorePushHook(hook, backup);
            } else {
                installPushBlockHook(hooksDir, hook, backup);
            }
        } catch (IOException | RuntimeException e) {
            log.warn("Failed to apply pre-push hook for project {}: {}", p.getName(), e.toString());
        }
    }

    /** Removes our managed hook and brings back any hook the user had before. */
    private void restorePushHook(Path hook, Path backup) throws IOException {
        if (Files.isRegularFile(hook) && isManagedHook(hook)) {
            Files.deleteIfExists(hook);
        }
        if (!Files.exists(hook) && Files.isRegularFile(backup)) {
            Files.move(backup, hook);
        }
    }

    /** Preserves any pre-existing user hook, then installs the blocking hook. */
    private void installPushBlockHook(File hooksDir, Path hook, Path backup) throws IOException {
        if (!Files.isDirectory(hooksDir.toPath())) {
            Files.createDirectories(hooksDir.toPath());
        }
        if (Files.isRegularFile(hook) && !isManagedHook(hook) && !Files.exists(backup)) {
            Files.move(hook, backup);
        }
        Files.writeString(hook, PRE_PUSH_SCRIPT, StandardCharsets.UTF_8);
        if (!hook.toFile().setExecutable(true, false)) {
            log.debug("Could not mark pre-push hook executable: {}", hook);
        }
    }

    private boolean isManagedHook(Path hook) {
        try {
            return Files.readString(hook, StandardCharsets.UTF_8).contains(HOOK_MARKER);
        } catch (IOException e) {
            return false;
        }
    }

    // --- internals ---

    private boolean isUntracked(File root, String rel) {
        try {
            String out = runGitCapture(root, "status", "--porcelain", "--", rel);
            return out.startsWith("??");
        } catch (GitCommandException e) {
            return false;
        }
    }

    private String nullDevice() {
        return System.getProperty("os.name").toLowerCase().contains("win") ? "NUL" : "/dev/null";
    }

    private GitStatusDto computeStatus(Project p, boolean checkRemote) {
        File root = new File(p.getRootDirectory());
        if (!root.isDirectory()) {
            return GitStatusDto.error("Root directory does not exist: " + p.getRootDirectory());
        }
        if (!isGitRepo(root)) {
            return GitStatusDto.notRepo();
        }

        try (Repository repo = new FileRepositoryBuilder()
                .findGitDir(root)
                .readEnvironment()
                .build();
             Git git = new Git(repo)) {

            GitStatusDto dto = new GitStatusDto();
            dto.repo = true;
            dto.remoteUrl = repo.getConfig().getString("remote", "origin", "url");
            dto.hasRemote = dto.remoteUrl != null;
            dto.checkedAt = Instant.now();

            Status st = git.status().call();
            dto.staged = st.getAdded().size() + st.getChanged().size() + st.getRemoved().size();
            dto.modified = st.getModified().size() + st.getMissing().size();
            dto.untracked = st.getUntracked().size();
            dto.conflicting = st.getConflicting().size();

            st.getAdded().forEach(f      -> dto.files.add(new GitFileChange(f, "ADDED",     true)));
            st.getChanged().forEach(f    -> dto.files.add(new GitFileChange(f, "MODIFIED",  true)));
            st.getRemoved().forEach(f    -> dto.files.add(new GitFileChange(f, "DELETED",   true)));
            st.getModified().forEach(f   -> dto.files.add(new GitFileChange(f, "MODIFIED",  false)));
            st.getMissing().forEach(f    -> dto.files.add(new GitFileChange(f, "DELETED",   false)));
            st.getUntracked().forEach(f  -> dto.files.add(new GitFileChange(f, "UNTRACKED", false)));
            st.getConflicting().forEach(f -> dto.files.add(new GitFileChange(f, "CONFLICT", false)));

            String fullBranch = repo.getFullBranch();
            boolean onBranch = fullBranch != null && fullBranch.startsWith("refs/heads/");
            dto.detached = !onBranch;
            // For a detached HEAD getBranch() returns the commit SHA, which is not a branch name.
            dto.branch = onBranch ? repo.getBranch() : null;
            if (dto.detached) {
                ObjectId head = repo.resolve("HEAD");
                dto.headShort = head != null ? head.abbreviate(7).name() : null;
            }
            dto.defaultBranch = detectDefaultBranch(repo);

            // Verify against the real remote so `behind` reflects reality instead of
            // a stale local tracking ref. Runs `git fetch` which updates the cached
            // remote-tracking ref that BranchTrackingStatus reads below.
            if (checkRemote && onBranch && dto.remoteUrl != null) {
                try {
                    fetchQuietly(root);
                    repo.getRefDatabase().refresh();
                    dto.remoteChecked = true;
                } catch (GitCommandException e) {
                    dto.remoteError = "Could not reach remote (offline or authentication required)";
                    log.debug("git fetch failed for project {}: {}", p.getName(), e.getMessage());
                }
            }

            if (onBranch) {
                dto.remoteBranchExists = repo.exactRef("refs/remotes/origin/" + dto.branch) != null;
                BranchTrackingStatus tracking = BranchTrackingStatus.of(repo, dto.branch);
                if (tracking != null) {
                    dto.hasUpstream = true;
                    dto.upstreamName = Repository.shortenRefName(tracking.getRemoteTrackingBranch());
                    dto.ahead = tracking.getAheadCount();
                    dto.behind = tracking.getBehindCount();
                } else {
                    dto.hasUpstream = false;
                }
            }

            dto.clean = (dto.staged + dto.modified + dto.untracked + dto.conflicting) == 0;
            dto.inSync = dto.clean && dto.ahead == 0 && dto.behind == 0 && dto.hasUpstream;
            return dto;
        } catch (Exception e) {
            log.warn("git status failed for project {}: {}", p.getName(), e.toString());
            return GitStatusDto.error("Failed to read git status: " + e.getMessage());
        }
    }

    /** origin's default branch when known, else main/master if one exists, else null. */
    private String detectDefaultBranch(Repository repo) throws IOException {
        Ref originHead = repo.exactRef("refs/remotes/origin/HEAD");
        if (originHead != null && originHead.isSymbolic()) {
            String target = Repository.shortenRefName(originHead.getTarget().getName());
            return target.startsWith("origin/") ? target.substring("origin/".length()) : target;
        }
        for (String name : new String[] {"main", "master"}) {
            if (repo.exactRef("refs/heads/" + name) != null
                    || repo.exactRef("refs/remotes/origin/" + name) != null) {
                return name;
            }
        }
        return null;
    }

    /** Runs {@code git fetch --prune}, discarding its step output. */
    private void fetchQuietly(File root) throws GitCommandException {
        runGit(root, new ArrayList<>(), GIT_FETCH_TIMEOUT_SECONDS, true, "fetch", "--prune");
    }

    private boolean isGitRepo(File root) {
        try (Repository repo = new FileRepositoryBuilder()
                .findGitDir(root)
                .readEnvironment()
                .build()) {
            return repo.getObjectDatabase().exists();
        } catch (Exception e) {
            return false;
        }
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
        java.util.Set<String> changed = new java.util.HashSet<>();
        for (GitFileChange f : status.files) {
            changed.add(f.path);
        }
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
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
        java.util.Collections.addAll(all, head);
        all.addAll(tail);
        return all.toArray(new String[0]);
    }

    private void runGit(File workDir, List<String> steps, String... args) throws GitCommandException {
        runGit(workDir, steps, GIT_PROCESS_TIMEOUT_SECONDS, false, args);
    }

    /**
     * Runs a git command. When {@code nonInteractive} is true the command is
     * forced to fail fast instead of blocking on any authentication prompt
     * (credential-helper GUI, SSH passphrase, host-key confirmation) — this is
     * what status/refresh fetches need so the UI never hangs.
     */
    private void runGit(File workDir, List<String> steps, long timeoutSeconds, boolean nonInteractive, String... args)
            throws GitCommandException {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        if (nonInteractive) {
            // Keep the credential helper enabled so *cached* credentials are still
            // used silently, but forbid it from popping an interactive GUI/prompt
            // that would block the process indefinitely.
            cmd.add("-c");
            cmd.add("credential.interactive=false");
        }
        for (String a : args) cmd.add(a);
        String pretty = String.join(" ", cmd);
        steps.add("$ " + pretty);

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(workDir);
        pb.redirectErrorStream(true);
        // Force English output so messages are stable for users to read.
        pb.environment().put("LC_ALL", "C");
        pb.environment().put("LANG", "C");
        // Disable interactive prompts; we cannot answer them.
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        // Keep SSH non-interactive so a passphrase / host-key prompt cannot hang us.
        pb.environment().put("GIT_SSH_COMMAND",
                "ssh -o BatchMode=yes -o StrictHostKeyChecking=accept-new -o ConnectTimeout=10");

        Process proc;
        try {
            proc = pb.start();
        } catch (IOException e) {
            throw new GitCommandException("Failed to launch git: " + e.getMessage(), "");
        }

        // Drain stdout on a background thread. Reading inline would block this
        // thread in read() whenever git stalls (e.g. waiting on auth), so the
        // waitFor timeout below could never fire and the request would hang.
        final StringBuilder sink = new StringBuilder();
        Thread reader = new Thread(() -> {
            String o = drain(proc.getInputStream());
            synchronized (sink) { sink.append(o); }
        }, "git-output-reader");
        reader.setDaemon(true);
        reader.start();

        boolean finished;
        try {
            finished = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            proc.destroyForcibly();
            throw new GitCommandException("Interrupted while running: " + pretty, joinReader(reader, sink));
        }
        if (!finished) {
            proc.destroyForcibly();
            throw new GitCommandException(
                    "Timed out after " + timeoutSeconds + "s running: " + pretty, joinReader(reader, sink));
        }
        String output = joinReader(reader, sink);
        if (!output.isBlank()) {
            steps.add(output.stripTrailing());
        }
        if (proc.exitValue() != 0) {
            String summary = firstNonBlankLine(output);
            throw new GitCommandException(pretty + " failed (" + proc.exitValue() + "): " + summary, output);
        }
    }

    /** Waits briefly for the output reader to finish, then returns what it captured. */
    private static String joinReader(Thread reader, StringBuilder sink) {
        try {
            reader.join(2000);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        synchronized (sink) { return sink.toString(); }
    }

    private static String drain(InputStream in) {
        try (in) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            return buf.toString();
        } catch (IOException e) {
            return "";
        }
    }

    private static String firstNonBlankLine(String s) {
        if (s == null) return "";
        for (String line : s.split("\\R")) {
            String t = line.trim();
            if (!t.isEmpty()) return t;
        }
        return "";
    }

    /**
     * Runs git and returns captured stdout/stderr. Unlike {@link #runGit}, exit
     * code 1 is treated as success because {@code git diff} uses it to signal
     * "differences found". Output is capped at {@link #DIFF_MAX_BYTES}.
     */
    private String runGitCapture(File workDir, String... args) throws GitCommandException {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        for (String a : args) cmd.add(a);
        String pretty = String.join(" ", cmd);

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(workDir);
        pb.redirectErrorStream(true);
        pb.environment().put("LC_ALL", "C");
        pb.environment().put("LANG", "C");
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");

        Process proc;
        try {
            proc = pb.start();
        } catch (IOException e) {
            throw new GitCommandException("Failed to launch git: " + e.getMessage(), "");
        }

        String output = drainLimited(proc.getInputStream(), DIFF_MAX_BYTES);
        boolean finished;
        try {
            finished = proc.waitFor(GIT_PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            proc.destroyForcibly();
            throw new GitCommandException("Interrupted while running: " + pretty, output);
        }
        if (!finished) {
            proc.destroyForcibly();
            throw new GitCommandException("Timeout running: " + pretty, output);
        }
        int code = proc.exitValue();
        // git diff / diff --no-index: 0 = no differences, 1 = differences found.
        if (code != 0 && code != 1) {
            throw new GitCommandException(pretty + " failed (" + code + "): " + firstNonBlankLine(output), output);
        }
        return output;
    }

    private static String drainLimited(InputStream in, long maxBytes) {
        try (in) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) > 0 && buf.size() < maxBytes) {
                buf.write(chunk, 0, n);
            }
            return buf.toString();
        } catch (IOException e) {
            return "";
        }
    }

    private static class GitCommandException extends Exception {
        final String fullOutput;
        GitCommandException(String message, String fullOutput) {
            super(message);
            this.fullOutput = fullOutput;
        }
    }
}

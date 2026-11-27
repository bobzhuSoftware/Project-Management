package com.pm.git;

import com.pm.project.Project;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static com.pm.git.GitCli.COMMIT_MESSAGE_MAX;

/** Reads a project's HEAD and commit distances via JGit (no process spawn), for build tracking. */
@Slf4j
@Service
public class GitHeadReader {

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
}

package com.pm.git;

import com.pm.project.Project;
import com.pm.project.ProjectRepository;
import com.pm.project.ProjectService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.lib.BranchTrackingStatus;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static com.pm.git.GitCli.*;

/** Working-tree / upstream status of a project's repository via JGit, cached for a short time. */
@Slf4j
@Service
@RequiredArgsConstructor
public class GitStatusService {

    private final ProjectRepository projectRepo;

    private static final Duration STATUS_TTL = Duration.ofSeconds(30);

    private final Map<String, CachedStatus> cache = new ConcurrentHashMap<>();

    private record CachedStatus(GitStatusDto status, Instant cachedAt) {}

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

    /** Caches a status computed elsewhere (sync / pull) so the next read reuses it. */
    void remember(String projectId, GitStatusDto status) {
        cache.put(projectId, new CachedStatus(status, Instant.now()));
    }

    GitStatusDto computeStatus(Project p, boolean checkRemote) {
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
}

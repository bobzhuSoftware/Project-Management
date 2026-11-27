package com.pm.git;

import com.pm.project.Project;
import com.pm.project.ProjectRepository;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class ReadHeadCacheTest {

    @TempDir
    Path repoDir;

    private final GitService git = new GitService(mock(ProjectRepository.class));

    private RevCommit commit(Git g, String msg) throws Exception {
        Files.writeString(repoDir.resolve("f.txt"), msg);
        g.add().addFilepattern("f.txt").call();
        return g.commit().setMessage(msg).setSign(false).call();
    }

    @Test
    void cachedHeadFollowsCommitsCheckoutsAndPackedRefs() throws Exception {
        Project p = Project.newId();
        p.setName("demo");
        // A sub-folder root: the repository is found by walking up, as for projects like repo/backend.
        Files.createDirectories(repoDir.resolve("backend"));
        p.setRootDirectory(repoDir.resolve("backend").toString());

        try (Git g = Git.init().setDirectory(repoDir.toFile()).setInitialBranch("main").call()) {
            assertThat(git.readHead(p)).isEmpty();

            RevCommit c1 = commit(g, "one");
            assertThat(git.readHead(p)).get().extracting(HeadInfo::sha, HeadInfo::branch)
                    .containsExactly(c1.name(), "main");
            assertThat(git.readHead(p).get().sha()).isEqualTo(c1.name());

            RevCommit c2 = commit(g, "two");
            assertThat(git.readHead(p).get().sha()).isEqualTo(c2.name());

            g.checkout().setCreateBranch(true).setName("feature").call();
            assertThat(git.readHead(p).get().branch()).isEqualTo("feature");

            g.checkout().setName(c1.name()).call();
            assertThat(git.readHead(p).get()).extracting(HeadInfo::sha, HeadInfo::branch)
                    .containsExactly(c1.name(), null);

            g.checkout().setName("main").call();
            g.gc().call(); // packs refs: the loose ref file disappears
            assertThat(git.readHead(p).get().sha()).isEqualTo(c2.name());
            RevCommit c3 = commit(g, "three");
            assertThat(git.readHead(p).get()).extracting(HeadInfo::sha, HeadInfo::subject)
                    .containsExactly(c3.name(), "three");
        }
    }
}

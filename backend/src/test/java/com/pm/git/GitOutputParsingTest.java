package com.pm.git;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class GitOutputParsingTest {

    @Test
    void parsesNameStatusIncludingRenames() {
        List<GitFileChange> files = GitDiffService.parseNameStatus(
                "A\tsrc/New.java\nD\told.txt\r\nM\tREADME.md\nR100\ta/Old.java\ta/Renamed.java\n\nbogus\n");

        assertThat(files).extracting(f -> f.type + " " + f.path).containsExactly(
                "ADDED src/New.java",
                "DELETED old.txt",
                "MODIFIED README.md",
                "RENAMED a/Renamed.java");
    }

    @Test
    void extractsOnlyTheFilesBlockingAMerge() {
        String out = """
                Updating 1a2b3c4..5d6e7f8
                error: Your local changes to the following files would be overwritten by merge:
                \tfrontend/src/App.tsx
                \tbackend/pom.xml
                Please commit your changes or stash them before you merge.
                error: The following untracked working tree files would be overwritten by merge:
                \tdocs/new.md
                Please move or remove them before you merge.
                Aborting
                """;

        GitService.BlockingFiles blocked = GitService.parseBlockingFiles(out);
        assertThat(blocked.modified()).containsExactly("frontend/src/App.tsx", "backend/pom.xml");
        assertThat(blocked.untracked()).containsExactly("docs/new.md");
        assertThat(GitService.parseBlockingFiles("fatal: something else").isEmpty()).isTrue();
    }
}

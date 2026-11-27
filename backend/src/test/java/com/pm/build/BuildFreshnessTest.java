package com.pm.build;

import com.pm.git.GitHeadReader;
import com.pm.git.HeadInfo;
import com.pm.project.Launch;
import com.pm.project.Project;
import com.pm.project.ProjectCommand;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BuildFreshnessTest {

    private static final String HEAD = "a".repeat(40);
    private static final String OLD = "b".repeat(40);

    private final BuildRecordRepository repo = mock(BuildRecordRepository.class);
    private final GitHeadReader git = mock(GitHeadReader.class);
    private final BuildRecordService service = new BuildRecordService(repo, git, mock(PlatformTransactionManager.class));

    private final Project project = Project.newId();
    private final Launch launch = Launch.newId();
    private final ProjectCommand build = ProjectCommand.newId();

    @BeforeEach
    void setUp() {
        build.setBuildForLaunchId(launch.getId());
        when(git.readHead(project)).thenReturn(Optional.of(new HeadInfo(HEAD, "subject", "main")));
        when(repo.findByCommandIdAndLaunchIdAndStatus(anyString(), anyString(), any())).thenReturn(List.of());
        when(repo.findFirstByLaunchIdOrderByStartedAtDesc(anyString())).thenReturn(Optional.empty());
        when(repo.findFirstByCommandIdAndLaunchIdAndStatusOrderByStartedAtDesc(anyString(), anyString(), any()))
                .thenReturn(Optional.empty());
    }

    private void lastSuccessAt(String sha) {
        BuildRecord ok = BuildRecord.builder().id("r1").commitSha(sha).status(BuildStatus.SUCCESS)
                .startedAt(Instant.now()).build();
        when(repo.findFirstByCommandIdAndLaunchIdAndStatusOrderByStartedAtDesc(
                build.getId(), launch.getId(), BuildStatus.SUCCESS)).thenReturn(Optional.of(ok));
    }

    private BuildFreshnessDto judge() {
        Map<String, BuildFreshnessDto> result = service.freshness(project, List.of(launch), List.of(build), id -> false);
        return result.get(launch.getId());
    }

    @Test
    void noSuccessfulBuildIsNoRecord() {
        assertThat(judge().state).isEqualTo(BuildFreshnessDto.NO_RECORD);
    }

    @Test
    void builtAtHeadIsFresh() {
        lastSuccessAt(HEAD);
        assertThat(judge().state).isEqualTo(BuildFreshnessDto.FRESH);
    }

    @Test
    void builtBeforeHeadIsStaleWithCommitsBehind() {
        lastSuccessAt(OLD);
        when(git.countCommitsBetween(eq(project), eq(OLD), eq(HEAD))).thenReturn(3);

        BuildFreshnessDto dto = judge();

        assertThat(dto.state).isEqualTo(BuildFreshnessDto.STALE);
        assertThat(dto.commitsBehind).isEqualTo(3);
        assertThat(dto.builtSha).isEqualTo("bbbbbbb");
    }

    @Test
    void divergedHistoryReportsMinusOne() {
        lastSuccessAt(OLD);
        when(git.countCommitsBetween(eq(project), eq(OLD), eq(HEAD))).thenReturn(-1);
        assertThat(judge().commitsBehind).isEqualTo(-1);
    }

    @Test
    void runningRecordBackedByLiveCommandIsBuilding() {
        BuildRecord running = BuildRecord.builder().id("r2").status(BuildStatus.RUNNING).startedAt(Instant.now()).build();
        when(repo.findByCommandIdAndLaunchIdAndStatus(build.getId(), launch.getId(), BuildStatus.RUNNING))
                .thenReturn(List.of(running));

        Map<String, BuildFreshnessDto> result =
                service.freshness(project, List.of(launch), List.of(build), id -> id.equals(build.getId()));

        assertThat(result.get(launch.getId()).state).isEqualTo(BuildFreshnessDto.BUILDING);
    }

    @Test
    void launchesWithoutBuildCommandsAreSkipped() {
        build.setBuildForLaunchId(null);
        assertThat(service.freshness(project, List.of(launch), List.of(build), id -> false)).isEmpty();
    }
}

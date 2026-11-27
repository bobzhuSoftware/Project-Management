package com.pm.alerts;

import com.pm.build.BuildStatus;
import com.pm.project.Launch;
import com.pm.project.LaunchRepository;
import com.pm.project.Project;
import com.pm.project.ProjectCommand;
import com.pm.project.ProjectRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

/**
 * Publishes {@link ProcessAlert}s for events that happen without the user asking: a launch that
 * stops on its own and a build that fails. Tray mode shows them as system notifications.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AlertService {

    private final LaunchRepository launchRepo;
    private final ProjectRepository projectRepo;
    private final ApplicationEventPublisher events;

    /** A launch ended without a stop request; {@code exitCode} is null when it isn't known (re-attached process). */
    public void launchExited(String launchId, Integer exitCode) {
        try {
            Launch launch = launchRepo.findById(launchId).orElse(null);
            if (launch == null) return;
            String project = projectRepo.findById(launch.getProjectId()).map(Project::getName).orElse("?");
            boolean failed = exitCode == null || exitCode != 0;
            publish(new ProcessAlert(
                    project + " / " + launch.getName() + (failed ? " stopped unexpectedly" : " finished"),
                    exitCode == null ? "The process is no longer running." : "It exited with code " + exitCode + ".",
                    failed));
        } catch (RuntimeException e) {
            log.debug("Could not raise exit alert for launch {}: {}", launchId, e.toString());
        }
    }

    /** Only failures are alerted; successes and user-cancelled builds stay quiet. */
    public void buildFinished(Project project, ProjectCommand command, BuildStatus status, Integer exitCode) {
        String what = switch (status) {
            case FAILED -> exitCode != null ? "failed (exit " + exitCode + ")" : "failed";
            case TIMED_OUT -> "timed out";
            default -> null;
        };
        if (what == null) return;
        publish(new ProcessAlert(project.getName() + " / " + command.getName() + " " + what,
                "Open Project Management to see the build log.", true));
    }

    private void publish(ProcessAlert alert) {
        log.info("Alert: {} - {}", alert.title(), alert.message());
        events.publishEvent(alert);
    }
}

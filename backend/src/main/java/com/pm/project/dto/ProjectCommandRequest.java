package com.pm.project.dto;

import jakarta.validation.constraints.NotBlank;

public class ProjectCommandRequest {
    /** Null / blank for a new command; existing command id when editing. */
    public String id;

    @NotBlank
    public String name;

    @NotBlank
    public String command;

    public Boolean requireStopped;
    public Boolean script;
    public Integer timeoutSeconds;
    /** Id of a saved launch of the same project that this command builds; null/blank = not a build command. */
    public String buildForLaunchId;
    /**
     * Alternative to {@link #buildForLaunchId} for a launch created in the same request: its index in
     * {@code ProjectRequest.launches}. Ignored when {@code buildForLaunchId} is set.
     */
    public Integer buildForLaunchIndex;
}

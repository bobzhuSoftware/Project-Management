package com.pm.git;

import java.util.List;

public class GitSyncResultDto {
    /** Why a sync / pull failed, so clients don't have to parse {@link #message}. */
    public enum Reason { CONFLICTS, NO_UPSTREAM, DIVERGED, OVERWRITE_BLOCKED }

    public boolean success;
    public String message;
    /** Null on success, or when the failure has no specific reason. */
    public Reason reason;
    public List<String> steps;
    public GitStatusDto status;

    public static GitSyncResultDto ok(List<String> steps, GitStatusDto status) {
        GitSyncResultDto r = new GitSyncResultDto();
        r.success = true;
        r.steps = steps;
        r.status = status;
        return r;
    }

    public static GitSyncResultDto fail(String message, List<String> steps, GitStatusDto status) {
        GitSyncResultDto r = new GitSyncResultDto();
        r.success = false;
        r.message = message;
        r.steps = steps;
        r.status = status;
        return r;
    }

    public static GitSyncResultDto fail(Reason reason, String message, List<String> steps, GitStatusDto status) {
        GitSyncResultDto r = fail(message, steps, status);
        r.reason = reason;
        return r;
    }
}

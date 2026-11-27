package com.pm.scaffold;

import java.util.ArrayList;
import java.util.List;

/** Suggested launches/commands for a project folder. Nothing here is persisted. */
public class ScaffoldDraft {

    public enum Source { COPY, SCRIPT, RULE }

    public String suggestedName;
    public List<DetectedStack> stacks = new ArrayList<>();
    public List<DraftLaunch> launches = new ArrayList<>();
    public List<DraftCommand> commands = new ArrayList<>();
    public List<String> warnings = new ArrayList<>();

    public static class DetectedStack {
        public Stack stack;
        /** Relative to the project root; {@code .} for the root itself. */
        public String dir;

        public DetectedStack() {}

        public DetectedStack(Stack stack, String dir) {
            this.stack = stack;
            this.dir = dir;
        }
    }

    public static class DraftLaunch {
        /** Draft-local key that {@link DraftCommand#buildForLaunchKey} refers to. */
        public String key;
        public String name;
        public String startCommand;
        public String stopCommand;
        public List<Integer> ports = new ArrayList<>();
        public Source source;
    }

    public static class DraftCommand {
        public String name;
        public String command;
        public boolean requireStopped;
        public boolean script;
        public Integer timeoutSeconds;
        public String buildForLaunchKey;
        public Source source;
    }
}

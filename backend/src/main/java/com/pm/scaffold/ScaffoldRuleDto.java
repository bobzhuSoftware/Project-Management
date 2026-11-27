package com.pm.scaffold;

public class ScaffoldRuleDto {
    /** Null for a rule that has not been saved yet. */
    public String id;
    public Stack stack;
    public String name;
    public String command;
    public String scriptNames;
    public boolean requireStopped;
    public boolean script;
    public Integer timeoutSeconds;
    public boolean enabled = true;

    public static ScaffoldRuleDto from(ScaffoldRule r) {
        ScaffoldRuleDto d = new ScaffoldRuleDto();
        d.id = r.getId();
        d.stack = r.getStack();
        d.name = r.getName();
        d.command = r.getCommand();
        d.scriptNames = r.getScriptNames();
        d.requireStopped = r.isRequireStopped();
        d.script = r.isScript();
        d.timeoutSeconds = r.getTimeoutSeconds();
        d.enabled = r.isEnabled();
        return d;
    }

    public ScaffoldRule toEntity() {
        return ScaffoldRule.builder()
                .id(id)
                .stack(stack)
                .name(name)
                .command(command)
                .scriptNames(scriptNames)
                .requireStopped(requireStopped)
                .script(script)
                .timeoutSeconds(timeoutSeconds)
                .enabled(enabled)
                .build();
    }
}

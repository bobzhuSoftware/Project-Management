package com.pm.process;

import com.pm.settings.AppSettings;
import com.pm.settings.AppSettingsRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.io.File;
import java.util.Map;

/**
 * Builds the process for a user command (launch start/stop, project command): it runs through
 * {@code cmd.exe /c} inside a UTF-8 PowerShell wrapper that propagates cmd's exit code, with
 * colour disabled and the configured JAVA_HOME / NODE_HOME applied.
 */
@Component
@RequiredArgsConstructor
public class ShellCommandFactory {

    private static final File NULL_DEVICE = new File("NUL");

    private final AppSettingsRepository settingsRepo;

    /** A launch: stdin stays open because some dev servers (e.g. Vite) shut down when it closes. */
    public ProcessBuilder forLaunch(String command, File workDir) {
        return build(command, workDir);
    }

    /**
     * A maintenance command or stop command: stdin is bound to NUL so anything that prompts
     * (pause, y/n, login) sees EOF instead of waiting forever.
     */
    public ProcessBuilder forCommand(String command, File workDir) {
        ProcessBuilder pb = build(command, workDir);
        pb.redirectInput(ProcessBuilder.Redirect.from(NULL_DEVICE));
        return pb;
    }

    private ProcessBuilder build(String command, File workDir) {
        ProcessBuilder pb = new ProcessBuilder(
                "powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command",
                "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8; " +
                "[Console]::InputEncoding = [System.Text.Encoding]::UTF8; " +
                "$OutputEncoding = [System.Text.Encoding]::UTF8; " +
                "& cmd.exe /c '" + escapeForPowerShell(command) + "'; exit $LASTEXITCODE");
        pb.directory(workDir);
        pb.redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        applyUtf8AndNoColorEnv(env);
        settingsRepo.findById(1).ifPresent(s -> applyToolHomes(env, s));
        return pb;
    }

    /** Injects JAVA_HOME / NODE_HOME and prepends them to PATH when the user configured them. */
    private static void applyToolHomes(Map<String, String> env, AppSettings s) {
        if (s.getJavaHome() != null && !s.getJavaHome().isBlank()) {
            env.put("JAVA_HOME", s.getJavaHome());
            prependPath(env, s.getJavaHome() + "\\bin");
        }
        // On Windows node.exe lives directly in the install root (no bin/ subdirectory).
        if (s.getNodeHome() != null && !s.getNodeHome().isBlank()) {
            env.put("NODE_HOME", s.getNodeHome());
            prependPath(env, s.getNodeHome());
        }
    }

    private static void prependPath(Map<String, String> env, String dir) {
        String current = env.getOrDefault("PATH", env.getOrDefault("Path", ""));
        env.put("PATH", dir + ";" + current);
    }

    private static void applyUtf8AndNoColorEnv(Map<String, String> env) {
        // Encourage child processes to emit UTF-8 instead of the system code page.
        env.put("PYTHONIOENCODING", "utf-8");
        env.put("PYTHONUTF8", "1");
        // NOTE: We deliberately do NOT set JAVA_TOOL_OPTIONS here. Any JVM started
        // with it set prints "Picked up JAVA_TOOL_OPTIONS: ..." to stderr, and user
        // launch scripts that pipe with `2>&1` under `$ErrorActionPreference='Stop'`
        // treat that line as a terminating NativeCommandError and abort. UTF-8 log
        // display is already covered by the PowerShell console-encoding wrapper and
        // ManagedProcess.decodeSmart (UTF-8 with GBK fallback).
        // Disable ANSI colors at the source so the log pane stays clean.
        env.put("NO_COLOR", "1");
        env.put("FORCE_COLOR", "0");
        env.put("TERM", "dumb");
        env.put("CLICOLOR", "0");
        env.put("CLICOLOR_FORCE", "0");
        env.put("NODE_NO_WARNINGS", "1");
    }

    /** In PowerShell single-quoted strings the only escape is '' for a literal '. */
    static String escapeForPowerShell(String cmd) {
        return cmd.replace("'", "''");
    }
}

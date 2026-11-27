package com.pm.scaffold;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pm.scaffold.ScaffoldDraft.DetectedStack;
import com.pm.scaffold.ScaffoldDraft.DraftCommand;
import com.pm.scaffold.ScaffoldDraft.DraftLaunch;
import com.pm.scaffold.ScaffoldDraft.Source;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Stateless folder/command analysis behind project scaffolding. */
public final class ProjectScanner {

    private ProjectScanner() {}

    private static final Set<String> SKIP_DIRS = Set.of(
            "node_modules", "target", "dist", "build", "out", "logs", "data", "bin", "obj");

    private static final Pattern SCRIPT_FILE =
            Pattern.compile("(?i)^(start|stop|build)-(.+)\\.(cmd|bat|ps1)$");
    private static final Pattern SINGLE_PORT =
            Pattern.compile("(?i)\\[int]\\s*\\$\\w*port\\s*=\\s*(\\d{2,5})\\b");
    private static final Pattern PORT_ARRAY =
            Pattern.compile("(?i)\\[int\\[]]\\s*\\$\\w*ports\\s*=\\s*@\\(\\s*([\\d\\s,]+)\\)");
    private static final Pattern NPM_RUN = Pattern.compile("(?i)\\brun\\s+([\\w:.-]+)");

    private static final ObjectMapper JSON = new ObjectMapper();

    // ---------------------------------------------------------------- stacks

    /** Stacks found in the root or, when absent there, in each first-level sub-directory. */
    public static List<DetectedStack> detectStacks(Path root) {
        List<Path> subdirs = listSubdirs(root);
        List<DetectedStack> out = new ArrayList<>();
        for (Stack s : Stack.values()) {
            if (Files.isRegularFile(root.resolve(s.marker))) {
                out.add(new DetectedStack(s, "."));
                continue;
            }
            for (Path d : subdirs) {
                if (Files.isRegularFile(d.resolve(s.marker))) {
                    out.add(new DetectedStack(s, d.getFileName().toString()));
                }
            }
        }
        return out;
    }

    private static List<Path> listSubdirs(Path root) {
        try (Stream<Path> s = Files.list(root)) {
            return s.filter(Files::isDirectory)
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return !n.startsWith(".") && !SKIP_DIRS.contains(n.toLowerCase(Locale.ROOT));
                    })
                    .sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)))
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    // ---------------------------------------------------------------- scripts

    public record ScriptScan(List<DraftLaunch> launches, List<DraftCommand> commands) {}

    /**
     * Turns root-level {@code start-X} / {@code stop-X} / {@code build-X} scripts into launches
     * (with stop command and ports) and build commands linked to them; other root {@code .cmd/.bat}
     * files become plain script commands.
     */
    public static ScriptScan scanScripts(Path root) {
        List<Path> files;
        try (Stream<Path> s = Files.list(root)) {
            files = s.filter(Files::isRegularFile)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)))
                    .toList();
        } catch (IOException e) {
            return new ScriptScan(List.of(), List.of());
        }

        // kind -> variant(lower) -> chosen file (.cmd preferred over .bat over .ps1)
        Map<String, Map<String, Path>> byKind = new LinkedHashMap<>();
        // variant(lower) -> .ps1 files (any kind) to read port declarations from
        Map<String, List<Path>> ps1ByVariant = new LinkedHashMap<>();
        Map<String, String> variantDisplay = new LinkedHashMap<>();
        List<Path> otherScripts = new ArrayList<>();
        for (Path f : files) {
            String fn = f.getFileName().toString();
            Matcher m = SCRIPT_FILE.matcher(fn);
            if (m.matches()) {
                String kind = m.group(1).toLowerCase(Locale.ROOT);
                String variant = m.group(2).toLowerCase(Locale.ROOT);
                variantDisplay.putIfAbsent(variant, m.group(2));
                byKind.computeIfAbsent(kind, k -> new TreeMap<>())
                        .merge(variant, f, (a, b) -> extRank(a) <= extRank(b) ? a : b);
                if (fn.toLowerCase(Locale.ROOT).endsWith(".ps1") && !kind.equals("build")) {
                    ps1ByVariant.computeIfAbsent(variant, k -> new ArrayList<>()).add(f);
                }
            } else {
                String lower = fn.toLowerCase(Locale.ROOT);
                if (lower.endsWith(".cmd") || lower.endsWith(".bat")) otherScripts.add(f);
            }
        }

        Map<String, Path> starts = byKind.getOrDefault("start", Map.of());
        Map<String, Path> stops = byKind.getOrDefault("stop", Map.of());
        Map<String, Path> buildScripts = byKind.getOrDefault("build", Map.of());

        List<String> variants = new ArrayList<>(starts.keySet());
        // "dev" is the everyday launch; list it first.
        variants.sort(Comparator.comparing((String v) -> !v.equals("dev")).thenComparing(v -> v));

        List<DraftLaunch> launches = new ArrayList<>();
        for (String v : variants) {
            DraftLaunch l = new DraftLaunch();
            l.key = "script:" + v;
            l.name = capitalize(variantDisplay.get(v));
            l.startCommand = invocation(starts.get(v));
            l.stopCommand = stops.containsKey(v) ? invocation(stops.get(v)) : null;
            Set<Integer> ports = new LinkedHashSet<>();
            // start-X.ps1 before stop-X.ps1 so the launch's own defaults come first.
            List<Path> ps1s = new ArrayList<>(ps1ByVariant.getOrDefault(v, List.of()));
            ps1s.sort(Comparator.comparing(p -> !p.getFileName().toString().toLowerCase(Locale.ROOT).startsWith("start-")));
            for (Path p : ps1s) ports.addAll(parsePorts(readQuietly(p)));
            l.ports = new ArrayList<>(ports);
            l.source = Source.SCRIPT;
            launches.add(l);
        }

        List<DraftCommand> commands = new ArrayList<>();
        for (Map.Entry<String, Path> e : buildScripts.entrySet()) {
            DraftCommand c = new DraftCommand();
            c.name = "Build " + capitalize(variantDisplay.get(e.getKey()));
            c.command = invocation(e.getValue());
            c.script = true;
            c.buildForLaunchKey = starts.containsKey(e.getKey()) ? "script:" + e.getKey() : null;
            c.source = Source.SCRIPT;
            commands.add(c);
        }
        for (Path f : otherScripts) {
            DraftCommand c = new DraftCommand();
            String fn = f.getFileName().toString();
            c.name = fn.substring(0, fn.lastIndexOf('.'));
            c.command = quoteIfNeeded(fn);
            c.script = true;
            c.source = Source.SCRIPT;
            commands.add(c);
        }
        return new ScriptScan(launches, commands);
    }

    private static int extRank(Path p) {
        String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
        if (n.endsWith(".cmd")) return 0;
        if (n.endsWith(".bat")) return 1;
        return 2;
    }

    private static String invocation(Path f) {
        String fn = f.getFileName().toString();
        if (fn.toLowerCase(Locale.ROOT).endsWith(".ps1")) {
            return "powershell -ExecutionPolicy Bypass -File " + quoteIfNeeded(fn);
        }
        return quoteIfNeeded(fn);
    }

    /** Port defaults declared as {@code [int]$XxxPort = 8080} or {@code [int[]]$Ports = @(80, 81)}. */
    public static List<Integer> parsePorts(String script) {
        Set<Integer> out = new LinkedHashSet<>();
        Matcher m = SINGLE_PORT.matcher(script);
        while (m.find()) addPort(out, m.group(1));
        Matcher a = PORT_ARRAY.matcher(script);
        while (a.find()) {
            for (String s : a.group(1).split("[\\s,]+")) addPort(out, s);
        }
        return new ArrayList<>(out);
    }

    private static void addPort(Set<Integer> out, String s) {
        if (s.isBlank()) return;
        try {
            int n = Integer.parseInt(s.trim());
            if (n > 0 && n <= 65535) out.add(n);
        } catch (NumberFormatException ignored) {
            // not a port
        }
    }

    // ---------------------------------------------------------------- rules

    /** Expands every enabled rule once per matching detected stack (and per npm script for {@code ${script}}). */
    public static List<DraftCommand> expandRules(List<ScaffoldRule> rules, List<DetectedStack> stacks, Path root) {
        List<DraftCommand> out = new ArrayList<>();
        Map<String, List<String>> npmScriptsCache = new LinkedHashMap<>();
        for (ScaffoldRule r : rules) {
            if (!r.isEnabled() || r.getStack() == null) continue;
            for (DetectedStack ds : stacks) {
                if (ds.stack != r.getStack()) continue;
                if (r.getCommand().contains("${script}")) {
                    if (ds.stack != Stack.NPM) continue;
                    List<String> available = npmScriptsCache.computeIfAbsent(ds.dir,
                            d -> readNpmScripts(root.resolve(d).resolve("package.json")));
                    Set<String> wanted = splitNames(r.getScriptNames());
                    for (String script : available) {
                        if (!wanted.isEmpty() && !wanted.contains(script.toLowerCase(Locale.ROOT))) continue;
                        out.add(expand(r, ds, script));
                    }
                } else {
                    out.add(expand(r, ds, null));
                }
            }
        }
        return out;
    }

    private static DraftCommand expand(ScaffoldRule r, DetectedStack ds, String script) {
        String dir = ds.dir;
        String label = ".".equals(dir) ? "" : dir;
        String cmd = substitute(r.getCommand(), quoteIfNeeded(dir), label, script);
        // A template without ${dir} is written relative to the stack dir; run it from there.
        if (!r.getCommand().contains("${dir}") && !".".equals(dir)) {
            cmd = "cd /d " + quoteIfNeeded(dir) + " && " + cmd;
        }
        String name = cleanName(substitute(r.getName(), dir, label, script));
        DraftCommand c = new DraftCommand();
        c.name = name.isEmpty() ? ds.stack.label : name;
        c.command = cmd;
        c.requireStopped = r.isRequireStopped();
        c.script = r.isScript();
        c.timeoutSeconds = r.getTimeoutSeconds();
        c.source = Source.RULE;
        return c;
    }

    private static String substitute(String template, String dir, String label, String script) {
        String s = template.replace("${dir}", dir).replace("${label}", label);
        return script != null ? s.replace("${script}", script) : s;
    }

    private static String cleanName(String name) {
        return name.replaceAll("\\(\\s*\\)", "").replaceAll("\\s+", " ").trim();
    }

    private static Set<String> splitNames(String csv) {
        Set<String> out = new LinkedHashSet<>();
        if (csv == null) return out;
        for (String s : csv.split("[\\s,;]+")) {
            if (!s.isBlank()) out.add(s.trim().toLowerCase(Locale.ROOT));
        }
        return out;
    }

    static List<String> readNpmScripts(Path packageJson) {
        try {
            JsonNode scripts = JSON.readTree(packageJson.toFile()).path("scripts");
            List<String> out = new ArrayList<>();
            for (Iterator<String> it = scripts.fieldNames(); it.hasNext(); ) out.add(it.next());
            return out;
        } catch (IOException e) {
            return List.of();
        }
    }

    // ---------------------------------------------------------------- copy

    /** Re-points absolute paths under {@code oldRoot} to {@code newRoot}; other text is left untouched. */
    public static String rewriteRoot(String command, String oldRoot, String newRoot) {
        if (command == null || oldRoot == null || newRoot == null) return command;
        String from = stripTrailingSlash(oldRoot.trim());
        String to = stripTrailingSlash(newRoot.trim());
        if (from.isEmpty()) return command;
        String out = replaceBounded(command, from, to);
        String fromFwd = from.replace('\\', '/');
        if (!fromFwd.equals(from)) out = replaceBounded(out, fromFwd, to.replace('\\', '/'));
        return out;
    }

    private static String replaceBounded(String text, String from, String to) {
        Pattern p = Pattern.compile("(?i)" + Pattern.quote(from) + "(?=$|[\\\\/\"'\\s])");
        return p.matcher(text).replaceAll(Matcher.quoteReplacement(to));
    }

    private static String stripTrailingSlash(String s) {
        while (s.length() > 3 && (s.endsWith("\\") || s.endsWith("/"))) s = s.substring(0, s.length() - 1);
        return s;
    }

    // ---------------------------------------------------------------- learn

    /**
     * Generalises a project's command into a rule template, or empty when it is not tied to a
     * detected stack (e.g. a root script or a one-off command, which copying covers instead).
     */
    public static Optional<ScaffoldRule> generalize(String command, String name, boolean requireStopped,
                                                    boolean script, Integer timeoutSeconds,
                                                    String root, List<DetectedStack> stacks) {
        if (command == null || command.isBlank()) return Optional.empty();
        String original = command.trim();
        String template = null;
        String nameTemplate = name == null ? "" : name.trim();
        Stack stack = null;

        String rootNorm = root == null ? "" : stripTrailingSlash(root.trim());
        for (DetectedStack ds : stacks) {
            if (".".equals(ds.dir)) continue;
            String c = original;
            if (!rootNorm.isEmpty()) {
                c = replaceBounded(c, rootNorm + "\\" + ds.dir, "${dir}");
                c = replaceBounded(c, (rootNorm + "/" + ds.dir).replace('\\', '/'), "${dir}");
            }
            c = Pattern.compile("(?i)(?<![\\w.\\\\/{}$-])" + Pattern.quote(ds.dir) + "(?=$|[\\\\/\"'\\s])")
                    .matcher(c).replaceAll(Matcher.quoteReplacement("${dir}"));
            if (!c.equals(original)) {
                template = c;
                stack = ds.stack;
                nameTemplate = Pattern.compile("(?i)\\b" + Pattern.quote(ds.dir) + "\\b")
                        .matcher(nameTemplate).replaceAll(Matcher.quoteReplacement("${label}"));
                break;
            }
        }
        if (template == null) {
            Stack byTool = stackOfTool(original);
            if (byTool == null) return Optional.empty();
            boolean atRoot = stacks.stream().anyMatch(ds -> ds.stack == byTool && ".".equals(ds.dir));
            if (!atRoot) return Optional.empty();
            template = original;
            stack = byTool;
        }

        String scriptNames = null;
        if (stack == Stack.NPM) {
            Matcher m = NPM_RUN.matcher(template);
            if (m.find() && !m.group(1).contains("$")) {
                String scriptName = m.group(1);
                template = template.substring(0, m.start(1)) + "${script}" + template.substring(m.end(1));
                scriptNames = scriptName;
                Matcher nm = Pattern.compile("(?i)\\b" + Pattern.quote(scriptName) + "\\b").matcher(nameTemplate);
                nameTemplate = nm.find() ? nm.replaceAll(Matcher.quoteReplacement("${script}")) : "${script} ${label}";
            }
        }
        if (nameTemplate.isBlank()) nameTemplate = stack.label + " ${label}";

        return Optional.of(ScaffoldRule.builder()
                .stack(stack)
                .name(nameTemplate)
                .command(template)
                .scriptNames(scriptNames)
                .requireStopped(requireStopped)
                .script(script)
                .timeoutSeconds(timeoutSeconds)
                .enabled(true)
                .build());
    }

    private static Stack stackOfTool(String command) {
        String first = command.trim().split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
        if (first.endsWith(".cmd")) first = first.substring(0, first.length() - 4);
        if (Arrays.asList("mvn", "mvnw", ".\\mvnw", "./mvnw").contains(first)) return Stack.MAVEN;
        if (Arrays.asList("npm", "npx", "yarn", "pnpm").contains(first)) return Stack.NPM;
        return null;
    }

    // ---------------------------------------------------------------- util

    public static String normalizeCommand(String s) {
        return s == null ? "" : s.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    static String quoteIfNeeded(String s) {
        return s.contains(" ") && !s.startsWith("\"") ? "\"" + s + "\"" : s;
    }

    private static String capitalize(String s) {
        if (s == null || s.isEmpty()) return s;
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    private static String readQuietly(Path p) {
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (IOException e) {
            try {
                return new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1);
            } catch (IOException ex) {
                return "";
            }
        }
    }
}

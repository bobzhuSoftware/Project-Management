package com.pm.scaffold;

import com.pm.project.Launch;
import com.pm.project.LaunchRepository;
import com.pm.project.Project;
import com.pm.project.ProjectCommand;
import com.pm.project.ProjectCommandRepository;
import com.pm.project.ProjectRepository;
import com.pm.project.ProjectService;
import com.pm.scaffold.ScaffoldDraft.DetectedStack;
import com.pm.scaffold.ScaffoldDraft.DraftCommand;
import com.pm.scaffold.ScaffoldDraft.DraftLaunch;
import com.pm.scaffold.ScaffoldDraft.Source;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class ScaffoldService {

    private final ScaffoldRuleRepository ruleRepo;
    private final ProjectRepository projectRepo;
    private final LaunchRepository launchRepo;
    private final ProjectCommandRepository commandRepo;

    /** Built-in rules, seeded on first boot and re-addable from the rules editor. */
    public static List<ScaffoldRuleDto> defaultRules() {
        return List.of(
                rule(Stack.MAVEN, "Clean ${label}", "mvn -f ${dir}\\pom.xml clean", null, true, false, 300),
                rule(Stack.MAVEN, "Package ${label}", "mvn -f ${dir}\\pom.xml -DskipTests package", null, false, true, null),
                rule(Stack.NPM, "Install ${label}", "npm --prefix ${dir} install", null, false, true, null),
                rule(Stack.NPM, "npm run ${script} (${label})", "npm --prefix ${dir} run ${script}", "build,test,lint", false, true, null));
    }

    private static ScaffoldRuleDto rule(Stack stack, String name, String command, String scriptNames,
                                        boolean requireStopped, boolean script, Integer timeout) {
        ScaffoldRuleDto d = new ScaffoldRuleDto();
        d.stack = stack;
        d.name = name;
        d.command = command;
        d.scriptNames = scriptNames;
        d.requireStopped = requireStopped;
        d.script = script;
        d.timeoutSeconds = timeout;
        d.enabled = true;
        return d;
    }

    // ---------------------------------------------------------------- preview

    public ScaffoldDraft preview(String rootDirectory, String copyFromProjectId) {
        Path root = resolveRoot(rootDirectory);
        ScaffoldDraft draft = new ScaffoldDraft();
        Path fileName = root.getFileName();
        draft.suggestedName = fileName != null ? fileName.toString() : null;
        draft.stacks = ProjectScanner.detectStacks(root);

        List<DraftLaunch> launches = new ArrayList<>();
        List<DraftCommand> commands = new ArrayList<>();

        if (copyFromProjectId != null && !copyFromProjectId.isBlank()) {
            Project src = projectRepo.findById(copyFromProjectId)
                    .orElseThrow(() -> new ProjectService.NotFoundException("Project not found: " + copyFromProjectId));
            copyFrom(src, root.toString(), launches, commands, draft.warnings);
        }

        ProjectScanner.ScriptScan scan = ProjectScanner.scanScripts(root);
        launches.addAll(scan.launches());
        commands.addAll(scan.commands());
        commands.addAll(ProjectScanner.expandRules(ruleRepo.findAllByOrderBySortOrderAsc(), draft.stacks, root));

        Map<String, String> keyAlias = new HashMap<>();
        draft.launches = mergeLaunches(launches, keyAlias);
        draft.commands = mergeCommands(commands, keyAlias);

        if (draft.launches.isEmpty()) {
            draft.warnings.add("No start-*.cmd / start-*.ps1 script found in the root; add a launch manually.");
        }
        return draft;
    }

    private static Path resolveRoot(String rootDirectory) {
        if (rootDirectory == null || rootDirectory.isBlank()) {
            throw new IllegalArgumentException("Root directory is required.");
        }
        Path root;
        try {
            root = Path.of(rootDirectory.trim());
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("Invalid root directory: " + rootDirectory);
        }
        if (!root.isAbsolute() || !Files.isDirectory(root)) {
            throw new IllegalArgumentException("Root directory does not exist: " + rootDirectory);
        }
        return root;
    }

    private void copyFrom(Project src, String newRoot, List<DraftLaunch> launches,
                          List<DraftCommand> commands, List<String> warnings) {
        String oldRoot = src.getRootDirectory();
        boolean droppedPorts = false;
        for (Launch l : launchRepo.findByProjectIdOrderBySortOrderAsc(src.getId())) {
            DraftLaunch d = new DraftLaunch();
            d.key = "copy:" + l.getId();
            d.name = l.getName();
            d.startCommand = ProjectScanner.rewriteRoot(l.getStartCommand(), oldRoot, newRoot);
            d.stopCommand = ProjectScanner.rewriteRoot(l.getStopCommand(), oldRoot, newRoot);
            // The source's ports belong to the source project; reusing them would mis-detect status.
            droppedPorts |= l.getPorts() != null && !l.getPorts().isEmpty();
            d.source = Source.COPY;
            launches.add(d);
        }
        for (ProjectCommand c : commandRepo.findByProjectIdOrderBySortOrderAsc(src.getId())) {
            DraftCommand d = new DraftCommand();
            d.name = c.getName();
            d.command = ProjectScanner.rewriteRoot(c.getCommand(), oldRoot, newRoot);
            d.requireStopped = c.isRequireStopped();
            d.script = c.isScript();
            d.timeoutSeconds = c.getTimeoutSeconds();
            d.buildForLaunchKey = c.getBuildForLaunchId() != null ? "copy:" + c.getBuildForLaunchId() : null;
            d.source = Source.COPY;
            commands.add(d);
        }
        if (droppedPorts) {
            warnings.add("Ports of \"" + src.getName() + "\" were not copied; they come from this folder's scripts or must be set manually.");
        }
    }

    /** Keeps the first launch per start command (input is in priority order), filling its blanks from later duplicates. */
    static List<DraftLaunch> mergeLaunches(List<DraftLaunch> launches, Map<String, String> keyAlias) {
        Map<String, DraftLaunch> byCmd = new LinkedHashMap<>();
        for (DraftLaunch l : launches) {
            String norm = ProjectScanner.normalizeCommand(l.startCommand);
            DraftLaunch winner = byCmd.get(norm);
            if (winner == null) {
                byCmd.put(norm, l);
                continue;
            }
            keyAlias.put(l.key, winner.key);
            if ((winner.stopCommand == null || winner.stopCommand.isBlank()) && l.stopCommand != null) {
                winner.stopCommand = l.stopCommand;
            }
            if (winner.ports.isEmpty()) winner.ports = l.ports;
        }
        return new ArrayList<>(byCmd.values());
    }

    static List<DraftCommand> mergeCommands(List<DraftCommand> commands, Map<String, String> keyAlias) {
        Map<String, DraftCommand> byCmd = new LinkedHashMap<>();
        for (DraftCommand c : commands) {
            if (c.buildForLaunchKey != null) c.buildForLaunchKey = keyAlias.getOrDefault(c.buildForLaunchKey, c.buildForLaunchKey);
            String norm = ProjectScanner.normalizeCommand(c.command);
            DraftCommand winner = byCmd.get(norm);
            if (winner == null) {
                byCmd.put(norm, c);
            } else if (winner.buildForLaunchKey == null && c.buildForLaunchKey != null) {
                winner.buildForLaunchKey = c.buildForLaunchKey;
            }
        }
        return new ArrayList<>(byCmd.values());
    }

    // ---------------------------------------------------------------- rules

    public List<ScaffoldRuleDto> listRules() {
        return ruleRepo.findAllByOrderBySortOrderAsc().stream().map(ScaffoldRuleDto::from).toList();
    }

    @Transactional
    public List<ScaffoldRuleDto> replaceRules(List<ScaffoldRuleDto> requested) {
        List<ScaffoldRuleDto> list = requested != null ? requested : List.of();
        Set<String> keep = new HashSet<>();
        for (int i = 0; i < list.size(); i++) {
            ScaffoldRuleDto d = list.get(i);
            String label = "Rule #" + (i + 1);
            if (d.stack == null) throw new IllegalArgumentException(label + " has no stack.");
            if (d.name == null || d.name.isBlank()) throw new IllegalArgumentException(label + " is missing a name.");
            if (d.command == null || d.command.isBlank()) throw new IllegalArgumentException(label + " is missing a command.");
            if (d.command.contains("${script}") && d.stack != Stack.NPM) {
                throw new IllegalArgumentException(label + ": ${script} is only supported for npm rules.");
            }
            ScaffoldRule r = d.toEntity();
            if (r.getId() == null || r.getId().isBlank() || !ruleRepo.existsById(r.getId())) {
                r.setId(ScaffoldRule.newId());
            }
            r.setName(d.name.trim());
            r.setCommand(d.command.trim());
            r.setScriptNames(d.scriptNames == null || d.scriptNames.isBlank() ? null : d.scriptNames.trim());
            r.setTimeoutSeconds(d.timeoutSeconds != null && d.timeoutSeconds > 0 ? d.timeoutSeconds : null);
            r.setSortOrder(i);
            ruleRepo.save(r);
            keep.add(r.getId());
        }
        for (ScaffoldRule old : ruleRepo.findAll()) {
            if (!keep.contains(old.getId())) ruleRepo.delete(old);
        }
        return listRules();
    }

    /** Seeds the built-in rules into an empty rule table. */
    @Transactional
    public void seedDefaults() {
        if (ruleRepo.count() > 0) return;
        List<ScaffoldRuleDto> defaults = defaultRules();
        for (int i = 0; i < defaults.size(); i++) {
            ScaffoldRule r = defaults.get(i).toEntity();
            r.setId(ScaffoldRule.newId());
            r.setSortOrder(i);
            ruleRepo.save(r);
        }
    }

    /** Rule templates generalised from registered projects' commands that the current rules don't cover yet. */
    public List<ScaffoldRuleDto> learnFromProjects() {
        Set<String> covered = new HashSet<>();
        for (ScaffoldRule r : ruleRepo.findAll()) covered.add(ruleKey(r.getStack(), r.getCommand()));

        Map<String, ScaffoldRule> learned = new LinkedHashMap<>();
        for (Project p : projectRepo.findAllByOrderBySortOrderAsc()) {
            List<DetectedStack> stacks = detectQuietly(p.getRootDirectory());
            if (stacks.isEmpty()) continue;
            for (ProjectCommand c : commandRepo.findByProjectIdOrderBySortOrderAsc(p.getId())) {
                Optional<ScaffoldRule> g = ProjectScanner.generalize(c.getCommand(), c.getName(),
                        c.isRequireStopped(), c.isScript(), c.getTimeoutSeconds(), p.getRootDirectory(), stacks);
                if (g.isEmpty()) continue;
                ScaffoldRule r = g.get();
                String key = ruleKey(r.getStack(), r.getCommand());
                if (covered.contains(key)) continue;
                ScaffoldRule existing = learned.get(key);
                if (existing == null) {
                    learned.put(key, r);
                } else if (existing.getScriptNames() != null && r.getScriptNames() != null) {
                    Set<String> names = new LinkedHashSet<>(List.of(existing.getScriptNames().split(",")));
                    names.addAll(List.of(r.getScriptNames().split(",")));
                    existing.setScriptNames(String.join(",", names));
                }
            }
        }
        return learned.values().stream().map(ScaffoldRuleDto::from).toList();
    }

    private static List<DetectedStack> detectQuietly(String rootDirectory) {
        try {
            Path root = Path.of(rootDirectory);
            return Files.isDirectory(root) ? ProjectScanner.detectStacks(root) : List.of();
        } catch (InvalidPathException e) {
            return List.of();
        }
    }

    private static String ruleKey(Stack stack, String command) {
        return stack + "|" + ProjectScanner.normalizeCommand(command).toLowerCase(Locale.ROOT);
    }
}

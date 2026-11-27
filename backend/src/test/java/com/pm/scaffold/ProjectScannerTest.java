package com.pm.scaffold;

import com.pm.scaffold.ScaffoldDraft.DetectedStack;
import com.pm.scaffold.ScaffoldDraft.DraftCommand;
import com.pm.scaffold.ScaffoldDraft.DraftLaunch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ProjectScannerTest {

    @TempDir
    Path root;

    private void write(String rel, String content) throws IOException {
        Path p = root.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content);
    }

    @Test
    void scanScriptsPairsStartStopBuildAndReadsPorts() throws IOException {
        write("start-dev.cmd", "@powershell -File start-dev.ps1");
        write("start-dev.ps1", "param(\n  [int]$BackendPort = 8085,\n  [int]$FrontendPort = 5173\n)\n[int]$x = 0");
        write("stop-dev.ps1", "param([int[]]$Ports = @(5173, 8080), [int]$BackendPort = 0)");
        write("start-prod.ps1", "param([int]$Port = 8080)");
        write("build-prod.cmd", "rem");
        write("backup-db.cmd", "rem");
        write("backup-db.ps1", "rem");

        ProjectScanner.ScriptScan scan = ProjectScanner.scanScripts(root);

        assertThat(scan.launches()).extracting(l -> l.name).containsExactly("Dev", "Prod");
        DraftLaunch dev = scan.launches().get(0);
        assertThat(dev.startCommand).isEqualTo("start-dev.cmd");
        assertThat(dev.stopCommand).isEqualTo("powershell -ExecutionPolicy Bypass -File stop-dev.ps1");
        assertThat(dev.ports).containsExactly(8085, 5173, 8080);
        DraftLaunch prod = scan.launches().get(1);
        assertThat(prod.startCommand).isEqualTo("powershell -ExecutionPolicy Bypass -File start-prod.ps1");
        assertThat(prod.stopCommand).isNull();

        assertThat(scan.commands()).extracting(c -> c.name).containsExactly("Build Prod", "backup-db");
        DraftCommand build = scan.commands().get(0);
        assertThat(build.script).isTrue();
        assertThat(build.buildForLaunchKey).isEqualTo(prod.key);
    }

    @Test
    void detectStacksPrefersRootAndSkipsBuildOutputDirs() throws IOException {
        write("backend/pom.xml", "<project/>");
        write("frontend/package.json", "{}");
        write("node_modules/x/package.json", "{}");
        write("target/pom.xml", "<project/>");

        assertThat(ProjectScanner.detectStacks(root))
                .extracting(s -> s.stack + ":" + s.dir)
                .containsExactly("MAVEN:backend", "NPM:frontend");

        write("package.json", "{}");
        assertThat(ProjectScanner.detectStacks(root))
                .extracting(s -> s.stack + ":" + s.dir)
                .containsExactly("MAVEN:backend", "NPM:.");
    }

    @Test
    void expandRulesSubstitutesVariablesAndFiltersNpmScripts() throws IOException {
        write("frontend/package.json", "{\"scripts\":{\"dev\":\"vite\",\"build\":\"vite build\",\"lint\":\"eslint\"}}");
        List<DetectedStack> stacks = List.of(
                new DetectedStack(Stack.MAVEN, "."), new DetectedStack(Stack.NPM, "frontend"));
        List<ScaffoldRule> rules = ScaffoldService.defaultRules().stream().map(ScaffoldRuleDto::toEntity).toList();
        ScaffoldRule relative = ScaffoldRule.builder().stack(Stack.NPM).name("Audit ${label}")
                .command("npm audit").enabled(true).build();

        List<DraftCommand> out = ProjectScanner.expandRules(
                concat(rules, relative), stacks, root);

        assertThat(out).extracting(c -> c.name + " => " + c.command).containsExactly(
                "Clean => mvn -f .\\pom.xml clean",
                "Package => mvn -f .\\pom.xml -DskipTests package",
                "Install frontend => npm --prefix frontend install",
                "npm run build (frontend) => npm --prefix frontend run build",
                "npm run lint (frontend) => npm --prefix frontend run lint",
                "Audit frontend => cd /d frontend && npm audit");
        assertThat(out.get(0).requireStopped).isTrue();
    }

    @Test
    void rewriteRootOnlyReplacesWholePathPrefixes() {
        String cmd = "call C:\\Proj\\Old\\build.cmd && type C:\\Proj\\OldNot\\x && \"C:/Proj/Old/y\"";
        assertThat(ProjectScanner.rewriteRoot(cmd, "C:\\Proj\\Old\\", "D:\\New"))
                .isEqualTo("call D:\\New\\build.cmd && type C:\\Proj\\OldNot\\x && \"D:/New/y\"");
    }

    @Test
    void generalizeTurnsProjectCommandsIntoTemplates() {
        List<DetectedStack> stacks = List.of(
                new DetectedStack(Stack.MAVEN, "backend"), new DetectedStack(Stack.NPM, "frontend"));

        ScaffoldRule mvn = ProjectScanner.generalize("mvn -f C:\\P\\backend\\pom.xml clean", "Clean Backend",
                true, false, null, "C:\\P", stacks).orElseThrow();
        assertThat(mvn.getStack()).isEqualTo(Stack.MAVEN);
        assertThat(mvn.getCommand()).isEqualTo("mvn -f ${dir}\\pom.xml clean");
        assertThat(mvn.getName()).isEqualTo("Clean ${label}");
        assertThat(mvn.isRequireStopped()).isTrue();

        ScaffoldRule npm = ProjectScanner.generalize("npm --prefix frontend run build", "Build Frontend",
                false, true, null, "C:\\P", stacks).orElseThrow();
        assertThat(npm.getCommand()).isEqualTo("npm --prefix ${dir} run ${script}");
        assertThat(npm.getScriptNames()).isEqualTo("build");
        assertThat(npm.getName()).isEqualTo("${script} ${label}");

        assertThat(ProjectScanner.generalize("build-prod.cmd", "Build prod", false, true, null, "C:\\P", stacks))
                .isEmpty();
    }

    @Test
    void mergePrefersEarlierSourcesAndRemapsBuildLinks() {
        DraftLaunch copied = launch("copy:1", "start-dev.cmd", null, List.of());
        DraftLaunch scanned = launch("script:dev", "start-dev.cmd", "stop.cmd", List.of(5173));
        Map<String, String> alias = new HashMap<>();
        List<DraftLaunch> launches = ScaffoldService.mergeLaunches(List.of(copied, scanned), alias);

        assertThat(launches).hasSize(1);
        assertThat(launches.get(0).key).isEqualTo("copy:1");
        assertThat(launches.get(0).stopCommand).isEqualTo("stop.cmd");
        assertThat(launches.get(0).ports).containsExactly(5173);

        DraftCommand build = new DraftCommand();
        build.command = "build-dev.cmd";
        build.buildForLaunchKey = "script:dev";
        DraftCommand dup = new DraftCommand();
        dup.command = "BUILD-DEV.cmd ";
        List<DraftCommand> commands = ScaffoldService.mergeCommands(List.of(build, dup), alias);
        assertThat(commands).hasSize(1);
        assertThat(commands.get(0).buildForLaunchKey).isEqualTo("copy:1");
    }

    private static DraftLaunch launch(String key, String start, String stop, List<Integer> ports) {
        DraftLaunch l = new DraftLaunch();
        l.key = key;
        l.startCommand = start;
        l.stopCommand = stop;
        l.ports = ports;
        return l;
    }

    private static List<ScaffoldRule> concat(List<ScaffoldRule> a, ScaffoldRule b) {
        List<ScaffoldRule> out = new java.util.ArrayList<>(a);
        out.add(b);
        return out;
    }
}

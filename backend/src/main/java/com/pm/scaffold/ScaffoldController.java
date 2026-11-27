package com.pm.scaffold;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/scaffold")
@RequiredArgsConstructor
public class ScaffoldController {

    private final ScaffoldService service;

    /** Suggests launches/commands for a folder (optionally copying another project). Persists nothing. */
    @PostMapping("/preview")
    public ScaffoldDraft preview(@RequestBody PreviewRequest req) {
        return service.preview(req.rootDirectory, req.copyFromProjectId);
    }

    @GetMapping("/rules")
    public List<ScaffoldRuleDto> rules() {
        return service.listRules();
    }

    @PutMapping("/rules")
    public List<ScaffoldRuleDto> saveRules(@RequestBody List<ScaffoldRuleDto> rules) {
        return service.replaceRules(rules);
    }

    @GetMapping("/rules/defaults")
    public List<ScaffoldRuleDto> defaultRules() {
        return ScaffoldService.defaultRules();
    }

    @GetMapping("/rules/learn")
    public List<ScaffoldRuleDto> learn() {
        return service.learnFromProjects();
    }

    public static class PreviewRequest {
        public String rootDirectory;
        public String copyFromProjectId;
    }
}

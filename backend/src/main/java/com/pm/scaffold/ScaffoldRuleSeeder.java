package com.pm.scaffold;

import com.pm.settings.AppSettings;
import com.pm.settings.AppSettingsRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Seeds the built-in scaffold rules once per database. */
@Component
@RequiredArgsConstructor
public class ScaffoldRuleSeeder implements ApplicationRunner {

    private final AppSettingsRepository settingsRepo;
    private final ScaffoldService scaffold;

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        AppSettings s = settingsRepo.findById(1).orElseGet(AppSettings::new);
        if (Boolean.TRUE.equals(s.getScaffoldRulesSeeded())) return;
        scaffold.seedDefaults();
        s.setScaffoldRulesSeeded(true);
        settingsRepo.save(s);
    }
}

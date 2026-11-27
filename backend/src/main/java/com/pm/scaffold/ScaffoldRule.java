package com.pm.scaffold;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.UUID;

/**
 * A command template applied to every detected {@link Stack} directory when scaffolding a new project.
 * Templates may use {@code ${dir}} (stack dir relative to the root, {@code .} for the root itself),
 * {@code ${label}} (stack dir name, empty for the root) and {@code ${script}} (npm script name).
 */
@Entity
@Table(name = "scaffold_rules")
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ScaffoldRule {

    @Id
    @Column(length = 36, nullable = false, updatable = false)
    private String id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private Stack stack;

    @Column(nullable = false, length = 200)
    private String name;

    @Column(nullable = false, length = 2000)
    private String command;

    /** Comma-separated npm scripts a {@code ${script}} template expands to; blank = every script. */
    @Column(name = "script_names", length = 500)
    private String scriptNames;

    @Column(name = "require_stopped", nullable = false)
    private boolean requireStopped;

    @Column(nullable = false)
    private boolean script;

    @Column(name = "timeout_seconds")
    private Integer timeoutSeconds;

    @Column(nullable = false)
    @Builder.Default
    private boolean enabled = true;

    @Column(name = "sort_order", nullable = false)
    private int sortOrder;

    public static String newId() {
        return UUID.randomUUID().toString();
    }
}

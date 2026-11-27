package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Statement;

/**
 * Moves the retired single {@code projects.clean_command} into a "Clean" row of
 * {@code project_commands} (require_stopped = true), then clears the column so it is never
 * resurrected. No-op when no project has a clean command.
 */
public class V4__LegacyCleanCommand extends BaseJavaMigration {

    @Override
    public void migrate(Context context) throws Exception {
        if (!MigrationSupport.columnExists(context.getConnection(), "PROJECTS", "CLEAN_COMMAND")) return;
        try (Statement st = context.getConnection().createStatement()) {
            st.executeUpdate(
                    "INSERT INTO project_commands (id, project_id, name, command, require_stopped, script, timeout_seconds, sort_order) "
                            + "SELECT RANDOM_UUID(), p.id, 'Clean', p.clean_command, TRUE, FALSE, NULL, 0 "
                            + "FROM projects p "
                            + "WHERE p.clean_command IS NOT NULL AND TRIM(p.clean_command) <> '' "
                            + "AND NOT EXISTS (SELECT 1 FROM project_commands c WHERE c.project_id = p.id AND c.name = 'Clean')");
            st.executeUpdate("UPDATE projects SET clean_command = NULL WHERE clean_command IS NOT NULL");
        }
    }
}

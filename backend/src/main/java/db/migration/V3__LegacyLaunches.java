package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.sql.Statement;

/**
 * Upgrades databases from the old single-command project model: every project that still carries
 * {@code projects.start_command} and has no launch gets a default launch (id = project id, so
 * existing runtime records and log files keep matching), its declared ports move onto that launch,
 * and the legacy columns are cleared. No-op on databases that never had those columns.
 */
public class V3__LegacyLaunches extends BaseJavaMigration {

    @Override
    public void migrate(Context context) throws Exception {
        Connection c = context.getConnection();
        if (!MigrationSupport.columnExists(c, "PROJECTS", "START_COMMAND")) return;

        try (Statement st = c.createStatement()) {
            st.execute("ALTER TABLE projects ALTER COLUMN start_command SET NULL");
            st.executeUpdate(
                    "INSERT INTO launches (id, project_id, name, start_command, stop_command, reach, sort_order, created_at, updated_at) "
                            + "SELECT p.id, p.id, 'Default', p.start_command, "
                            + (MigrationSupport.columnExists(c, "PROJECTS", "STOP_COMMAND") ? "p.stop_command" : "NULL")
                            + ", 'LOCAL', 0, p.created_at, p.updated_at "
                            + "FROM projects p "
                            + "WHERE p.start_command IS NOT NULL "
                            + "AND NOT EXISTS (SELECT 1 FROM launches l WHERE l.project_id = p.id)");
            if (MigrationSupport.tableExists(c, "PROJECT_PORTS")) {
                st.executeUpdate(
                        "INSERT INTO launch_ports (launch_id, port) "
                                + "SELECT pp.project_id, pp.port FROM project_ports pp "
                                + "WHERE EXISTS (SELECT 1 FROM launches l WHERE l.id = pp.project_id) "
                                + "AND NOT EXISTS (SELECT 1 FROM launch_ports lp "
                                + "WHERE lp.launch_id = pp.project_id AND lp.port = pp.port)");
            }
            st.executeUpdate(
                    "UPDATE projects SET start_command = NULL WHERE start_command IS NOT NULL "
                            + "AND EXISTS (SELECT 1 FROM launches l WHERE l.project_id = projects.id)");
        }
    }
}

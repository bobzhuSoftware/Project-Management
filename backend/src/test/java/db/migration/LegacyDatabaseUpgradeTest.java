package db.migration;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Upgrading a database created before Flyway, using the old single-command project model. */
class LegacyDatabaseUpgradeTest {

    private static final String URL = "jdbc:h2:mem:legacy-upgrade;DB_CLOSE_DELAY=-1";

    @Test
    void upgradesLegacyModelAndDropsEnumChecks() throws SQLException {
        try (Connection c = DriverManager.getConnection(URL, "sa", "");
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE projects (id VARCHAR(36) PRIMARY KEY, name VARCHAR(200) NOT NULL UNIQUE, "
                    + "root_directory VARCHAR(1000) NOT NULL, description VARCHAR(2000), "
                    + "start_command VARCHAR(2000) NOT NULL, stop_command VARCHAR(2000), clean_command VARCHAR(2000), "
                    + "created_at TIMESTAMP(6) WITH TIME ZONE NOT NULL, updated_at TIMESTAMP(6) WITH TIME ZONE NOT NULL)");
            st.execute("CREATE TABLE project_ports (project_id VARCHAR(36) NOT NULL, port INTEGER)");
            st.execute("CREATE TABLE scaffold_rules (id VARCHAR(36) PRIMARY KEY, command VARCHAR(2000) NOT NULL, "
                    + "enabled BOOLEAN NOT NULL, name VARCHAR(200) NOT NULL, require_stopped BOOLEAN NOT NULL, "
                    + "script BOOLEAN NOT NULL, script_names VARCHAR(500), sort_order INTEGER NOT NULL, "
                    + "stack VARCHAR(32) NOT NULL CHECK (stack IN ('MAVEN', 'NPM')), timeout_seconds INTEGER)");
            st.execute("INSERT INTO projects (id, name, root_directory, start_command, stop_command, clean_command, created_at, updated_at) "
                    + "VALUES ('p1', 'My Shop', 'C:/x', 'start-dev.cmd', 'stop-dev.cmd', 'mvn clean', "
                    + "CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)");
            st.execute("INSERT INTO project_ports VALUES ('p1', 8080)");
        }

        Flyway.configure().dataSource(URL, "sa", "").baselineOnMigrate(true).baselineVersion("0").load().migrate();

        try (Connection c = DriverManager.getConnection(URL, "sa", "");
             Statement st = c.createStatement()) {
            assertThat(rows(st, "SELECT id, name, start_command, stop_command, alias, reach FROM launches"))
                    .containsExactly("p1|Default|start-dev.cmd|stop-dev.cmd|my-shop|LOCAL");
            assertThat(rows(st, "SELECT launch_id, port FROM launch_ports")).containsExactly("p1|8080");
            assertThat(rows(st, "SELECT name, command, require_stopped FROM project_commands"))
                    .containsExactly("Clean|mvn clean|TRUE");
            assertThat(rows(st, "SELECT start_command, clean_command, category, push_enabled FROM projects"))
                    .containsExactly("null|null|APPLICATION|TRUE");
            // The enum CHECK is gone, so a stack added later can be stored.
            st.execute("INSERT INTO scaffold_rules VALUES ('r1', 'x', TRUE, 'n', FALSE, FALSE, NULL, 0, 'GRADLE', NULL)");
        }
    }

    private static List<String> rows(Statement st, String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (ResultSet rs = st.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                StringBuilder sb = new StringBuilder();
                for (int i = 1; i <= n; i++) {
                    if (i > 1) sb.append('|');
                    sb.append(rs.getString(i));
                }
                out.add(sb.toString());
            }
        }
        return out;
    }
}

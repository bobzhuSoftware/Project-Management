package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Drops the CHECK constraints Hibernate generated for enum columns (build_records.status,
 * launches.reach, projects.category, scaffold_rules.stack) on databases created before Flyway.
 * They only allow the enum values that existed at creation time, so adding a value later made
 * inserts fail (e.g. builds stuck in RUNNING once CANCELLED/TIMED_OUT were added).
 */
public class V2__DropEnumCheckConstraints extends BaseJavaMigration {

    @Override
    public void migrate(Context context) throws Exception {
        List<String[]> found = new ArrayList<>();
        try (Statement st = context.getConnection().createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT tc.constraint_schema, tc.table_name, tc.constraint_name "
                             + "FROM information_schema.table_constraints tc "
                             + "WHERE tc.constraint_type = 'CHECK' AND upper(tc.table_name) IN "
                             + "('BUILD_RECORDS', 'LAUNCHES', 'PROJECTS', 'SCAFFOLD_RULES')")) {
            while (rs.next()) {
                found.add(new String[]{rs.getString(1), rs.getString(2), rs.getString(3)});
            }
        }
        try (Statement st = context.getConnection().createStatement()) {
            for (String[] c : found) {
                st.execute("ALTER TABLE \"" + c[0] + "\".\"" + c[1] + "\" DROP CONSTRAINT \"" + c[0] + "\".\"" + c[2] + "\"");
            }
        }
    }
}

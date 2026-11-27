package db.migration;

import com.pm.proxy.Slugs;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Backfills a unique {@code <alias>.localhost} slug for launches that predate the feature: the
 * project name when it has a single launch, otherwise {@code <project>-<launch>}. Launches that
 * already have an alias are left untouched.
 */
public class V5__LaunchAliases extends BaseJavaMigration {

    private record Row(String id, String projectId, String name, String alias, String projectName) {}

    @Override
    public void migrate(Context context) throws Exception {
        Connection c = context.getConnection();
        List<Row> rows = new ArrayList<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT l.id, l.project_id, l.name, l.alias, p.name FROM launches l "
                             + "LEFT JOIN projects p ON p.id = l.project_id ORDER BY l.created_at, l.id")) {
            while (rs.next()) {
                rows.add(new Row(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)));
            }
        }
        if (rows.stream().allMatch(r -> r.alias() != null && !r.alias().isBlank())) return;

        Map<String, Integer> launchCounts = new HashMap<>();
        Set<String> taken = new HashSet<>();
        for (Row r : rows) {
            launchCounts.merge(r.projectId(), 1, Integer::sum);
            if (r.alias() != null && !r.alias().isBlank()) taken.add(r.alias().toLowerCase(Locale.ROOT));
        }

        try (PreparedStatement ps = c.prepareStatement("UPDATE launches SET alias = ? WHERE id = ?")) {
            for (Row r : rows) {
                if (r.alias() != null && !r.alias().isBlank()) continue;
                String projectName = r.projectName() != null ? r.projectName() : r.name();
                String base = launchCounts.get(r.projectId()) == 1 ? projectName : projectName + "-" + r.name();
                String fallback = "launch-" + r.id().substring(0, Math.min(8, r.id().length()));
                String slug = Slugs.uniqueSlug(base, fallback, taken);
                taken.add(slug.toLowerCase(Locale.ROOT));
                ps.setString(1, slug);
                ps.setString(2, r.id());
                ps.executeUpdate();
            }
        }
    }
}

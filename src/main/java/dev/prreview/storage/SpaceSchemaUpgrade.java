package dev.prreview.storage;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.*;
import java.util.*;

/**
 * 把单空间时期建的表升级为带 space_id 的表，旧数据由列默认值归入首个空间。
 * MySQL 的 DDL 不能回滚，所以每一步都先查现状再执行，中断后重新启动会接着做完。
 */
final class SpaceSchemaUpgrade {
    private static final String RECORD_INDEX = "idx_review_records_space_started";
    private static final Map<String, List<String>> PRIMARY_KEYS = Map.of(
        "pr_sessions", List.of("space_id", "session_key"),
        "review_rules", List.of("space_id", "category", "rule_key"),
        "agent_states", List.of("space_id", "user_id", "session_id", "state_key"),
        "pr_states", List.of("space_id", "pr_key"));

    private final JdbcTemplate jdbc;

    SpaceSchemaUpgrade(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    void run() {
        for (String table : List.of("review_records", "notification_outbox", "pr_sessions", "review_rules", "agent_states", "pr_states")) {
            if (!columns(table).contains("space_id"))
                jdbc.execute("ALTER TABLE " + table + " ADD COLUMN space_id INT NOT NULL DEFAULT 1");
        }
        for (var entry : PRIMARY_KEYS.entrySet()) upgradePrimaryKey(entry.getKey(), entry.getValue());
        if (!indexes("review_records").contains(RECORD_INDEX))
            jdbc.execute("CREATE INDEX " + RECORD_INDEX + " ON review_records (space_id, started_at_ms, id)");
        Set<String> inviteColumns = columns("team_invites");
        if (!inviteColumns.contains("code_cipher"))
            jdbc.execute("ALTER TABLE team_invites ADD COLUMN code_cipher VARCHAR(255)");
        if (!inviteColumns.contains("status"))
            jdbc.execute("ALTER TABLE team_invites ADD COLUMN status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE'");
        if (!inviteColumns.contains("used_count"))
            jdbc.execute("ALTER TABLE team_invites ADD COLUMN used_count INT NOT NULL DEFAULT 0");
        if (!inviteColumns.contains("used_by"))
            jdbc.execute("ALTER TABLE team_invites ADD COLUMN used_by VARCHAR(64)");
        if (!inviteColumns.contains("used_at_ms"))
            jdbc.execute("ALTER TABLE team_invites ADD COLUMN used_at_ms BIGINT");
        jdbc.update("UPDATE team_invites SET status = 'ACTIVE' WHERE status = 'PENDING'");
        jdbc.update("UPDATE team_invites SET used_count = CASE WHEN used_count = 0 THEN 1 ELSE used_count END, status = 'REVOKED' WHERE status = 'USED'");
        if (jdbc.queryForObject("SELECT COUNT(*) FROM spaces WHERE id = ?", Integer.class, DatabaseStore.FIRST_SPACE) == 0) {
            try {
                jdbc.update("INSERT INTO spaces (id, name, type, webhook_key, status) VALUES (?,?,?,?,'ACTIVE')",
                    DatabaseStore.FIRST_SPACE, "个人空间", SpaceStore.Type.PERSONAL.name(), SpaceStore.newWebhookKey());
            } catch (DuplicateKeyException ignored) {}
        } else if (jdbc.queryForObject("SELECT COUNT(*) FROM accounts WHERE space_id = ?", Integer.class, DatabaseStore.FIRST_SPACE) == 0) {
            jdbc.update("DELETE FROM team_invites WHERE space_id = ?", DatabaseStore.FIRST_SPACE);
            jdbc.update("UPDATE spaces SET name = ?, type = ? WHERE id = ? AND type = ?",
                "个人空间", SpaceStore.Type.PERSONAL.name(), DatabaseStore.FIRST_SPACE, SpaceStore.Type.TEAM.name());
        }
    }

    private void upgradePrimaryKey(String table, List<String> wanted) {
        List<String> current = primaryKey(table);
        if (current.equals(wanted)) return;
        String add = "ADD PRIMARY KEY (" + String.join(", ", wanted) + ")";
        if (current.isEmpty()) jdbc.execute("ALTER TABLE " + table + " " + add);
        else if (isMySql()) jdbc.execute("ALTER TABLE " + table + " DROP PRIMARY KEY, " + add);
        else {
            jdbc.execute("ALTER TABLE " + table + " DROP PRIMARY KEY");
            jdbc.execute("ALTER TABLE " + table + " " + add);
        }
    }

    private boolean isMySql() {
        return Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>) c ->
            c.getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT).matches(".*(mysql|mariadb).*")));
    }

    private Set<String> columns(String table) {
        return names(table, "COLUMN_NAME", (meta, catalog) -> meta.getColumns(catalog, null, table, null));
    }

    private Set<String> indexes(String table) {
        return names(table, "INDEX_NAME", (meta, catalog) -> meta.getIndexInfo(catalog, null, table, false, true));
    }

    private List<String> primaryKey(String table) {
        return jdbc.execute((ConnectionCallback<List<String>>) c -> {
            var ordered = new TreeMap<Integer, String>();
            try (ResultSet rs = c.getMetaData().getPrimaryKeys(c.getCatalog(), null, table)) {
                while (rs.next()) ordered.put(rs.getInt("KEY_SEQ"), rs.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
            }
            return List.copyOf(ordered.values());
        });
    }

    private interface MetaQuery { ResultSet run(DatabaseMetaData meta, String catalog) throws SQLException; }

    private Set<String> names(String table, String field, MetaQuery query) {
        return jdbc.execute((ConnectionCallback<Set<String>>) c -> {
            Set<String> result = new HashSet<>();
            try (ResultSet rs = query.run(c.getMetaData(), c.getCatalog())) {
                while (rs.next()) {
                    String name = rs.getString(field);
                    // 元数据接口把下划线当通配符，按表名再核对一次。
                    if (name != null && table.equalsIgnoreCase(rs.getString("TABLE_NAME"))) result.add(name.toLowerCase(Locale.ROOT));
                }
            }
            return result;
        });
    }
}

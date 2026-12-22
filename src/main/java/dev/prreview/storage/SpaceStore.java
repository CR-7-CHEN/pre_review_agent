package dev.prreview.storage;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.security.SecureRandom;
import java.util.*;

/** 空间清单。跨空间的查询只放在这里，业务数据一律走 {@link DatabaseStore#forSpace}。 */
public final class SpaceStore {
    public enum Type { PERSONAL, TEAM }
    public record Row(int id, String name, Type type, String webhookKey, boolean active) {}

    private static final RowMapper<Row> ROW = (rs, i) -> new Row(rs.getInt("id"), rs.getString("name"),
        Type.valueOf(rs.getString("type")), rs.getString("webhook_key"), "ACTIVE".equals(rs.getString("status")));
    private static final String SELECT = "SELECT id, name, type, webhook_key, status FROM spaces ";

    private final JdbcTemplate jdbc;

    SpaceStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public Optional<Row> find(int id) {
        return jdbc.query(SELECT + "WHERE id = ? AND status IN ('ACTIVE','DISABLED')", ROW, id).stream().findFirst();
    }

    public Optional<Row> findByWebhookKey(String key) {
        return jdbc.query(SELECT + "WHERE webhook_key = ?", ROW, key).stream().findFirst();
    }

    public Row create(String name, Type type) {
        String key = newWebhookKey();
        jdbc.update("INSERT INTO spaces (name, type, webhook_key, status) VALUES (?,?,?,'ACTIVE')", name, type.name(), key);
        return findByWebhookKey(key).orElseThrow();
    }

    public void setActive(int id, boolean active) {
        jdbc.update("UPDATE spaces SET status = ? WHERE id = ? AND status IN ('ACTIVE','DISABLED')", active ? "ACTIVE" : "DISABLED", id);
    }

    void markDeleted(int id) { jdbc.update("UPDATE spaces SET status = 'DELETED' WHERE id = ?", id); }

    void markPurged(int id) { jdbc.update("UPDATE spaces SET status = 'PURGED', name = '' WHERE id = ? AND status = 'DELETED'", id); }

    /** 已注销、数据还没清除完的空间。 */
    public List<Integer> deleted() {
        return jdbc.query("SELECT id FROM spaces WHERE status = 'DELETED' ORDER BY id", (rs, i) -> rs.getInt(1));
    }

    /** 启用中、且留有队列状态或待发通知的空间，启动时需要恢复。 */
    public List<Integer> activeWithWork() {
        return jdbc.query("SELECT id FROM spaces WHERE status = 'ACTIVE' AND (id IN (SELECT id FROM job_queue_state) " +
            "OR id IN (SELECT space_id FROM notification_outbox)) ORDER BY id", (rs, i) -> rs.getInt(1));
    }

    static String newWebhookKey() {
        byte[] bytes = new byte[16];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}

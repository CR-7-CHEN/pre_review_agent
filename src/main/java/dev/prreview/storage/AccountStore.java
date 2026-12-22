package dev.prreview.storage;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;

/** 注册账号。环境变量里的管理员不在这张表里。 */
public final class AccountStore {
    public enum Role { ADMIN, MEMBER }

    public record Row(int id, int spaceId, String username, String phoneCipher, String passwordHash, Role role, boolean active,
                      boolean mustChangePassword, int credentialVersion, long createdAtMs, String spaceName,
                      SpaceStore.Type spaceType, boolean spaceActive) {
        @Override public String toString() { return "Account[" + id + "]"; }
    }
    public record Page(List<Row> items, int total) {}
    public record Invite(int id, String createdBy, long createdAt, long expiresAt) {}
    /** 注册时由调用方算好的字段；手机号只有密文和哈希。 */
    public record NewAccount(String username, String phoneCipher, String phoneHash, String passwordHash) {
        @Override public String toString() { return "NewAccount[redacted]"; }
    }

    public static final class Duplicate extends RuntimeException {
        Duplicate() { super("duplicate account", null, false, false); }
    }

    private static final String FROM = " FROM accounts a JOIN spaces s ON s.id = a.space_id ";
    private static final String SELECT = "SELECT a.id, a.space_id, a.username, a.phone_cipher, a.password_hash, a.role, a.status, " +
        "a.must_change_password, a.credential_version, a.created_at_ms, s.name AS space_name, s.type AS space_type, s.status AS space_status" + FROM;
    private static final RowMapper<Row> ROW = (rs, i) -> new Row(rs.getInt("id"), rs.getInt("space_id"), rs.getString("username"),
        rs.getString("phone_cipher"), rs.getString("password_hash"), Role.valueOf(rs.getString("role")), "ACTIVE".equals(rs.getString("status")),
        rs.getInt("must_change_password") != 0, rs.getInt("credential_version"), rs.getLong("created_at_ms"), rs.getString("space_name"),
        SpaceStore.Type.valueOf(rs.getString("space_type")), "ACTIVE".equals(rs.getString("space_status")));

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    AccountStore(JdbcTemplate jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    public Optional<Row> find(int id) { return one("WHERE a.id = ?", id); }
    public Optional<Row> findByUsername(String username) { return one("WHERE a.username_key = ?", key(username)); }
    public Optional<Row> findByPhoneHash(String hash) { return one("WHERE a.phone_hash = ?", hash); }

    /** 空间和账号在同一个事务里创建，任何一步失败都不留下半成品。 */
    public Row createWithSpace(NewAccount account, String spaceName, SpaceStore.Type type) {
        try {
            return tx.execute(status -> insert(account, new SpaceStore(jdbc).create(spaceName, type).id(), Role.ADMIN));
        } catch (DuplicateKeyException e) {
            throw new Duplicate();
        }
    }

    /** 用掉邀请码并加入团队。邀请码无效时返回空；账号重复时整体回滚，邀请码仍可使用。 */
    public Optional<Row> join(NewAccount account, String codeHash) {
        long now = System.currentTimeMillis();
        Integer space = jdbc.query("SELECT space_id FROM team_invites WHERE code_hash = ? AND expires_at_ms > ?", (rs, i) -> rs.getInt(1), codeHash, now)
            .stream().findFirst().orElse(null);
        if (space == null) return Optional.empty();
        try {
            return tx.execute(status -> {
                // 删除成功的那一个请求才算用掉邀请码
                if (!lock(space) || jdbc.update("DELETE FROM team_invites WHERE code_hash = ? AND expires_at_ms > ?", codeHash, now) == 0)
                    return Optional.<Row>empty();
                return Optional.of(insert(account, space, Role.MEMBER));
            });
        } catch (DuplicateKeyException e) {
            throw new Duplicate();
        }
    }

    private Row insert(NewAccount account, int space, Role role) {
        jdbc.update("INSERT INTO accounts (space_id, username, username_key, phone_cipher, phone_hash, password_hash, role, status, " +
            "created_at_ms) VALUES (?,?,?,?,?,?,?,'ACTIVE',?)", space, account.username(), key(account.username()), account.phoneCipher(),
            account.phoneHash(), account.passwordHash(), role.name(), System.currentTimeMillis());
        return findByPhoneHash(account.phoneHash()).orElseThrow();
    }

    /** 锁住空间行，让同一团队的加入、移除、降级和解散依次进行。空间不可用时返回 false。 */
    private boolean lock(int space) {
        return jdbc.query("SELECT status FROM spaces WHERE id = ? FOR UPDATE", (rs, i) -> rs.getString(1), space).contains("ACTIVE");
    }

    public List<Row> members(int space) {
        return jdbc.query(SELECT + "WHERE a.space_id = ? ORDER BY a.role, a.created_at_ms, a.id", ROW, space);
    }

    private boolean otherAdmin(int space, int id) {
        return space == DatabaseStore.FIRST_SPACE || jdbc.queryForObject("SELECT COUNT(*) FROM accounts WHERE space_id = ? AND id <> ? " +
            "AND role = 'ADMIN' AND status = 'ACTIVE'", Integer.class, space, id) > 0;
    }

    public enum Change { DONE, NOT_FOUND, LAST_ADMIN, HAS_OTHER_ADMIN }

    /** 移除成员或成员自行注销，连同其生成的邀请码。 */
    public Change removeMember(int space, int id) {
        return onMember(space, id, account -> {
            if (account.role() == Role.ADMIN && !otherAdmin(space, id)) return Change.LAST_ADMIN;
            jdbc.update("DELETE FROM accounts WHERE id = ?", id);
            deleteInvitesOf(account);
            return Change.DONE;
        });
    }

    public Change setRole(int space, int id, Role role) {
        return onMember(space, id, account -> {
            if (account.role() == role) return Change.DONE;
            if (role == Role.MEMBER && !otherAdmin(space, id)) return Change.LAST_ADMIN;
            jdbc.update("UPDATE accounts SET role = ? WHERE id = ?", role.name(), id);
            if (role == Role.MEMBER) deleteInvitesOf(account);
            return Change.DONE;
        });
    }

    /** 由唯一的管理员解散团队：删除全部账号，空间标记为待清除。 */
    public Change dissolve(int space, int adminId) {
        return onMember(space, adminId, account -> {
            if (account.role() != Role.ADMIN) return Change.NOT_FOUND;
            if (otherAdmin(space, adminId)) return Change.HAS_OTHER_ADMIN;
            jdbc.update("DELETE FROM accounts WHERE space_id = ?", space);
            jdbc.update("DELETE FROM team_invites WHERE space_id = ?", space);
            new SpaceStore(jdbc).markDeleted(space);
            return Change.DONE;
        });
    }

    private Change onMember(int space, int id, java.util.function.Function<Row, Change> action) {
        return tx.execute(status -> {
            if (!lock(space)) return Change.NOT_FOUND;
            return find(id).filter(row -> row.spaceId() == space).map(action).orElse(Change.NOT_FOUND);
        });
    }

    private void deleteInvitesOf(Row account) {
        jdbc.update("DELETE FROM team_invites WHERE space_id = ? AND created_by = ?", account.spaceId(), account.username());
    }

    /** @return 有效邀请码已达上限时为 false */
    public boolean createInvite(int space, String codeHash, String createdBy, long expiresAt, int limit) {
        long now = System.currentTimeMillis();
        return Boolean.TRUE.equals(tx.execute(status -> {
            if (!lock(space)) return false;
            jdbc.update("DELETE FROM team_invites WHERE space_id = ? AND expires_at_ms <= ?", space, now);
            if (jdbc.queryForObject("SELECT COUNT(*) FROM team_invites WHERE space_id = ?", Integer.class, space) >= limit) return false;
            jdbc.update("INSERT INTO team_invites (space_id, code_hash, created_by, created_at_ms, expires_at_ms) VALUES (?,?,?,?,?)",
                space, codeHash, createdBy, now, expiresAt);
            return true;
        }));
    }

    public List<Invite> invites(int space) {
        return jdbc.query("SELECT id, created_by, created_at_ms, expires_at_ms FROM team_invites WHERE space_id = ? AND expires_at_ms > ? " +
            "ORDER BY created_at_ms DESC, id DESC", (rs, i) -> new Invite(rs.getInt(1), rs.getString(2), rs.getLong(3), rs.getLong(4)),
            space, System.currentTimeMillis());
    }

    public boolean revokeInvite(int space, int id) {
        return jdbc.update("DELETE FROM team_invites WHERE space_id = ? AND id = ?", space, id) > 0;
    }

    /** 版本号加一，让该账号已有的登录全部失效。 */
    public void setPassword(int id, String passwordHash, boolean mustChange) {
        jdbc.update("UPDATE accounts SET password_hash = ?, must_change_password = ?, credential_version = credential_version + 1 WHERE id = ?",
            passwordHash, mustChange ? 1 : 0, id);
    }

    public void setActive(int id, boolean active) {
        jdbc.update("UPDATE accounts SET status = ?, credential_version = credential_version + 1 WHERE id = ?", active ? "ACTIVE" : "DISABLED", id);
    }

    /** 删除账号，并把它的个人空间标记为待清除。 */
    public void deletePersonal(Row account) {
        tx.executeWithoutResult(status -> {
            jdbc.update("DELETE FROM accounts WHERE id = ?", account.id());
            new SpaceStore(jdbc).markDeleted(account.spaceId());
        });
    }

    public Page page(int page, int size, String keyword, String phoneHash) {
        String where = "";
        List<Object> args = new ArrayList<>();
        if (phoneHash != null) {
            where = "WHERE a.phone_hash = ? ";
            args.add(phoneHash);
        } else if (keyword != null && !keyword.isBlank()) {
            where = "WHERE a.username_key LIKE ? ESCAPE '!' ";
            args.add("%" + DatabaseStore.escapeLike(key(keyword)) + "%");
        }
        Integer total = jdbc.queryForObject("SELECT COUNT(*)" + FROM + where, Integer.class, args.toArray());
        args.add(size);
        args.add((page - 1) * size);
        return new Page(jdbc.query(SELECT + where + "ORDER BY a.created_at_ms DESC, a.id DESC LIMIT ? OFFSET ?", ROW, args.toArray()),
            total == null ? 0 : total);
    }

    private Optional<Row> one(String where, Object value) { return jdbc.query(SELECT + where, ROW, value).stream().findFirst(); }

    private static String key(String username) { return username.strip().toLowerCase(Locale.ROOT); }
}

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
    public enum InviteStatus { ACTIVE, EXPIRED, REVOKED }
    public record Invite(int id, String createdBy, long createdAt, long expiresAt, InviteStatus status, int usedCount,
                         String lastUsedBy, Long lastUsedAt, boolean copyable) {}
    public record InvitePage(List<Invite> items, int total, int page, int size) {}
    public record StoredInvite(int id, int spaceId, String codeCipher, long expiresAt, InviteStatus status) {}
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

    /** 凭未过期且未撤销的邀请码加入团队（有效期内可重复邀请多人）；账号重复时整体回滚，不计入使用次数。 */
    public Optional<Row> join(NewAccount account, String codeHash) {
        long now = System.currentTimeMillis();
        Integer space = jdbc.query("SELECT space_id FROM team_invites WHERE code_hash = ? AND status = 'ACTIVE' AND expires_at_ms > ?",
                (rs, i) -> rs.getInt(1), codeHash, now)
            .stream().findFirst().orElse(null);
        if (space == null) return Optional.empty();
        try {
            return tx.execute(status -> {
                if (!lock(space) || jdbc.update("UPDATE team_invites SET used_count = used_count + 1, used_by = ?, used_at_ms = ? " +
                        "WHERE code_hash = ? AND status = 'ACTIVE' AND expires_at_ms > ?",
                        account.username(), now, codeHash, now) == 0)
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
        return jdbc.queryForObject("SELECT COUNT(*) FROM accounts WHERE space_id = ? AND id <> ? " +
            "AND role = 'ADMIN' AND status = 'ACTIVE'", Integer.class, space, id) > 0;
    }

    public enum Change { DONE, NOT_FOUND, LAST_ADMIN, HAS_OTHER_ADMIN }

    /** 移除成员或成员自行注销，同时作废其生成的待使用邀请码。 */
    public Change removeMember(int space, int id) {
        return onMember(space, id, account -> {
            if (account.role() == Role.ADMIN && !otherAdmin(space, id)) return Change.LAST_ADMIN;
            jdbc.update("DELETE FROM accounts WHERE id = ?", id);
            revokePendingInvitesOf(account);
            return Change.DONE;
        });
    }

    public Change setRole(int space, int id, Role role) {
        return onMember(space, id, account -> {
            if (account.role() == role) return Change.DONE;
            if (role == Role.MEMBER && !otherAdmin(space, id)) return Change.LAST_ADMIN;
            jdbc.update("UPDATE accounts SET role = ? WHERE id = ?", role.name(), id);
            if (role == Role.MEMBER) revokePendingInvitesOf(account);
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

    private void revokePendingInvitesOf(Row account) {
        jdbc.update("UPDATE team_invites SET status = 'REVOKED', code_cipher = NULL WHERE space_id = ? AND created_by = ? AND status = 'ACTIVE'",
            account.spaceId(), account.username());
    }

    /** @return 生效中的邀请码已达上限时为 false */
    public boolean createInvite(int space, String codeHash, String codeCipher, String createdBy, long expiresAt, int limit) {
        long now = System.currentTimeMillis();
        return Boolean.TRUE.equals(tx.execute(status -> {
            if (!lock(space)) return false;
            if (jdbc.queryForObject("SELECT COUNT(*) FROM team_invites WHERE space_id = ? AND status = 'ACTIVE' AND expires_at_ms > ?",
                    Integer.class, space, now) >= limit) return false;
            jdbc.update("INSERT INTO team_invites (space_id, code_hash, code_cipher, created_by, created_at_ms, expires_at_ms, status, used_count) " +
                    "VALUES (?,?,?,?,?,?,'ACTIVE',0)",
                space, codeHash, codeCipher, createdBy, now, expiresAt);
            return true;
        }));
    }

    public InvitePage invites(int space, int page, int size) {
        long now = System.currentTimeMillis();
        Integer total = jdbc.queryForObject("SELECT COUNT(*) FROM team_invites WHERE space_id = ?", Integer.class, space);
        List<Invite> items = jdbc.query(
            "SELECT id, created_by, created_at_ms, expires_at_ms, status, used_count, used_by, used_at_ms, code_cipher " +
            "FROM team_invites WHERE space_id = ? ORDER BY created_at_ms DESC, id DESC LIMIT ? OFFSET ?",
            (rs, i) -> {
                long expiresAt = rs.getLong(4);
                String raw = rs.getString(5);
                InviteStatus status = "ACTIVE".equals(raw) && expiresAt <= now ? InviteStatus.EXPIRED : InviteStatus.valueOf(raw);
                long usedAt = rs.getLong(8);
                boolean usedAtNull = rs.wasNull();
                String cipher = rs.getString(9);
                boolean copyable = status == InviteStatus.ACTIVE && cipher != null && !cipher.isBlank();
                return new Invite(rs.getInt(1), rs.getString(2), rs.getLong(3), expiresAt, status, rs.getInt(6),
                    rs.getString(7), usedAtNull ? null : usedAt, copyable);
            }, space, size, (page - 1) * size);
        return new InvitePage(items, total == null ? 0 : total, page, size);
    }

    public Optional<StoredInvite> findInvite(int space, int id) {
        long now = System.currentTimeMillis();
        return jdbc.query("SELECT id, space_id, code_cipher, expires_at_ms, status FROM team_invites WHERE space_id = ? AND id = ?",
            (rs, i) -> {
                long expiresAt = rs.getLong(4);
                String raw = rs.getString(5);
                InviteStatus status = "ACTIVE".equals(raw) && expiresAt <= now ? InviteStatus.EXPIRED : InviteStatus.valueOf(raw);
                return new StoredInvite(rs.getInt(1), rs.getInt(2), rs.getString(3), expiresAt, status);
            }, space, id).stream().findFirst();
    }

    public boolean revokeInvite(int space, int id) {
        long now = System.currentTimeMillis();
        return jdbc.update("UPDATE team_invites SET status = 'REVOKED', code_cipher = NULL WHERE space_id = ? AND id = ? AND status = 'ACTIVE' AND expires_at_ms > ?",
            space, id, now) > 0;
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

    private Optional<Row> one(String where, Object value) { return jdbc.query(SELECT + where, ROW, value).stream().findFirst(); }

    private static String key(String username) { return username.strip().toLowerCase(Locale.ROOT); }
}

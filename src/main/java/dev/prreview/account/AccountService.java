package dev.prreview.account;

import dev.prreview.admin.*;
import dev.prreview.review.JobQueue;
import dev.prreview.space.SpaceRegistry;
import dev.prreview.storage.*;
import org.slf4j.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;

/** 注册账号的注册、登录查找、改密、注销，以及平台运维对账号的管理。未启用数据库时只有环境变量里的管理员。 */
@Service
public class AccountService {
    private static final Logger LOG = LoggerFactory.getLogger(AccountService.class);
    private static final Pattern PHONE = Pattern.compile("1[3-9][0-9]{9}");
    private static final Pattern USERNAME = Pattern.compile("[\\p{IsHan}A-Za-z0-9_]{2,20}");
    private static final Pattern TEAM_NAME = Pattern.compile("[^\\p{Cntrl}]{2,30}");
    private static final Pattern DIGITS = Pattern.compile("[0-9]+");
    private static final String PHONE_PURPOSE = "account-phone";
    /** 去掉了容易看错的 0、O、1、l、I。 */
    private static final String TEMPORARY = "ABCDEFGHJKMNPQRSTUVWXYZabcdefghjkmnpqrstuvwxyz23456789";

    public record View(int id, String username, String phone, int spaceId, String spaceName, String spaceType, String role,
                       boolean active, boolean spaceActive, long createdAt) {}
    public record PageView(List<View> items, int total, int page, int size) {}

    private final AccountStore store;
    private final SecretCipher cipher;
    private final JobQueue queue;
    private final String operator;
    private final boolean registration;
    private final PasswordEncoder encoder = new BCryptPasswordEncoder();
    private final AttemptWindow submissions, registrations, inviteGuesses, passwordChecks;

    @Autowired
    public AccountService(SpaceRegistry spaces, JobQueue queue, Environment env) {
        this(spaces, queue, env, Clock.systemUTC());
    }

    AccountService(SpaceRegistry spaces, JobQueue queue, Environment env, Clock clock) {
        store = spaces.first().db() == null ? null : spaces.first().db().accounts();
        cipher = new SecretCipher(env.getProperty("APP_MASTER_KEY"));
        this.queue = queue;
        operator = env.getProperty("APP_ADMIN_USERNAME", "").trim();
        registration = store != null && env.getProperty("APP_REGISTRATION_ENABLED", Boolean.class, false);
        submissions = new AttemptWindow(30, Duration.ofHours(1), clock);
        registrations = new AttemptWindow(5, Duration.ofHours(1), clock);
        inviteGuesses = new AttemptWindow(10, Duration.ofHours(1), clock);
        passwordChecks = new AttemptWindow(5, Duration.ofMinutes(5), Duration.ofMinutes(5), clock);
    }

    public boolean enabled() { return store != null; }

    public boolean registrationOpen() { return registration; }

    /** 登录名是手机号或用户名；用户名不允许是纯数字，两者不会混淆。 */
    public Optional<AccountStore.Row> findByLogin(String login) {
        String name = login == null ? "" : login.strip();
        if (store == null || name.isEmpty() || name.length() > 64) return Optional.empty();
        return PHONE.matcher(name).matches() ? store.findByPhoneHash(phoneHash(name)) : store.findByUsername(name);
    }

    public Optional<AccountPrincipal> principal(String login) { return findByLogin(login).map(AccountPrincipal::new); }

    /** 每次请求都查库并换成最新的角色；账号被停用、改密、重置、移除或注销后返回空，旧登录随之失效。 */
    public Optional<AccountPrincipal> refresh(AccountPrincipal principal) {
        return store == null ? Optional.empty() : store.find(principal.accountId())
            .filter(row -> row.active() && row.spaceActive() && row.credentialVersion() == principal.credentialVersion())
            .map(row -> {
                var current = new AccountPrincipal(row);
                current.eraseCredentials();
                return current;
            });
    }

    public AccountPrincipal register(RegisterInput input, String address) {
        if (input == null) throw invalid("请填写注册信息");
        var mode = input.mode();
        // 关闭注册后仍可凭邀请码加入已有团队
        if (store == null || !registration && mode != RegisterInput.Mode.JOIN_TEAM) throw new AdminException("REGISTRATION_CLOSED", "当前未开放注册");
        String teamName = input.teamName() == null ? "" : input.teamName().strip();
        if (mode == RegisterInput.Mode.CREATE_TEAM && !TEAM_NAME.matcher(teamName).matches()) throw invalid("团队名称为 2 到 30 个字符");
        String phone = input.phone() == null ? "" : input.phone().strip();
        String username = input.username() == null ? "" : input.username().strip();
        if (!PHONE.matcher(phone).matches()) throw invalid("请填写 11 位手机号");
        if (!USERNAME.matcher(username).matches()) throw invalid("用户名为 2 到 20 个字符，可用中文、字母、数字和下划线");
        if (DIGITS.matcher(username).matches()) throw invalid("用户名不能是纯数字");
        if (username.equalsIgnoreCase(operator)) throw taken("用户名已被使用");
        requirePassword(input.password(), username, phone);
        boolean joining = mode == RegisterInput.Mode.JOIN_TEAM;
        if (!submissions.tryAcquire(address) || !joining && !registrations.tryAcquire(address)) throw tooMany("注册过于频繁，请稍后再试");
        if (joining && !inviteGuesses.tryAcquire(address)) throw tooMany("邀请码错误次数过多，请稍后再试");
        boolean created = false, wrongInvite = false;
        try {
            // 加入团队时等邀请码核对通过后才查重，否则能用假邀请码探测手机号
            if (!joining) requireUnused(username, phone);
            var fresh = new AccountStore.NewAccount(username, cipher.encrypt(phone, PHONE_PURPOSE), phoneHash(phone), encoder.encode(input.password()));
            AccountStore.Row account;
            if (joining) {
                var joined = store.join(fresh, inviteHash(input.inviteCode()));
                wrongInvite = joined.isEmpty();
                account = joined.orElseThrow(() -> new AdminException("INVALID_INVITE", "邀请码无效或已过期"));
            } else account = mode == RegisterInput.Mode.CREATE_TEAM ? store.createWithSpace(fresh, teamName, SpaceStore.Type.TEAM)
                : store.createWithSpace(fresh, username, SpaceStore.Type.PERSONAL);
            created = true;
            return new AccountPrincipal(account);
        } catch (AccountStore.Duplicate e) {
            requireUnused(username, phone);
            throw taken("手机号或用户名已被使用");
        } finally {
            if (!created && !joining) registrations.release(address);
            if (joining && !wrongInvite) inviteGuesses.release(address);
        }
    }

    private void requireUnused(String username, String phone) {
        if (username.equalsIgnoreCase(operator) || store.findByUsername(username).isPresent()) throw taken("用户名已被使用");
        if (store.findByPhoneHash(phoneHash(phone)).isPresent()) throw taken("手机号已注册");
    }

    public AccountPrincipal changePassword(AccountPrincipal principal, String current, String next) {
        var account = verified(principal, current);
        requirePassword(next, account.username(), phone(account));
        if (encoder.matches(next, account.passwordHash())) throw invalid("新密码不能与原密码相同");
        store.setPassword(account.id(), encoder.encode(next), false);
        return new AccountPrincipal(store.find(account.id()).orElseThrow());
    }

    /** 注销自己的账号。个人空间的数据随后在后台清除，团队空间不受影响。 */
    public void deleteOwn(AccountPrincipal principal, String password) {
        var account = verified(principal, password);
        if (account.spaceType() == SpaceStore.Type.TEAM) {
            if (store.removeMember(account.spaceId(), account.id()) == AccountStore.Change.LAST_ADMIN)
                throw new AdminException("LAST_ADMIN", "你是团队唯一的管理员，请先把其他成员设为管理员，或在成员管理中解散团队");
            return;
        }
        store.deletePersonal(account);
        queue.removeSpace(account.spaceId());
    }

    /** 由唯一的管理员解散团队，处理方式与个人注销相同。 */
    public void dissolveTeam(AccountPrincipal principal, String password) {
        var account = verified(principal, password);
        if (account.spaceType() != SpaceStore.Type.TEAM || account.spaceId() == DatabaseStore.FIRST_SPACE) throw invalid("该空间不能解散");
        switch (store.dissolve(account.spaceId(), account.id())) {
            case DONE -> queue.removeSpace(account.spaceId());
            case HAS_OTHER_ADMIN -> throw invalid("团队还有其他管理员，不能解散");
            default -> throw new AdminException("NOT_FOUND", "团队不存在");
        }
    }

    public PageView page(int page, int size, String keyword) {
        if (page < 1 || size < 1 || size > 50 || page > 1_000_000) throw invalid("分页参数错误");
        requireStore();
        String text = keyword == null ? "" : keyword.strip();
        var result = store.page(page, size, text, PHONE.matcher(text).matches() ? phoneHash(text) : null);
        return new PageView(result.items().stream().map(this::view).toList(), result.total(), page, size);
    }

    /** 返回一次性临时密码，数据库只保存哈希，之后无法再查看。 */
    public String resetPassword(int id) {
        var account = requireAccount(id);
        if (account.role() != AccountStore.Role.ADMIN) throw invalid("员工的密码由所在团队的管理员重置");
        LOG.info("平台运维重置了账号 {} 的密码", id);
        return issueTemporaryPassword(account);
    }

    String issueTemporaryPassword(AccountStore.Row account) {
        String password;
        do password = randomText(TEMPORARY, 12); while (password.equalsIgnoreCase(account.username()));
        store.setPassword(account.id(), encoder.encode(password), true);
        return password;
    }

    static String randomText(String alphabet, int length) {
        SecureRandom random = new SecureRandom();
        StringBuilder text = new StringBuilder(length);
        for (int i = 0; i < length; i++) text.append(alphabet.charAt(random.nextInt(alphabet.length())));
        return text.toString();
    }

    public void setActive(int id, boolean active) {
        requireAccount(id);
        store.setActive(id, active);
        LOG.info("平台运维{}了账号 {}", active ? "恢复" : "停用", id);
    }

    public void setSpaceActive(int id, boolean active) throws IOException {
        requireStore();
        if (id == DatabaseStore.FIRST_SPACE) throw invalid("首个空间不能停用");
        if (!queue.setSpaceActive(id, active)) throw new AdminException("NOT_FOUND", "空间不存在");
        LOG.info("平台运维{}了空间 {}", active ? "恢复" : "停用", id);
    }

    private AccountStore.Row verified(AccountPrincipal principal, String password) {
        requireStore();
        var account = requireAccount(principal.accountId());
        String key = Integer.toString(account.id());
        if (!passwordChecks.tryAcquire(key)) throw tooMany("密码错误次数过多，请 5 分钟后再试");
        if (password == null || !encoder.matches(password, account.passwordHash())) {
            passwordChecks.failed(key);
            throw new AdminException("WRONG_PASSWORD", "当前密码错误");
        }
        passwordChecks.reset(key);
        return account;
    }

    private AccountStore.Row requireAccount(int id) {
        requireStore();
        return store.find(id).orElseThrow(() -> new AdminException("NOT_FOUND", "账号不存在"));
    }

    private void requireStore() { if (store == null) throw new AdminException("NOT_FOUND", "未启用多账号"); }

    private View view(AccountStore.Row row) {
        return new View(row.id(), row.username(), maskedPhone(row), row.spaceId(), row.spaceName(),
            row.spaceType().name(), row.role().name(), row.active(), row.spaceActive(), row.createdAtMs());
    }

    AccountStore store() {
        requireStore();
        return store;
    }

    String maskedPhone(AccountStore.Row row) {
        String phone = phone(row);
        return phone.substring(0, 3) + "****" + phone.substring(7);
    }

    /** 忽略大小写、空格和连字符，方便手工输入。 */
    String inviteHash(String code) {
        return cipher.fingerprint(code == null ? "" : code.replaceAll("[\\s-]", "").toUpperCase(Locale.ROOT), "team-invite");
    }

    private String phone(AccountStore.Row row) { return cipher.decrypt(row.phoneCipher(), PHONE_PURPOSE); }

    private String phoneHash(String phone) { return cipher.fingerprint(phone, PHONE_PURPOSE); }

    private static void requirePassword(String password, String username, String phone) {
        if (password == null || password.codePointCount(0, password.length()) < 8) throw invalid("密码至少 8 个字符");
        if (password.getBytes(StandardCharsets.UTF_8).length > 72) throw invalid("密码过长，不能超过 72 字节");
        if (password.equalsIgnoreCase(username) || password.equals(phone)) throw invalid("密码不能与用户名或手机号相同");
    }

    private static AdminException invalid(String message) { return new AdminException("INVALID_INPUT", message); }
    private static AdminException taken(String message) { return new AdminException("ALREADY_USED", message); }
    private static AdminException tooMany(String message) { return new AdminException("TOO_MANY_REQUESTS", message); }
}

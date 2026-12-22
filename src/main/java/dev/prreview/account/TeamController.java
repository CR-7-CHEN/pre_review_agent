package dev.prreview.account;

import dev.prreview.admin.*;
import dev.prreview.space.*;
import dev.prreview.storage.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.time.Duration;
import java.util.*;

/** 团队成员和邀请码，只对团队空间的管理员开放（见 AdminSecurity）。 */
@RestController
@RequestMapping("/api/admin/team")
public class TeamController {
    private static final Duration INVITE_LIFETIME = Duration.ofDays(7);
    private static final int MAX_INVITES = 50;
    /** 32 个不易看错的字符，16 位共 80 比特。 */
    private static final String INVITE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    public record Member(int id, String username, String phone, String role, boolean active, long joinedAt, boolean self) {}
    /** deployer 是首个空间里由环境变量管理的管理员，不在成员表中。 */
    public record View(String teamName, String deployer, boolean canDissolve, List<Member> members, List<AccountStore.Invite> invites) {}
    public record RoleInput(AccountStore.Role role) {}

    private final AccountService accounts;
    private final SpaceRegistry spaces;
    private final String deployer;

    public TeamController(AccountService accounts, SpaceRegistry spaces, org.springframework.core.env.Environment env) {
        this.accounts = accounts;
        this.spaces = spaces;
        deployer = env.getProperty("APP_ADMIN_USERNAME", "");
    }

    @GetMapping
    View view(@AuthenticationPrincipal SpacePrincipal principal) {
        int space = team(principal);
        var rows = accounts.store().members(space);
        Integer self = principal instanceof AccountPrincipal account ? account.accountId() : null;
        long admins = rows.stream().filter(row -> row.role() == AccountStore.Role.ADMIN && row.active()).count();
        boolean first = space == DatabaseStore.FIRST_SPACE;
        return new View(row(space).name(), first ? deployer : null, !first && admins == 1,
            rows.stream().map(row -> new Member(row.id(), row.username(), accounts.maskedPhone(row), row.role().name(), row.active(),
                row.createdAtMs(), self != null && self == row.id())).toList(),
            accounts.store().invites(space));
    }

    @PostMapping("/invites")
    ResponseEntity<Map<String, Object>> invite(@AuthenticationPrincipal SpacePrincipal principal) {
        int space = team(principal);
        String code = AccountService.randomText(INVITE_ALPHABET, 16);
        long expiresAt = System.currentTimeMillis() + INVITE_LIFETIME.toMillis();
        if (!accounts.store().createInvite(space, accounts.inviteHash(code), principal.getUsername(), expiresAt, MAX_INVITES))
            throw invalid("未使用的邀请码已达 " + MAX_INVITES + " 个，请先撤销不用的");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(Map.of("code", String.join("-", code.split("(?<=\\G.{4})")), "expiresAt", expiresAt));
    }

    @DeleteMapping("/invites/{id}")
    Map<String, Boolean> revoke(@PathVariable int id, @AuthenticationPrincipal SpacePrincipal principal) {
        if (!accounts.store().revokeInvite(team(principal), id)) throw new AdminException("NOT_FOUND", "邀请码已使用、过期或撤销");
        return Map.of("ok", true);
    }

    @PutMapping("/members/{id}/role")
    Map<String, Boolean> role(@PathVariable int id, @RequestBody RoleInput input, @AuthenticationPrincipal SpacePrincipal principal) {
        if (input.role() == null) throw invalid("请指定角色");
        return done(accounts.store().setRole(team(principal), id, input.role()));
    }

    @DeleteMapping("/members/{id}")
    Map<String, Boolean> remove(@PathVariable int id, @AuthenticationPrincipal SpacePrincipal principal) {
        if (principal instanceof AccountPrincipal account && account.accountId() == id) throw invalid("不能移除自己，请使用注销账号");
        return done(accounts.store().removeMember(team(principal), id));
    }

    @PostMapping("/members/{id}/reset-password")
    ResponseEntity<Map<String, String>> reset(@PathVariable int id, @AuthenticationPrincipal SpacePrincipal principal) {
        int space = team(principal);
        var member = accounts.store().find(id).filter(row -> row.spaceId() == space)
            .orElseThrow(() -> new AdminException("NOT_FOUND", "成员不存在"));
        if (member.role() != AccountStore.Role.MEMBER) throw invalid("管理员的密码由平台运维重置");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("temporaryPassword", accounts.issueTemporaryPassword(member)));
    }

    @DeleteMapping
    Map<String, Boolean> dissolve(@RequestBody AccountController.PasswordInput input, @AuthenticationPrincipal SpacePrincipal principal,
                                  HttpServletRequest request) {
        if (!(principal instanceof AccountPrincipal account)) throw invalid("该空间不能解散");
        accounts.dissolveTeam(account, input.currentPassword());
        request.getSession().invalidate();
        return Map.of("ok", true);
    }

    private int team(SpacePrincipal principal) {
        accounts.store();
        if (row(principal.spaceId()).type() != SpaceStore.Type.TEAM) throw new AdminException("NOT_FOUND", "个人空间没有成员管理");
        return principal.spaceId();
    }

    private SpaceStore.Row row(int space) {
        return spaces.first().db().spaces().find(space).orElseThrow(() -> new AdminException("NOT_FOUND", "空间不存在"));
    }

    private static Map<String, Boolean> done(AccountStore.Change change) {
        return switch (change) {
            case DONE -> Map.of("ok", true);
            case LAST_ADMIN -> throw new AdminException("LAST_ADMIN", "团队至少要保留一名管理员");
            default -> throw new AdminException("NOT_FOUND", "成员不存在");
        };
    }

    private static AdminException invalid(String message) { return new AdminException("INVALID_INPUT", message); }

    @ExceptionHandler(AdminException.class)
    ResponseEntity<ProbeResult> rejected(AdminException e) { return AccountController.response(e); }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<ProbeResult> malformed() { return AccountController.badRequest(); }
}

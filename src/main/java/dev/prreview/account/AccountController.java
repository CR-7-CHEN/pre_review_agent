package dev.prreview.account;

import dev.prreview.admin.*;
import jakarta.servlet.http.*;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.io.IOException;
import java.util.Map;

@RestController
public class AccountController {
    private final AccountService accounts;
    private final LoginSessions sessions;

    public AccountController(AccountService accounts, LoginSessions sessions) {
        this.accounts = accounts;
        this.sessions = sessions;
    }

    public record PasswordInput(String currentPassword, String newPassword) {
        @Override public String toString() { return "PasswordInput[redacted]"; }
    }
    public record StatusInput(Boolean active) {}

    @GetMapping("/api/auth/options")
    Map<String, Boolean> options() { return Map.of("registration", accounts.registrationOpen(), "accounts", accounts.enabled()); }

    @PostMapping("/api/auth/register")
    Map<String, Boolean> register(@RequestBody RegisterInput input, HttpServletRequest request, HttpServletResponse response) {
        sessions.start(accounts.register(input, request.getRemoteAddr()), request, response);
        return Map.of("ok", true);
    }

    @PostMapping("/api/auth/password")
    Map<String, Boolean> password(@RequestBody PasswordInput input, @AuthenticationPrincipal Object principal,
                                  HttpServletRequest request, HttpServletResponse response) {
        sessions.start(accounts.changePassword(registered(principal), input.currentPassword(), input.newPassword()), request, response);
        return Map.of("ok", true);
    }

    @DeleteMapping("/api/auth/account")
    Map<String, Boolean> delete(@RequestBody PasswordInput input, @AuthenticationPrincipal Object principal, HttpServletRequest request) {
        accounts.deleteOwn(registered(principal), input.currentPassword());
        request.getSession().invalidate();
        return Map.of("ok", true);
    }

    @GetMapping("/api/admin/operator/accounts")
    AccountService.PageView accounts(@RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "10") int size,
                                     @RequestParam(defaultValue = "") String keyword) {
        return accounts.page(page, size, keyword);
    }

    @PostMapping("/api/admin/operator/accounts/{id}/reset-password")
    Map<String, String> reset(@PathVariable int id) { return Map.of("temporaryPassword", accounts.resetPassword(id)); }

    @PutMapping("/api/admin/operator/accounts/{id}/status")
    Map<String, Boolean> accountStatus(@PathVariable int id, @RequestBody StatusInput input) {
        accounts.setActive(id, required(input));
        return Map.of("ok", true);
    }

    @PutMapping("/api/admin/operator/spaces/{id}/status")
    Map<String, Boolean> spaceStatus(@PathVariable int id, @RequestBody StatusInput input) throws IOException {
        accounts.setSpaceActive(id, required(input));
        return Map.of("ok", true);
    }

    private static boolean required(StatusInput input) {
        if (input.active() == null) throw new AdminException("INVALID_INPUT", "请指定状态");
        return input.active();
    }

    private static AccountPrincipal registered(Object principal) {
        if (principal instanceof AccountPrincipal account) return account;
        throw new AdminException("DEPLOYER_ACCOUNT", "该账号由部署者通过环境变量管理，不能在页面修改");
    }

    @ExceptionHandler(AdminException.class)
    ResponseEntity<ProbeResult> rejected(AdminException e) { return response(e); }

    static ResponseEntity<ProbeResult> response(AdminException e) {
        int status = switch (e.code()) {
            case "REGISTRATION_CLOSED" -> 403;
            case "NOT_FOUND" -> 404;
            case "ALREADY_USED", "LAST_ADMIN" -> 409;
            case "TOO_MANY_REQUESTS" -> 429;
            default -> 400;
        };
        return ResponseEntity.status(status).body(ProbeResult.failure(e.code(), e.getMessage()));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<ProbeResult> malformed() { return badRequest(); }

    static ResponseEntity<ProbeResult> badRequest() { return ResponseEntity.badRequest().body(ProbeResult.failure("INVALID_REQUEST", "请求格式错误")); }
}

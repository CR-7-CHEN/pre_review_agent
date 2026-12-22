package dev.prreview.admin;
import org.springframework.security.authentication.*;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.authentication.WebAuthenticationDetails;
import java.time.*;
import java.util.function.UnaryOperator;

/** 同一账号加同一 IP、同一 IP 各自限制失败次数，一个人输错密码不影响别人。 */
final class LoginThrottle implements AuthenticationProvider {
    private final DaoAuthenticationProvider provider;
    private final UnaryOperator<String> accountKey;
    private final AttemptWindow accounts,addresses;
    /** @param accountKey 把登录名换成账号标识，手机号和用户名登录同一账号时合并计数 */
    LoginThrottle(DaoAuthenticationProvider provider,UnaryOperator<String> accountKey,Clock clock) {
        this.provider=provider; this.accountKey=accountKey;
        Duration minutes=Duration.ofMinutes(5);
        accounts=new AttemptWindow(5,minutes,minutes,clock); addresses=new AttemptWindow(20,minutes,minutes,clock);
    }
    @Override public Authentication authenticate(Authentication authentication) {
        String address=authentication.getDetails() instanceof WebAuthenticationDetails details?details.getRemoteAddress():"";
        String account=accountKey.apply(authentication.getName())+"@"+address;
        if(!addresses.tryAcquire(address)) throw new LockedException("temporarily locked");
        if(!accounts.tryAcquire(account)) { addresses.release(address); throw new LockedException("temporarily locked"); }
        try {
            Authentication verified=provider.authenticate(authentication);
            accounts.reset(account); addresses.release(address);
            return verified;
        } catch(BadCredentialsException e) {
            accounts.failed(account); addresses.failed(address);
            throw e;
        } catch(RuntimeException e) {
            accounts.release(account); addresses.release(address);
            throw e;
        }
    }
    void reset() { accounts.clear(); addresses.clear(); }
    @Override public boolean supports(Class<?> authentication) { return provider.supports(authentication); }
}

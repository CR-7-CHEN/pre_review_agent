package dev.prreview.admin;
import org.springframework.security.authentication.*;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.core.Authentication;
import java.time.*;
import java.util.ArrayDeque;

final class LoginThrottle implements AuthenticationProvider {
    private final DaoAuthenticationProvider provider;
    private final Clock clock;
    private final ArrayDeque<Instant> failures=new ArrayDeque<>();
    private Instant lockedUntil=Instant.MIN;
    LoginThrottle(DaoAuthenticationProvider provider,Clock clock) { this.provider=provider; this.clock=clock; }
    @Override public synchronized Authentication authenticate(Authentication authentication) {
        Instant now=clock.instant();
        if(now.isBefore(lockedUntil)) throw new LockedException("temporarily locked");
        while(!failures.isEmpty() && !failures.peekFirst().isAfter(now.minus(Duration.ofMinutes(5)))) failures.removeFirst();
        try {
            Authentication verified=provider.authenticate(authentication);
            success(); return verified;
        } catch(BadCredentialsException e) {
            failures.addLast(now);
            if(failures.size()>=5) { lockedUntil=now.plus(Duration.ofMinutes(5)); failures.clear(); }
            throw e;
        }
    }
    synchronized void success() { failures.clear(); lockedUntil=Instant.MIN; }
    @Override public boolean supports(Class<?> authentication) { return provider.supports(authentication); }
}

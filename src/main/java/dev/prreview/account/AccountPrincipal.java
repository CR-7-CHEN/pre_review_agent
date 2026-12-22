package dev.prreview.account;

import dev.prreview.space.SpacePrincipal;
import dev.prreview.storage.AccountStore;
import org.springframework.security.core.authority.AuthorityUtils;

/** 注册账号的登录身份，记下登录时的凭据版本，用来判断这次登录是否已被改密、重置或停用作废。 */
public final class AccountPrincipal extends SpacePrincipal {
    private final int accountId, credentialVersion;
    private final boolean mustChangePassword, team;
    private final String spaceName;
    private final AccountStore.Role role;

    AccountPrincipal(AccountStore.Row account) {
        super(account.username(), account.passwordHash(), account.active() && account.spaceActive(),
            AuthorityUtils.createAuthorityList("ROLE_" + account.role().name()), account.spaceId());
        accountId = account.id();
        credentialVersion = account.credentialVersion();
        mustChangePassword = account.mustChangePassword();
        team = account.spaceType() == dev.prreview.storage.SpaceStore.Type.TEAM;
        spaceName = account.spaceName();
        role = account.role();
    }

    public int accountId() { return accountId; }
    public int credentialVersion() { return credentialVersion; }
    public boolean mustChangePassword() { return mustChangePassword; }
    public boolean team() { return team; }
    public String spaceName() { return spaceName; }
    public AccountStore.Role role() { return role; }
}

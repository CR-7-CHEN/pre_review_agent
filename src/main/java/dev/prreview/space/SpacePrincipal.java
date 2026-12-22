package dev.prreview.space;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.userdetails.User;

import java.util.Collection;

/** 登录身份，带所属空间。没有空间的身份一律不能访问管理接口。 */
public class SpacePrincipal extends User {
    private final int spaceId;

    public SpacePrincipal(String username, String passwordHash, Collection<? extends GrantedAuthority> authorities, int spaceId) {
        this(username, passwordHash, true, authorities, spaceId);
    }

    protected SpacePrincipal(String username, String passwordHash, boolean enabled, Collection<? extends GrantedAuthority> authorities, int spaceId) {
        super(username, passwordHash, enabled, true, true, true, authorities);
        this.spaceId = spaceId;
    }

    public int spaceId() { return spaceId; }
}

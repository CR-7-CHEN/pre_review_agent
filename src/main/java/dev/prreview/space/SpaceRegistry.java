package dev.prreview.space;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.admin.*;
import dev.prreview.agent.RuleWorkspace;
import dev.prreview.notify.NotificationService;
import dev.prreview.outbound.OutboundGuard;
import dev.prreview.platform.*;
import dev.prreview.review.*;
import dev.prreview.storage.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * 空间入口。首个空间就是容器里原有的那套服务，其他空间在第一次用到时创建。
 * 未启用数据库时只有首个空间。
 */
@Component
public class SpaceRegistry {
    private static final java.util.regex.Pattern WEBHOOK_KEY = java.util.regex.Pattern.compile("[0-9a-f]{32}");

    private final Space first;
    private final ObjectMapper mapper;
    private final SecretCipher cipher;
    private final SpaceStore store;
    private final OutboundGuard outbound;
    private final Map<Integer, Space> loaded = new HashMap<>();

    @Autowired
    public SpaceRegistry(Policy policy, SettingsService settings, RuleWorkspace rules, Archive archive, PlatformOnboarding onboarding,
                         NotificationService notifications, ReviewService reviews, PrStateSyncService prStates,
                         ObjectMapper mapper, Environment env, ObjectProvider<DatabaseStore> dbProvider) {
        this(new Space(DatabaseStore.FIRST_SPACE, policy, dbProvider.getIfAvailable(), settings, rules, archive, onboarding,
            notifications, reviews, prStates), mapper, new SecretCipher(env.getProperty("APP_MASTER_KEY")),
            OutboundGuard.restricted(env.getProperty("APP_OUTBOUND_ALLOWED_HOSTS", "")));
    }

    public SpaceRegistry(Space first, ObjectMapper mapper, SecretCipher cipher, OutboundGuard outbound) {
        this.outbound = outbound;
        this.first = first;
        this.mapper = mapper;
        this.cipher = cipher;
        this.store = first.db() == null ? null : first.db().spaces();
    }

    public Space first() { return first; }

    public Space get(int id) {
        if (id == first.id()) return first;
        synchronized (loaded) {
            Space space = loaded.get(id);
            if (space == null) {
                if (store == null || store.find(id).isEmpty()) throw new IllegalArgumentException("空间不存在");
                space = open(id);
                loaded.put(id, space);
            }
            return space;
        }
    }

    /** 当前登录者的空间；身份不带空间或空间已停用时拒绝访问。 */
    public Space current() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof SpacePrincipal principal))
            throw new AccessDeniedException("登录身份不属于任何空间");
        if (!isActive(principal.spaceId())) throw new AccessDeniedException("空间已停用");
        return get(principal.spaceId());
    }

    public boolean isActive(int id) {
        return id == first.id() || store != null && store.find(id).map(SpaceStore.Row::active).orElse(false);
    }

    public boolean exists(int id) { return id == first.id() || store != null && store.find(id).isPresent(); }

    public Optional<Space> activeByWebhookKey(String key) {
        if (store == null || key == null || !WEBHOOK_KEY.matcher(key).matches()) return Optional.empty();
        return store.findByWebhookKey(key).filter(SpaceStore.Row::active).map(row -> get(row.id()));
    }

    /** 首个空间返回 null，继续使用不带标识的旧地址。 */
    public String webhookKey(Space space) {
        return space.first() ? null : store.find(space.id()).orElseThrow().webhookKey();
    }

    /** 除首个空间外，启动时需要恢复任务或补发通知的空间。 */
    public List<Integer> othersWithWork() {
        return store == null ? List.of() : store.activeWithWork().stream().filter(id -> id != first.id()).toList();
    }

    public Space create(String name, SpaceStore.Type type) {
        if (store == null) throw new IllegalStateException("多空间需要启用数据库");
        return get(store.create(name, type).id());
    }

    public void setActive(int id, boolean active) {
        if (id == first.id()) throw new IllegalArgumentException("首个空间不能停用");
        if (store == null) throw new IllegalArgumentException("空间不存在");
        store.setActive(id, active);
    }

    /** 已注销、数据还没清除完的空间。 */
    public List<Integer> deleted() { return store == null ? List.of() : store.deleted(); }

    /** 清除已注销空间的数据库记录和运行目录；调用方保证它没有正在运行的任务。 */
    public void purge(int id) throws IOException {
        if (id == first.id() || store == null) throw new IllegalArgumentException("空间不能清除");
        synchronized (loaded) {
            loaded.remove(id);
            Path directory = first.policy().data.resolve("spaces").resolve(Integer.toString(id));
            if (Files.exists(directory)) org.springframework.util.FileSystemUtils.deleteRecursively(directory);
            first.db().forSpace(id).deleteSpaceData();
        }
    }

    private Space open(int id) {
        try {
            Path directory = first.policy().data.resolve("spaces").resolve(Integer.toString(id));
            Policy policy = first.policy().withData(directory);
            DatabaseStore db = first.db().forSpace(id);
            SecretCipher scoped = cipher.forSpace(id);
            var settings = SettingsService.forSpace(directory, scoped, mapper, db, outbound);
            var rules = new RuleWorkspace(directory, db);
            var archive = new Archive(policy, mapper, db);
            var notifications = new NotificationService(mapper, settings);
            var platform = new PlatformRouter(GitHubClient.forSpace(mapper, settings, id), GitLabClient.forSpace(mapper, settings, id));
            var reviews = new ReviewService(policy, platform, settings, notifications, archive, mapper, scoped, rules, db);
            return new Space(id, policy, db, settings, rules, archive, new PlatformOnboarding(settings, mapper), notifications,
                reviews, first.prStates().forSpace(archive, platform));
        } catch (Exception e) {
            throw new IllegalStateException("空间初始化失败", e);
        }
    }
}

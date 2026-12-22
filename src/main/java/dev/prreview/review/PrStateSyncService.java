package dev.prreview.review;

import dev.prreview.platform.Platform;
import dev.prreview.platform.PlatformClient;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

@Component
public class PrStateSyncService {
    private static final Logger LOG = LoggerFactory.getLogger(PrStateSyncService.class);
    private static final String DUMMY_HEAD = "0".repeat(40);
    private static final int MAX_STARTUP_SYNC = 100;
    private static final int MAX_PAGE_SYNC = 20;
    private static final long PAGE_BUDGET_MS = 4000L;

    private final Archive archive;
    private final PlatformClient platform;
    private final Clock clock;
    private final Duration cooldown;
    private final ExecutorService executor;
    private final ConcurrentHashMap<String, Instant> lastSynced = new ConcurrentHashMap<>();

    @Autowired
    public PrStateSyncService(Archive archive, PlatformClient platform) {
        this(archive, platform, Clock.systemUTC(), Duration.ofSeconds(30));
    }

    PrStateSyncService(Archive archive, PlatformClient platform, Clock clock, Duration cooldown) {
        this(archive, platform, clock, cooldown, Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "pr-state-sync");
            t.setDaemon(true);
            return t;
        }));
    }

    private PrStateSyncService(Archive archive, PlatformClient platform, Clock clock, Duration cooldown, ExecutorService executor) {
        this.archive = archive;
        this.platform = platform;
        this.clock = clock;
        this.cooldown = cooldown;
        this.executor = executor;
    }

    /** 其他空间的同步服务：数据和平台连接各用各的，只共用后台线程。 */
    public PrStateSyncService forSpace(Archive archive, PlatformClient platform) {
        return new PrStateSyncService(archive, platform, clock, cooldown, executor);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void scheduleStartupSync() {
        executor.submit(this::syncPending);
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }

    public int syncPending() {
        try {
            Map<String, String> known = archive.prStates();
            Map<String, Pull> pending = new LinkedHashMap<>();
            for (Archive.Record record : archive.list()) {
                if ("CANCELLED".equals(record.status())) continue;
                String key = Archive.prKey(record);
                if (pending.containsKey(key)) continue;
                String current = known.get(key);
                if (current != null && !"OPEN".equals(current)) continue;
                Pull pull = toPull(record.platform(), record.gitlabOrigin(), record.repository(), record.number(), record.head());
                if (pull != null) pending.put(key, pull);
                if (pending.size() >= MAX_STARTUP_SYNC) break;
            }
            int updated = 0;
            for (Pull pull : pending.values()) {
                if (Thread.currentThread().isInterrupted()) break;
                if (syncOne(pull, false).isPresent()) updated++;
            }
            if (updated > 0) {
                LOG.info("启动同步完成：已更新 {} 个 PR/MR 的开闭状态", updated);
            }
            return updated;
        } catch (Exception e) {
            LOG.debug("启动同步 PR 状态跳过：{}", e.getMessage());
            return 0;
        }
    }

    public void syncPageItems(List<Map<String, Object>> items) {
        if (items == null || items.isEmpty()) return;
        Map<String, Pull> distinct = new LinkedHashMap<>();
        for (Map<String, Object> item : items) {
            String platformName = stringValue(item.get("platform"));
            String gitlabOrigin = stringValue(item.get("gitlabOrigin"));
            String repo = stringValue(item.get("repository"));
            int number = intValue(item.get("number"));
            String head = stringValue(item.get("head"));
            if (repo == null || number <= 0) continue;
            String key = Archive.prKey(platformName, gitlabOrigin, repo, number);
            if (distinct.containsKey(key)) continue;
            Pull pull = toPull(platformName, gitlabOrigin, repo, number, head);
            if (pull != null) distinct.put(key, pull);
            if (distinct.size() >= MAX_PAGE_SYNC) break;
        }
        if (distinct.isEmpty()) return;

        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PAGE_BUDGET_MS);
        Map<String, String> refreshed = new HashMap<>();
        for (var entry : distinct.entrySet()) {
            if (System.nanoTime() >= deadline) break;
            syncOne(entry.getValue(), true).ifPresent(state -> refreshed.put(entry.getKey(), state));
        }
        if (refreshed.isEmpty()) return;
        for (Map<String, Object> item : items) {
            String key = Archive.prKey(
                stringValue(item.get("platform")),
                stringValue(item.get("gitlabOrigin")),
                stringValue(item.get("repository")),
                intValue(item.get("number")));
            String state = refreshed.get(key);
            if (state != null) item.put("prState", state);
        }
    }

    Optional<String> syncOne(Pull pull, boolean respectCooldown) {
        String key = Archive.prKey(pull);
        Instant now = clock.instant();
        if (respectCooldown && cooldown != null && !cooldown.isZero() && !cooldown.isNegative()) {
            Instant prev = lastSynced.get(key);
            if (prev != null && Duration.between(prev, now).compareTo(cooldown) < 0) {
                return Optional.empty();
            }
        }
        try {
            PlatformClient.Info info = platform.info(pull);
            boolean closed = !info.open();
            archive.setPrState(pull, closed);
            lastSynced.put(key, clock.instant());
            return Optional.of(closed ? "CLOSED" : "OPEN");
        } catch (Exception e) {
            LOG.debug("同步 PR 状态失败 ({}): {}", key, e.getMessage());
            return Optional.empty();
        }
    }

    private static Pull toPull(String platformName, String gitlabOrigin, String repo, int number, String head) {
        if (repo == null || repo.isBlank() || number <= 0) return null;
        Platform platform = "GITLAB".equalsIgnoreCase(platformName) ? Platform.GITLAB : Platform.GITHUB;
        String safeHead = head != null && head.matches("[a-f0-9]{40}") ? head : DUMMY_HEAD;
        try {
            return new Pull(platform, repo, number, safeHead, platform == Platform.GITLAB ? gitlabOrigin : null);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String stringValue(Object v) {
        return v instanceof String s && !s.isBlank() ? s : null;
    }

    private static int intValue(Object v) {
        return v instanceof Number n ? n.intValue() : 0;
    }
}

package dev.prreview.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.platform.Platform;
import dev.prreview.platform.PlatformClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class PrStateSyncServiceTest {
    @TempDir Path dir;
    Archive archive;
    PlatformClient platform;
    MutableClock clock;
    PrStateSyncService syncService;
    RecordController controller;

    static final class MutableClock extends Clock {
        final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-18T09:00:00Z"));
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now.get(); }
        void advance(Duration d) { now.set(now.get().plus(d)); }
    }

    @BeforeEach
    void setup() throws Exception {
        var policy = new Policy(new MockEnvironment()
            .withProperty("APP_DATA_DIR", dir.toString())
            .withProperty("GITHUB_TOKEN", "fixture")
            .withProperty("GITHUB_WEBHOOK_SECRET", "fixture"));
        archive = new Archive(policy, new ObjectMapper());
        platform = mock(PlatformClient.class);
        clock = new MutableClock();
        syncService = new PrStateSyncService(archive, platform, clock, Duration.ofSeconds(30));
        controller = new RecordController(archive, null, syncService);
    }

    private static PlatformClient.Info info(Pull pull, boolean open) {
        return new PlatformClient.Info(pull, "b".repeat(40), "title", "", "feat", "main", open, false, false);
    }

    private void saveRecord(String repo, int number, String startedAt) throws Exception {
        archive.record(new Archive.Record(UUID.randomUUID().toString(), repo, number, "a".repeat(40), "SUCCESS",
            startedAt, 1000, 1, 0, "", List.of(), List.of(), Map.of(), List.of(), "GITHUB", null, "feat", "main"));
    }

    @Test
    void startupSyncBackfillsUnknownAndOpenPrsAndSkipsAlreadyClosed() throws Exception {
        saveRecord("owner/repo", 1, "2026-12-18T01:00:00Z");
        saveRecord("owner/repo", 2, "2026-12-18T02:00:00Z");
        saveRecord("owner/repo", 3, "2026-12-18T03:00:00Z");
        archive.setPrState(new Pull(Platform.GITHUB, "owner/repo", 2, "a".repeat(40)), false);
        archive.setPrState(new Pull(Platform.GITHUB, "owner/repo", 3, "a".repeat(40)), true);

        when(platform.info(any())).thenAnswer(inv -> {
            Pull p = inv.getArgument(0);
            if (p.number() == 1) return info(p, false);
            if (p.number() == 2) return info(p, true);
            throw new AssertionError("Should not query already-closed PR #" + p.number());
        });

        int updated = syncService.syncPending();
        assertThat(updated).isEqualTo(2);
        assertThat(archive.prStates())
            .containsEntry("owner/repo#1", "CLOSED")
            .containsEntry("owner/repo#2", "OPEN")
            .containsEntry("owner/repo#3", "CLOSED");
        verify(platform, times(2)).info(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void manualRefreshSyncUpdatesPageItemsRespectsCooldownAndSurvivesErrors() throws Exception {
        saveRecord("owner/repo", 10, "2026-12-18T05:00:00Z");
        saveRecord("owner/repo", 11, "2026-12-18T04:00:00Z");

        AtomicReference<Boolean> pr10Open = new AtomicReference<>(false);
        when(platform.info(any())).thenAnswer(inv -> {
            Pull p = inv.getArgument(0);
            if (p.number() == 10) return info(p, pr10Open.get());
            throw new PlatformClient.PlatformException("网络超时");
        });

        // sync=false 不触发远端查询
        var initial = (List<Map<String, Object>>) controller.list(1, 10, "ALL", "", false).get("items");
        assertThat(initial).extracting(r -> r.get("number") + ":" + r.get("prState"))
            .containsExactly("10:OPEN", "11:OPEN");
        verifyNoInteractions(platform);

        // sync=true 实时更新 #10 为 CLOSED，#11 查询失败不阻塞响应
        var refreshed = (List<Map<String, Object>>) controller.list(1, 10, "ALL", "", true).get("items");
        assertThat(refreshed).extracting(r -> r.get("number") + ":" + r.get("prState"))
            .containsExactly("10:CLOSED", "11:OPEN");
        assertThat(archive.prStates()).containsEntry("owner/repo#10", "CLOSED");

        // 冷却期内再次刷新不重复请求 #10
        pr10Open.set(true);
        var withinCooldown = (List<Map<String, Object>>) controller.list(1, 10, "ALL", "", true).get("items");
        assertThat(withinCooldown.get(0)).containsEntry("prState", "CLOSED");

        // 超过冷却期后，重新打开的 PR 会同步回 OPEN
        clock.advance(Duration.ofSeconds(31));
        var afterCooldown = (List<Map<String, Object>>) controller.list(1, 10, "ALL", "", true).get("items");
        assertThat(afterCooldown.get(0)).containsEntry("prState", "OPEN");
        assertThat(archive.prStates()).containsEntry("owner/repo#10", "OPEN");
    }
}

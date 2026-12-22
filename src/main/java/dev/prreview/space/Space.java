package dev.prreview.space;

import dev.prreview.admin.PlatformOnboarding;
import dev.prreview.admin.SettingsService;
import dev.prreview.agent.RuleWorkspace;
import dev.prreview.notify.NotificationService;
import dev.prreview.review.*;
import dev.prreview.storage.DatabaseStore;

/** 一个空间的全部服务。每个空间各有一套实例，数据目录和数据库访问都已限定到自己。 */
public record Space(int id, Policy policy, DatabaseStore db, SettingsService settings, RuleWorkspace rules, Archive archive,
                    PlatformOnboarding onboarding, NotificationService notifications, ReviewService reviews,
                    PrStateSyncService prStates) {
    public boolean first() { return id == DatabaseStore.FIRST_SPACE; }
}

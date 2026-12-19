package dev.prreview.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.prreview.admin.*;
import dev.prreview.agent.*;
import dev.prreview.finding.FindingFilter;
import dev.prreview.notify.*;
import dev.prreview.platform.Platform;
import dev.prreview.review.*;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

class DatabaseStoreTest {
    @TempDir Path dir;
    final ObjectMapper mapper = new ObjectMapper();
    final String masterKey = Base64.getEncoder().encodeToString(new byte[32]);

    private HikariDataSource openH2Mysql(String name) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl("jdbc:h2:mem:" + name + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        cfg.setUsername("sa");
        cfg.setPassword("");
        return new HikariDataSource(cfg);
    }

    @Test void schemaIsIdempotentAndAllSevenStoresOperateAgainstDatabase() throws Exception {
        try (HikariDataSource ds = openH2Mysql("db_all_" + UUID.randomUUID().toString().replace("-", ""))) {
            DatabaseStore db = new DatabaseStore(ds, mapper);
            db.initializeSchema();
            db.initializeSchema(); // 幂等重复建表

            // 1. SettingsService (加密配置读写)
            var settings = new SettingsService(dir, masterKey, new JsonStore(mapper), mapper, db, "", "", "https://gitlab.com", "", "");
            settings.saveModel(new ModelInput("https://api.example.invalid/v1", "gpt-test", "sk-secret-value-9999"));
            settings.saveGithub(new GithubInput("ghp_db_token_1234", ""));
            assertThat(db.loadSettings()).isPresent().get().asString().doesNotContain("sk-secret-value-9999", "ghp_db_token_1234");
            var reloadedSettings = new SettingsService(dir, masterKey, new JsonStore(mapper), mapper, db, "", "", "https://gitlab.com", "", "");
            assertThat(reloadedSettings.modelSnapshot().apiKey()).isEqualTo("sk-secret-value-9999");
            assertThat(reloadedSettings.githubToken()).isEqualTo("ghp_db_token_1234");

            // 2. Archive: Reviews + Verifications + RuleStats + Sessions + Pruning
            var policy = new Policy(new MockEnvironment().withProperty("APP_DATA_DIR", dir.toString())
                .withProperty("GITHUB_TOKEN", "fixture").withProperty("GITHUB_WEBHOOK_SECRET", "fixture"));
            var archive = new Archive(policy, mapper, db);
            var controller = new RecordController(archive, org.mockito.Mockito.mock(JobQueue.class));

            String recentId = UUID.randomUUID().toString();
            String oldId = UUID.randomUUID().toString();
            var vConfirmed = new Verification(
                new Verification.Candidate("security", "R1", "P1", "src/Auth.java", 42, List.of(), "未校验输入", "String s = req;"),
                List.of(new Verification.Attempt("加判空", Verification.Check.PASS, Verification.Check.PASS, Verification.Check.PASS,
                    "确认存在", "第42行直接解引用", Verification.Status.CONFIRMED)),
                Verification.Status.CONFIRMED, 320L, true);
            var vRejected = new Verification(
                new Verification.Candidate("style", "R3", "P2", "src/Util.java", 10, List.of(), "命名建议", "int x = 1;"),
                List.of(new Verification.Attempt("改名", Verification.Check.FAIL, Verification.Check.PASS, Verification.Check.PASS,
                    "误报", "局部变量可接受", Verification.Status.REJECTED)),
                Verification.Status.REJECTED, 180L, false);

            var rRecent = new Archive.Record(recentId, "owner/api", 12, "a".repeat(40), "SUCCESS",
                Instant.now().toString(), 1500, 3, 1, "",
                List.of(new Archive.Issue("src/Auth.java", 42, List.of(), "R1", "P1", "未校验输入", "String s = req;")),
                List.of(), Map.of("R1", new FindingFilter.RuleStat(1, 0), "R3", new FindingFilter.RuleStat(0, 1)),
                List.of(), "GITHUB", null, "feat/mysql", "main", List.of(vConfirmed, vRejected));
            var rOld = new Archive.Record(oldId, "owner/legacy", 3, "b".repeat(40), "FAILED",
                Instant.now().minus(40, ChronoUnit.DAYS).toString(), 800, 1, 0, "超时",
                List.of(), List.of(), Map.of("R1", new FindingFilter.RuleStat(2, 1)),
                List.of(), "GITHUB", null, "fix/old", "main", List.of());
            var rCancelled = new Archive.Record(UUID.randomUUID().toString(), "owner/api", 12, "c".repeat(40), "CANCELLED",
                Instant.now().toString(), 100, 0, 0, "已取消",
                List.of(), List.of(), Map.of(), List.of(), "GITHUB", null, "feat/mysql", "main", List.of());

            archive.record(rRecent);
            archive.record(rOld);
            archive.record(rCancelled);

            assertThat(archive.record(recentId)).isPresent().get().satisfies(r -> {
                assertThat(r.sourceBranch()).isEqualTo("feat/mysql");
                assertThat(r.targetBranch()).isEqualTo("main");
                assertThat(r.verifications()).hasSize(2);
            });
            assertThat(archive.verification(recentId, 0)).isPresent().get().satisfies(v -> assertThat(v.status()).isEqualTo(Verification.Status.CONFIRMED));
            assertThat(archive.verification(recentId, 1)).isPresent().get().satisfies(v -> assertThat(v.status()).isEqualTo(Verification.Status.REJECTED));

            var allBeforePrune = controller.list(1, 10, "ALL", "");
            assertThat(allBeforePrune.get("total")).isEqualTo(2);
            var reviewPage = controller.list(1, 10, "SUCCESS", "feat/mysql");
            assertThat(reviewPage.get("total")).isEqualTo(1);
            @SuppressWarnings("unchecked")
            var reviewItems = (List<Map<String, Object>>) reviewPage.get("items");
            assertThat(reviewItems).singleElement().satisfies(item -> {
                assertThat(item.get("id")).isEqualTo(recentId);
                assertThat(item.get("verificationCount")).isEqualTo(2);
                assertThat(item.get("prState")).isEqualTo("OPEN");
            });

            Pull statePull = new Pull(Platform.GITHUB, "owner/api", 12, "a".repeat(40));
            archive.setPrState(statePull, true);
            @SuppressWarnings("unchecked")
            var closedItems = (List<Map<String, Object>>) controller.list(1, 10, "SUCCESS", "feat/mysql").get("items");
            assertThat(closedItems).singleElement().satisfies(item -> assertThat(item.get("prState")).isEqualTo("CLOSED"));
            assertThat(controller.detail(recentId).getBody().prState()).isEqualTo("CLOSED");

            var verifPage = controller.verifications(1, 10, "CONFIRMED", "Auth.java", recentId);
            assertThat(verifPage.get("total")).isEqualTo(1);
            @SuppressWarnings("unchecked")
            var verifCounts = (Map<String, Integer>) verifPage.get("counts");
            assertThat(verifCounts).containsEntry("CONFIRMED", 1);

            assertThat(archive.ruleStats().get("R1")).isEqualTo(new FindingFilter.RuleStat(3, 1));

            archive.prune(30);
            assertThat(archive.record(oldId)).isEmpty();
            assertThat(archive.record(recentId)).isPresent();
            assertThat(archive.ruleStats().get("R1")).isEqualTo(new FindingFilter.RuleStat(1, 0));

            // PR Session
            Pull pull = new Pull(Platform.GITHUB, "owner/api", 12, "a".repeat(40));
            Archive.Session session = new Archive.Session();
            session.head = pull.head();
            session.summaryId = 88L;
            archive.save(pull, session);
            assertThat(archive.load(pull).summaryId).isEqualTo(88L);
            archive.expire(pull);
            assertThat(archive.load(pull).summaryId).isNull();

            // 3. RuleWorkspace
            var rules = new RuleWorkspace(dir, db);
            assertThat(rules.list()).hasSize(10);
            assertThat(Files.exists(rules.subagentsDirectory().resolve("security.md"))).isTrue();
            var created = rules.create("# R11 自定义数据库规则\n禁止拼接 SQL");
            assertThat(created.id()).isEqualTo("R11");
            var updated = rules.update("R11", created.content(), "# R11 自定义数据库规则\n必须参数化查询");
            assertThat(updated.content()).contains("参数化查询");
            assertThatThrownBy(() -> rules.update("R11", "stale", "other")).isInstanceOf(RuleWorkspace.Conflict.class);
            rules.delete("R11", updated.content());
            assertThat(rules.list()).hasSize(10);

            // 4. OutcomeLedger (encrypted DB outbox)
            var cipher = new SecretCipher(masterKey);
            List<String> sent = new ArrayList<>();
            var notifService = new NotificationService((n, s, t) -> sent.add(t));
            var ledger = new OutcomeLedger(dir, cipher, new JsonStore(mapper), archive, notifService, mapper, db);
            ledger.commit(pull, null, rRecent, new NotificationSettings(NotificationSettings.Method.EMAIL, "a@example.invalid"), "评审完成", "通知正文");
            assertThat(sent).containsExactly("通知正文");
            assertThat(db.listOutboxOrdered()).isEmpty();

            // 5. EncryptedAgentStateStore (DB)
            var agentStore = new EncryptedAgentStateStore(dir.resolve("agent-state"), cipher, new JsonStore(mapper), db);
            var msg = Msg.builder().role(MsgRole.USER).textContent("secret-in-agent-state").build();
            agentStore.save("reviewer", "owner/api#12", "memory_messages", List.of(msg));
            assertThat(agentStore.exists("reviewer", "owner/api#12")).isTrue();
            assertThat(agentStore.listSessionIds("reviewer")).containsExactly("owner/api#12");
            assertThat(agentStore.getList("reviewer", "owner/api#12", "memory_messages", Msg.class))
                .singleElement().satisfies(m -> assertThat(m.getTextContent()).isEqualTo("secret-in-agent-state"));
            assertThat(db.loadAgentState("reviewer", "owner/api#12", "memory_messages")).isPresent().get().asString().doesNotContain("secret-in-agent-state");
            agentStore.delete("reviewer", "owner/api#12");
            assertThat(agentStore.exists("reviewer", "owner/api#12")).isFalse();
        }
    }

    @Test void migratorImportsAllSevenLocalCategoriesIdempotently() throws Exception {
        Path localDir = dir.resolve("legacy-data");
        var store = new JsonStore(mapper);
        var cipher = new SecretCipher(masterKey);

        // 准备本地 7 类文件
        var fileSettings = new SettingsService(localDir, masterKey, store);
        fileSettings.saveModel(new ModelInput("https://model.example.invalid/v1", "gpt-mig", "sk-migrate-1234"));
        fileSettings.saveGithub(new GithubInput("ghp_migrate_5678", ""));

        var fileRules = new RuleWorkspace(localDir);
        fileRules.create("# R11 本地迁移规则\n测试规则");

        var policy = new Policy(new MockEnvironment().withProperty("APP_DATA_DIR", localDir.toString())
            .withProperty("GITHUB_TOKEN", "fixture").withProperty("GITHUB_WEBHOOK_SECRET", "fixture"));
        var fileArchive = new Archive(policy, mapper);
        String rid = UUID.randomUUID().toString();
        var verification = new Verification(
            new Verification.Candidate("security", "R1", "P0", "Main.java", 8, List.of(), "问题", "code"),
            List.of(), Verification.Status.CONFIRMED, 50L, true);
        var rec = new Archive.Record(rid, "org/repo", 7, "c".repeat(40), "SUCCESS",
            "2026-12-17T08:00:00Z", 1200, 2, 1, "", List.of(), List.of(),
            Map.of("R1", new FindingFilter.RuleStat(1, 0)), List.of(), "GITHUB", null, "dev", "main", List.of(verification));
        fileArchive.record(rec);

        Pull pull = new Pull(Platform.GITHUB, "org/repo", 7, "c".repeat(40));
        fileArchive.setPrState(pull, true);
        Archive.Session s = new Archive.Session();
        s.head = pull.head();
        s.summaryId = 42L;
        fileArchive.save(pull, s);

        QueueState qs = new QueueState();
        qs.accept("deliv-1", pull, false, System.currentTimeMillis());
        store.write(localDir.resolve("queue.json"), qs);

        var outEntry = new OutcomeLedger.Entry(pull, null, rec,
            cipher.encrypt(mapper.writeValueAsString(new NotificationSettings(NotificationSettings.Method.NONE, "")), "notification:" + rid),
            "评审完成", null, cipher.encrypt("ok", "notification-text:" + rid));
        store.write(localDir.resolve("outbox").resolve(rid + ".json"), outEntry);

        var fileAgent = new EncryptedAgentStateStore(localDir.resolve("agent-state"), cipher, store);
        fileAgent.save("reviewer", "org/repo#7", "memory_messages",
            List.of(Msg.builder().role(MsgRole.USER).textContent("migrated-agent-msg").build()));

        try (HikariDataSource ds = openH2Mysql("db_mig_" + UUID.randomUUID().toString().replace("-", ""))) {
            DatabaseStore db = new DatabaseStore(ds, mapper);
            db.initializeSchema();

            var first = DataDirectoryMigrator.migrateIfPresent(localDir, db, mapper);
            assertThat(first.settingsMigrated()).isEqualTo(1);
            assertThat(first.rulesMigrated()).isGreaterThanOrEqualTo(13); // AGENTS.md + .last-rule-id + R1..R11 + subagents
            assertThat(first.reviewsMigrated()).isEqualTo(1);
            assertThat(first.sessionsMigrated()).isEqualTo(1);
            assertThat(first.queueMigrated()).isEqualTo(1);
            assertThat(first.outboxMigrated()).isEqualTo(1);
            assertThat(first.agentStatesMigrated()).isEqualTo(1);

            // 再次迁移必须幂等（0 新增）
            var second = DataDirectoryMigrator.migrateIfPresent(localDir, db, mapper);
            assertThat(second.total()).isEqualTo(0);

            // 验证从数据库读出的业务对象完整一致
            var dbSettings = new SettingsService(dir.resolve("empty"), masterKey, store, mapper, db, "", "", "https://gitlab.com", "", "");
            assertThat(dbSettings.modelSnapshot().apiKey()).isEqualTo("sk-migrate-1234");
            assertThat(dbSettings.githubToken()).isEqualTo("ghp_migrate_5678");

            var dbArchive = new Archive(new Policy(new MockEnvironment().withProperty("APP_DATA_DIR", dir.resolve("empty").toString())
                .withProperty("GITHUB_TOKEN", "fixture").withProperty("GITHUB_WEBHOOK_SECRET", "fixture")), mapper, db);
            assertThat(dbArchive.record(rid)).isPresent().get().satisfies(r -> assertThat(r.prState()).isEqualTo("CLOSED"));
            assertThat(dbArchive.verification(rid, 0)).isPresent();
            assertThat(dbArchive.load(pull).summaryId).isEqualTo(42L);

            var dbRules = new RuleWorkspace(dir.resolve("empty"), db);
            assertThat(dbRules.list()).extracting(RuleWorkspace.Rule::id).contains("R1", "R6", "R10", "R11");
        }
    }
}

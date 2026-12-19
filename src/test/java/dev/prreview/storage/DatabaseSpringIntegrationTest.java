package dev.prreview.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.admin.GithubInput;
import dev.prreview.admin.SettingsService;
import dev.prreview.agent.RuleWorkspace;
import dev.prreview.review.Archive;
import dev.prreview.review.JobQueue;
import dev.prreview.review.Policy;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DatabaseSpringIntegrationTest {
    static Path dataDir;
    static String masterKey = Base64.getEncoder().encodeToString(new byte[32]);
    static String migratedReviewId = UUID.randomUUID().toString();

    @Autowired DatabaseStore db;
    @Autowired SettingsService settings;
    @Autowired Archive archive;
    @Autowired RuleWorkspace rules;
    @Autowired JobQueue queue;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) throws Exception {
        dataDir = Files.createTempDirectory("pr-review-spring-db-");
        ObjectMapper mapper = new ObjectMapper();
        JsonStore store = new JsonStore(mapper);
        var localSettings = new SettingsService(dataDir, masterKey, store);
        localSettings.saveGithub(new GithubInput("ghp_spring_boot_mig_1234", ""));
        var localRules = new RuleWorkspace(dataDir);
        localRules.create("# R11 Spring 启动自动迁移规则\n测试规则");
        var localArchive = new Archive(new Policy(new MockEnvironment()
            .withProperty("APP_DATA_DIR", dataDir.toString())
            .withProperty("GITHUB_TOKEN", "fixture")
            .withProperty("GITHUB_WEBHOOK_SECRET", "fixture")), mapper);
        localArchive.record(new Archive.Record(migratedReviewId, "owner/spring", 5, "a".repeat(40), "SUCCESS",
            "2026-12-17T09:00:00Z", 900, 1, 0, "", List.of(), List.of()));

        String dbName = "spring_db_" + UUID.randomUUID().toString().replace("-", "");
        registry.add("APP_DATA_DIR", () -> dataDir.toString());
        registry.add("APP_MASTER_KEY", () -> masterKey);
        registry.add("APP_ADMIN_USERNAME", () -> "admin");
        registry.add("APP_ADMIN_PASSWORD", () -> "test-password-123");
        registry.add("DB_URL", () -> "jdbc:h2:mem:" + dbName + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        registry.add("DB_USERNAME", () -> "sa");
        registry.add("DB_PASSWORD", () -> "");
    }

    @AfterAll
    void cleanup() throws Exception {
        queue.stop();
        if (dataDir != null && Files.exists(dataDir)) {
            try (var walk = Files.walk(dataDir)) {
                for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
    }

    @Test void springContextBootsWithDatabaseAndAutoMigratesLocalData() throws Exception {
        assertThat(db).isNotNull();
        assertThat(settings.githubToken()).isEqualTo("ghp_spring_boot_mig_1234");
        assertThat(archive.record(migratedReviewId)).isPresent();
        assertThat(rules.list()).extracting(RuleWorkspace.Rule::id).contains("R1", "R6", "R10", "R11");
        assertThat(db.tableCounts()).containsEntry("app_settings", 1).containsEntry("review_records", 1);
    }
}

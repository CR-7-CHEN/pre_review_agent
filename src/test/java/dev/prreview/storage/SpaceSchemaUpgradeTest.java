package dev.prreview.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.finding.FindingFilter;
import dev.prreview.review.*;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

class SpaceSchemaUpgradeTest {
    final ObjectMapper mapper = new ObjectMapper();
    final String reviewId = UUID.randomUUID().toString();
    final Pull pull = new Pull("owner/repo", 7, "a".repeat(40));
    TestDatabase database;
    JdbcTemplate jdbc;
    DatabaseStore db;

    @BeforeEach void oldDatabase() throws Exception {
        database = new TestDatabase();
        jdbc = new JdbcTemplate(database.source());
        for (String statement : new ClassPathResource("db/schema-before-spaces.sql").getContentAsString(StandardCharsets.UTF_8).split(";"))
            if (!statement.isBlank()) jdbc.execute(statement);
        jdbc.update("INSERT INTO app_settings (id, payload) VALUES (1, '{}')");
        jdbc.update("INSERT INTO review_records (id, platform, repository, pr_number, head_sha, status, started_at, started_at_ms, duration_ms, " +
            "model_calls, finding_count, failure_text, findings_json, discarded_json, rule_stats_json, subagents_json) " +
            "VALUES (?, 'GITHUB', 'owner/repo', 7, ?, 'SUCCESS', '2026-12-01T00:00:00Z', 1, 1, 1, 0, '', '[]', '[]', '{}', '[]')", reviewId, "a".repeat(40));
        jdbc.update("INSERT INTO review_rule_stats VALUES (?, 'R1', 2, 1)", reviewId);
        jdbc.update("INSERT INTO pr_sessions (session_key, platform, repository, pr_number, payload_json) VALUES ('github:owner/repo#7','GITHUB','owner/repo',7,'{\"head\":\"old-head\"}')");
        jdbc.update("INSERT INTO pr_states (pr_key, pr_state) VALUES ('owner/repo#7','CLOSED')");
        jdbc.update("INSERT INTO review_rules (category, rule_key, content) VALUES ('RULE','R1','旧规则')");
        jdbc.update("INSERT INTO job_queue_state (id, payload_json) VALUES (1, '{}')");
        jdbc.update("INSERT INTO notification_outbox (record_id, started_at, payload_json) VALUES ('r1','2026-12-01T00:00:00Z','{\"x\":1}')");
        jdbc.update("INSERT INTO agent_states (user_id, session_id, state_key, payload) VALUES ('reviewer','s','k','cipher')");
        db = new DatabaseStore(database.source(), mapper);
    }

    @AfterEach void close() throws Exception { if (database != null) database.close(); }

    private void assertUpgraded() throws Exception {
        assertThat(db.loadSettings()).contains("{}");
        assertThat(db.findReview(reviewId)).isPresent();
        assertThat(db.pageReviews(1, 10, "ALL", "")).containsEntry("total", 1);
        assertThat(db.pageReviews(1, 10, "ALL", "owner/repo")).containsEntry("total", 1);
        assertThat(db.pageReviews(1, 10, "ALL", "owner_repo")).containsEntry("total", 0);
        assertThat(db.ruleStats()).containsEntry("R1", new FindingFilter.RuleStat(2, 1));
        assertThat(db.loadSession(pull).orElseThrow().head).isEqualTo("old-head");
        assertThat(db.loadPrState("owner/repo#7")).contains("CLOSED");
        assertThat(db.listRules("RULE")).containsEntry("R1", "旧规则");
        assertThat(db.loadQueueState()).contains("{}");
        assertThat(db.listOutboxOrdered()).hasSize(1);
        assertThat(db.loadAgentState("reviewer", "s", "k")).contains("cipher");

        // 同一个键在另一个空间里是另一条数据，首个空间不受影响
        DatabaseStore other = db.forSpace(2);
        assertThat(other.loadSettings()).isEmpty();
        assertThat(other.findReview(reviewId)).isEmpty();
        assertThat(other.reviewExists(reviewId)).isFalse();
        assertThat(other.listReviews()).isEmpty();
        assertThat(other.ruleStats()).isEmpty();
        assertThat(other.loadSession(pull)).isEmpty();
        assertThat(other.loadPrStates()).isEmpty();
        assertThat(other.listOutboxOrdered()).isEmpty();
        assertThat(other.hasAnyRules()).isFalse();
        other.setPrState("owner/repo#7", "OPEN");
        other.upsertRule("RULE", "R1", "新规则");
        other.saveAgentState("reviewer", "s", "k", "other");
        var session = new Archive.Session();
        session.head = "other-head";
        other.saveSession(pull, session);
        assertThat(db.loadPrState("owner/repo#7")).contains("CLOSED");
        assertThat(db.listRules("RULE")).containsEntry("R1", "旧规则");
        assertThat(db.loadAgentState("reviewer", "s", "k")).contains("cipher");
        assertThat(db.loadSession(pull).orElseThrow().head).isEqualTo("old-head");
        other.deleteSession(pull);
        other.deleteOutbox("r1");
        other.pruneReviewsBefore(Long.MAX_VALUE);
        assertThat(db.loadSession(pull)).isPresent();
        assertThat(db.listOutboxOrdered()).hasSize(1);
        assertThat(db.findReview(reviewId)).isPresent();
    }

    @Test void existingDataBecomesTheFirstSpaceAndRepeatedStartsChangeNothing() throws Exception {
        db.initializeSchema();
        var first = db.spaces().find(1).orElseThrow();
        assertThat(first.type()).isEqualTo(SpaceStore.Type.TEAM);
        db.initializeSchema();
        assertThat(db.spaces().find(1)).contains(first);
        assertThat(db.tableCounts()).containsEntry("spaces", 1).containsEntry("review_records", 1).containsEntry("pr_sessions", 1);
        assertThat(db.spaces().create("团队二", SpaceStore.Type.TEAM).id()).isGreaterThan(1);
        assertUpgraded();
    }

    @Test void anInterruptedUpgradeFinishesOnTheNextStart() throws Exception {
        jdbc.execute("ALTER TABLE pr_sessions ADD COLUMN space_id INT NOT NULL DEFAULT 1");
        jdbc.execute("ALTER TABLE review_rules ADD COLUMN space_id INT NOT NULL DEFAULT 1");
        jdbc.execute("ALTER TABLE review_rules DROP PRIMARY KEY");
        db.initializeSchema();
        assertUpgraded();
    }

    @Test void aNewDatabaseMatchesAnUpgradedOne() throws Exception {
        db.initializeSchema();
        String columns = "SELECT table_name, column_name FROM information_schema.columns WHERE table_schema = " +
            (TestDatabase.mysql() ? "DATABASE()" : "'public'") + " ORDER BY 1, 2";
        var upgraded = jdbc.queryForList(columns);
        database.recreate();
        db.initializeSchema();
        assertThat(jdbc.queryForList(columns)).isEqualTo(upgraded).isNotEmpty();
        assertThat(db.spaces().find(1)).isPresent();
    }
}

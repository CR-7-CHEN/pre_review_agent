package dev.prreview.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;

import static org.assertj.core.api.Assertions.*;

/**
 * 用现有库的真实表结构和数据演练升级。只读取 TEST_MYSQL_SOURCE 指定的库，
 * 复制到随机名临时库后在副本上操作，结束时删除临时库。失败信息只含表名和条数，不输出数据内容。
 */
@EnabledIfEnvironmentVariable(named = "TEST_MYSQL_SOURCE", matches = "[A-Za-z0-9_]+")
class RealDatabaseUpgradeTest {
    private static final List<String> TABLES = List.of("app_settings", "review_records", "review_verifications", "review_rule_stats",
        "pr_sessions", "pr_states", "review_rules", "job_queue_state", "notification_outbox", "agent_states");
    private final ObjectMapper mapper = new ObjectMapper();

    private static Map<String, String> fingerprints(JdbcTemplate jdbc, Map<String, List<String>> columns) {
        Map<String, String> result = new LinkedHashMap<>();
        columns.forEach((table, names) -> {
            String row = String.join(",", names.stream().map(name -> "COALESCE(HEX(CAST(`" + name + "` AS BINARY)),'-')").toList());
            result.put(table, jdbc.queryForObject("SELECT CONCAT(COUNT(*), ':', COALESCE(SUM(CRC32(CONCAT_WS('|'," + row + "))), 0)) FROM " + table, String.class));
        });
        return result;
    }

    @Test void theExistingDatabaseUpgradesWithoutChangingAnyRow() throws Exception {
        String source = System.getenv("TEST_MYSQL_SOURCE");
        assertThat(source).doesNotStartWith("pr_review_tmp_");
        try (var database = new TestDatabase()) {
            var jdbc = new JdbcTemplate(database.source());
            var existing = jdbc.queryForList("SELECT table_name FROM information_schema.tables WHERE table_schema = ?", String.class, source);
            Map<String, List<String>> columns = new LinkedHashMap<>();
            for (String table : TABLES) {
                if (!existing.contains(table)) continue;
                jdbc.execute("CREATE TABLE `" + table + "` LIKE `" + source + "`.`" + table + "`");
                jdbc.execute("INSERT INTO `" + table + "` SELECT * FROM `" + source + "`.`" + table + "`");
                columns.put(table, jdbc.queryForList("SELECT column_name FROM information_schema.columns WHERE table_schema = DATABASE() " +
                    "AND table_name = ? ORDER BY ordinal_position", String.class, table));
            }
            assertThat(columns).as("源库里没有找到业务表").isNotEmpty();
            var before = fingerprints(jdbc, columns);
            boolean upgraded = columns.getOrDefault("review_records", List.of()).contains("space_id");
            System.out.println("[真实库演练] MySQL " + jdbc.queryForObject("SELECT VERSION()", String.class) + "，源库"
                + (upgraded ? "已是" : "还不是") + "多空间结构，表和条数：" + summary(before));

            var db = new DatabaseStore(database.source(), mapper);
            db.initializeSchema();
            assertThat(fingerprints(jdbc, columns)).isEqualTo(before);
            db.initializeSchema();
            assertThat(fingerprints(jdbc, columns)).isEqualTo(before);

            assertThat(db.spaces().find(DatabaseStore.FIRST_SPACE)).isPresent();
            int records = jdbc.queryForObject("SELECT COUNT(*) FROM review_records", Integer.class);
            int visible = jdbc.queryForObject("SELECT COUNT(*) FROM review_records WHERE status <> 'CANCELLED'", Integer.class);
            if (!upgraded) assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM review_records WHERE space_id = 1", Integer.class)).isEqualTo(records);
            if (!upgraded) assertThat((int) db.pageReviews(1, 10, "ALL", "").get("total")).isEqualTo(visible);
            assertThat((int) db.forSpace(999_999).pageReviews(1, 10, "ALL", "").get("total")).isZero();
            if (visible > 0) {
                String repository = jdbc.queryForObject("SELECT repository FROM review_records WHERE space_id = 1 AND status <> 'CANCELLED' LIMIT 1", String.class);
                assertThat((int) db.pageReviews(1, 10, "ALL", repository).get("total")).as("按仓库名搜索").isPositive();
                db.pageVerifications(1, 10, "ALL", repository, null);
            }
            System.out.println("[真实库演练] 升级两次后全部原有数据一致，搜索正常");
        }
    }

    private static Map<String, String> summary(Map<String, String> fingerprints) {
        Map<String, String> counts = new LinkedHashMap<>();
        fingerprints.forEach((table, value) -> counts.put(table, value.substring(0, value.indexOf(':'))));
        return counts;
    }
}

package dev.prreview.storage;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.agent.SubagentReview;
import dev.prreview.agent.Verification;
import dev.prreview.finding.FindingFilter;
import dev.prreview.platform.Platform;
import dev.prreview.review.Archive;
import dev.prreview.review.Pull;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;

public class DatabaseStore {
    private static final TypeReference<List<Archive.Issue>> ISSUES_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<String>> STRINGS_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<String, FindingFilter.RuleStat>> STATS_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<SubagentReview.SubagentMetric>> SUBAGENTS_TYPE = new TypeReference<>() {};

    public static final int FIRST_SPACE = 1;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;
    private final int spaceId;

    public DatabaseStore(DataSource dataSource, ObjectMapper mapper) {
        this(new JdbcTemplate(dataSource), new TransactionTemplate(new DataSourceTransactionManager(dataSource)), mapper, FIRST_SPACE);
    }

    private DatabaseStore(JdbcTemplate jdbc, TransactionTemplate tx, ObjectMapper mapper, int spaceId) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.mapper = mapper;
        this.spaceId = spaceId;
    }

    /** 同一数据库、只读写指定空间的视图；本类所有业务查询都按 spaceId 过滤，调用方不用自己加条件。 */
    public DatabaseStore forSpace(int id) {
        if (id < FIRST_SPACE) throw new IllegalArgumentException("无效的空间编号");
        return id == spaceId ? this : new DatabaseStore(jdbc, tx, mapper, id);
    }

    public int spaceId() { return spaceId; }

    public SpaceStore spaces() { return new SpaceStore(jdbc); }

    public AccountStore accounts() { return new AccountStore(jdbc, tx); }

    /** 清除本空间的全部数据，中断后可以重来。空间只留一条不含信息的占位，避免编号被新空间重复使用。 */
    public void deleteSpaceData() {
        if (spaceId == FIRST_SPACE) throw new IllegalStateException("首个空间不能删除");
        String reviews = "(SELECT id FROM review_records WHERE space_id = ?)";
        jdbc.update("DELETE FROM review_verifications WHERE review_id IN " + reviews, spaceId);
        jdbc.update("DELETE FROM review_rule_stats WHERE review_id IN " + reviews, spaceId);
        for (String table : List.of("review_records", "notification_outbox", "pr_sessions", "pr_states", "review_rules", "agent_states",
                "team_invites", "repository_changes"))
            jdbc.update("DELETE FROM " + table + " WHERE space_id = ?", spaceId);
        for (String table : List.of("job_queue_state", "app_settings"))
            jdbc.update("DELETE FROM " + table + " WHERE id = ?", spaceId);
        spaces().markPurged(spaceId);
    }

    public void initializeSchema() throws IOException {
        String sql = new ClassPathResource("db/schema-mysql.sql").getContentAsString(StandardCharsets.UTF_8);
        for (String statement : sql.split(";")) {
            String trimmed = statement.trim();
            if (!trimmed.isEmpty()) jdbc.execute(trimmed);
        }
        new SpaceSchemaUpgrade(jdbc).run();
    }

    // ---- Settings ----

    public Optional<String> loadSettings() {
        List<String> rows = jdbc.query(
            "SELECT payload FROM app_settings WHERE id = ?",
            (rs, i) -> rs.getString(1),
            spaceId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public void saveSettings(String json) {
        tx.executeWithoutResult(status -> upsertRow(
            () -> jdbc.update("UPDATE app_settings SET payload = ? WHERE id = ?", json, spaceId),
            () -> jdbc.update("INSERT INTO app_settings (id, payload) VALUES (?, ?)", spaceId, json)));
    }

    // ---- Reviews, Verifications & Rule Stats ----

    public boolean reviewExists(String id) {
        List<Integer> rows = jdbc.query("SELECT 1 FROM review_records WHERE id = ? AND space_id = ?", (rs, i) -> rs.getInt(1), id, spaceId);
        return !rows.isEmpty();
    }

    public void upsertReview(Archive.Record r) throws IOException {
        long startedMs = parseEpochMillis(r.startedAt());
        String findingsJson = mapper.writeValueAsString(r.findings());
        String discardedJson = mapper.writeValueAsString(r.discarded());
        String ruleStatsJson = mapper.writeValueAsString(r.ruleStats());
        String subagentsJson = mapper.writeValueAsString(r.subagents());
        String failureText = r.failure() == null ? "" : r.failure();
        List<Verification> verifications = r.verifications() == null ? List.of() : r.verifications();

        List<Object[]> verificationRows = new ArrayList<>(verifications.size());
        for (int i = 0; i < verifications.size(); i++) {
            Verification v = verifications.get(i);
            var c = v.candidate();
            verificationRows.add(new Object[] {
                r.id(), i, c.agent(), c.rule(), c.severity(), c.path(), c.line(),
                mapper.writeValueAsString(c.files() == null ? List.of() : c.files()),
                v.status().name(), v.published() ? 1 : 0, v.durationMs(),
                mapper.writeValueAsString(v)
            });
        }

        List<Object[]> statRows = new ArrayList<>();
        if (r.ruleStats() != null) {
            r.ruleStats().forEach((ruleId, stat) -> {
                if (ruleId != null && !ruleId.isBlank() && stat != null) {
                    statRows.add(new Object[] { r.id(), ruleId, stat.triggered(), stat.discarded() });
                }
            });
        }

        tx.executeWithoutResult(status -> {
            upsertRow(
                () -> jdbc.update(
                    "UPDATE review_records SET platform=?, gitlab_origin=?, repository=?, pr_number=?, head_sha=?, " +
                    "source_branch=?, target_branch=?, status=?, started_at=?, started_at_ms=?, duration_ms=?, " +
                    "model_calls=?, finding_count=?, verification_count=?, failure_text=?, findings_json=?, " +
                    "discarded_json=?, rule_stats_json=?, subagents_json=? WHERE id=? AND space_id=?",
                    r.platform(), r.gitlabOrigin(), r.repository(), r.number(), r.head(),
                    r.sourceBranch(), r.targetBranch(), r.status(), r.startedAt(), startedMs, r.durationMs(),
                    r.modelCalls(), r.findingCount(), verifications.size(), failureText, findingsJson,
                    discardedJson, ruleStatsJson, subagentsJson, r.id(), spaceId),
                () -> jdbc.update(
                    "INSERT INTO review_records (space_id, id, platform, gitlab_origin, repository, pr_number, head_sha, " +
                    "source_branch, target_branch, status, started_at, started_at_ms, duration_ms, model_calls, " +
                    "finding_count, verification_count, failure_text, findings_json, discarded_json, rule_stats_json, subagents_json) " +
                    "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    spaceId, r.id(), r.platform(), r.gitlabOrigin(), r.repository(), r.number(), r.head(),
                    r.sourceBranch(), r.targetBranch(), r.status(), r.startedAt(), startedMs, r.durationMs(),
                    r.modelCalls(), r.findingCount(), verifications.size(), failureText, findingsJson,
                    discardedJson, ruleStatsJson, subagentsJson));

            jdbc.update("DELETE FROM review_verifications WHERE review_id = ?", r.id());
            for (Object[] row : verificationRows) {
                jdbc.update(
                    "INSERT INTO review_verifications (review_id, item_index, agent, rule_id, severity, file_path, " +
                    "line_no, files_json, status, published, duration_ms, payload_json) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                    row);
            }

            jdbc.update("DELETE FROM review_rule_stats WHERE review_id = ?", r.id());
            for (Object[] row : statRows) {
                jdbc.update(
                    "INSERT INTO review_rule_stats (review_id, rule_id, triggered_count, discarded_count) VALUES (?,?,?,?)",
                    row);
            }
        });
    }

    public Optional<Archive.Record> findReview(String id) throws IOException {
        List<Archive.Record> rows = jdbc.query(
            "SELECT id, platform, gitlab_origin, repository, pr_number, head_sha, source_branch, target_branch, " +
            "status, started_at, duration_ms, model_calls, finding_count, failure_text, findings_json, " +
            "discarded_json, rule_stats_json, subagents_json FROM review_records WHERE id = ? AND space_id = ?",
            (rs, i) -> readRecordRow(rs, loadVerificationsFor(id)),
            id, spaceId);
        if (rows.isEmpty()) return Optional.empty();
        Archive.Record r = rows.get(0);
        String prState = loadPrState(Archive.prKey(r)).orElse(r.prState());
        return Optional.of(r.withPrState(prState));
    }

    public Optional<Verification> findVerification(String reviewId, int index) {
        List<String> rows = jdbc.query(
            "SELECT v.payload_json FROM review_verifications v JOIN review_records r ON v.review_id = r.id " +
            "WHERE v.review_id = ? AND v.item_index = ? AND r.space_id = ?",
            (rs, i) -> rs.getString(1),
            reviewId, index, spaceId);
        if (rows.isEmpty()) return Optional.empty();
        return Optional.of(readJson(rows.get(0), Verification.class));
    }

    public List<Archive.Record> listReviews() {
        Map<String, List<Verification>> allVerifications = new HashMap<>();
        jdbc.query(
            "SELECT v.review_id, v.payload_json FROM review_verifications v JOIN review_records r ON v.review_id = r.id " +
            "WHERE r.space_id = ? ORDER BY v.review_id, v.item_index ASC",
            rs -> {
                String reviewId = rs.getString(1);
                Verification v = readJson(rs.getString(2), Verification.class);
                allVerifications.computeIfAbsent(reviewId, k -> new ArrayList<>()).add(v);
            },
            spaceId);
        Map<String, String> states = loadPrStates();
        return jdbc.query(
            "SELECT id, platform, gitlab_origin, repository, pr_number, head_sha, source_branch, target_branch, " +
            "status, started_at, duration_ms, model_calls, finding_count, failure_text, findings_json, " +
            "discarded_json, rule_stats_json, subagents_json FROM review_records WHERE space_id = ? ORDER BY started_at_ms DESC, id ASC",
            (rs, i) -> {
                String id = rs.getString("id");
                Archive.Record r = readRecordRow(rs, allVerifications.getOrDefault(id, List.of()));
                return r.withPrState(states.getOrDefault(Archive.prKey(r), r.prState()));
            },
            spaceId);
    }

    public Map<String, Object> pageReviews(int page, int size, String status, String keyword) {
        String query = keyword == null ? "" : keyword.strip().toLowerCase(Locale.ROOT);
        StringBuilder where = new StringBuilder(" WHERE space_id = ? AND status <> 'CANCELLED'");
        List<Object> params = new ArrayList<>();
        params.add(spaceId);
        if (status != null && !"ALL".equals(status)) {
            where.append(" AND status = ?");
            params.add(status);
        }
        if (!query.isEmpty()) {
            String like = "%" + escapeLike(query) + "%";
            where.append(" AND (LOWER(repository) LIKE ? ESCAPE '!' OR LOWER(COALESCE(source_branch,'')) LIKE ? ESCAPE '!' " +
                "OR LOWER(COALESCE(target_branch,'')) LIKE ? ESCAPE '!' OR CAST(pr_number AS CHAR) LIKE ? ESCAPE '!' " +
                "OR LOWER(head_sha) LIKE ? ESCAPE '!' OR LOWER(failure_text) LIKE ? ESCAPE '!')");
            for (int k = 0; k < 6; k++) params.add(like);
        }

        Integer totalObj = jdbc.queryForObject("SELECT COUNT(*) FROM review_records" + where, Integer.class, params.toArray());
        int total = totalObj == null ? 0 : totalObj;

        List<Object> pageParams = new ArrayList<>(params);
        pageParams.add(size);
        pageParams.add((page - 1) * size);
        Map<String, String> prStates = loadPrStates();
        List<Map<String, Object>> items = jdbc.query(
            "SELECT id, platform, gitlab_origin, repository, pr_number, head_sha, source_branch, target_branch, " +
            "status, started_at, duration_ms, model_calls, finding_count, failure_text, verification_count " +
            "FROM review_records" + where + " ORDER BY started_at_ms DESC, id ASC LIMIT ? OFFSET ?",
            (rs, i) -> {
                Map<String, Object> item = readReviewHeader(rs);
                String key = Archive.prKey(
                    rs.getString("platform"),
                    rs.getString("gitlab_origin"),
                    rs.getString("repository"),
                    rs.getInt("pr_number"));
                item.put("prState", prStates.getOrDefault(key, "OPEN"));
                return item;
            },
            pageParams.toArray());

        return Map.of("items", items, "total", total, "page", page, "size", size, "counts", Map.of());
    }

    public Map<String, Object> pageVerifications(int page, int size, String status, String keyword, String reviewId) {
        String query = keyword == null ? "" : keyword.strip().toLowerCase(Locale.ROOT);
        StringBuilder baseWhere = new StringBuilder(" WHERE r.space_id = ?");
        List<Object> baseParams = new ArrayList<>();
        baseParams.add(spaceId);
        if (reviewId != null) {
            baseWhere.append(" AND v.review_id = ?");
            baseParams.add(reviewId);
        }
        if (!query.isEmpty()) {
            String like = "%" + escapeLike(query) + "%";
            if (reviewId != null) {
                baseWhere.append(" AND (LOWER(COALESCE(v.rule_id,'')) LIKE ? ESCAPE '!' " +
                    "OR LOWER(COALESCE(v.file_path,'')) LIKE ? ESCAPE '!' " +
                    "OR LOWER(COALESCE(v.files_json,'')) LIKE ? ESCAPE '!')");
                for (int k = 0; k < 3; k++) baseParams.add(like);
            } else {
                baseWhere.append(" AND (LOWER(r.repository) LIKE ? ESCAPE '!' OR LOWER(COALESCE(r.source_branch,'')) LIKE ? ESCAPE '!' " +
                    "OR LOWER(COALESCE(r.target_branch,'')) LIKE ? ESCAPE '!' OR CAST(r.pr_number AS CHAR) LIKE ? ESCAPE '!' " +
                    "OR LOWER(r.head_sha) LIKE ? ESCAPE '!' OR LOWER(r.failure_text) LIKE ? ESCAPE '!' " +
                    "OR LOWER(COALESCE(v.rule_id,'')) LIKE ? ESCAPE '!' OR LOWER(COALESCE(v.file_path,'')) LIKE ? ESCAPE '!' " +
                    "OR LOWER(COALESCE(v.agent,'')) LIKE ? ESCAPE '!' OR LOWER(COALESCE(v.files_json,'')) LIKE ? ESCAPE '!')");
                for (int k = 0; k < 10; k++) baseParams.add(like);
            }
        }

        Map<String, Integer> counts = new LinkedHashMap<>();
        jdbc.query(
            "SELECT v.status, COUNT(*) AS cnt FROM review_verifications v JOIN review_records r ON v.review_id = r.id" +
            baseWhere + " GROUP BY v.status",
            rs -> { counts.put(rs.getString(1), rs.getInt(2)); },
            baseParams.toArray());

        StringBuilder filterWhere = new StringBuilder(baseWhere);
        List<Object> filterParams = new ArrayList<>(baseParams);
        if (status != null && !"ALL".equals(status)) {
            filterWhere.append(" AND v.status = ?");
            filterParams.add(status);
        }

        Integer totalObj = jdbc.queryForObject(
            "SELECT COUNT(*) FROM review_verifications v JOIN review_records r ON v.review_id = r.id" + filterWhere,
            Integer.class, filterParams.toArray());
        int total = totalObj == null ? 0 : totalObj;

        List<Object> pageParams = new ArrayList<>(filterParams);
        pageParams.add(size);
        pageParams.add((page - 1) * size);
        List<Map<String, Object>> items = jdbc.query(
            "SELECT r.id, r.platform, r.gitlab_origin, r.repository, r.pr_number, r.head_sha, r.source_branch, " +
            "r.target_branch, r.status AS r_status, r.started_at, r.duration_ms AS r_duration_ms, r.model_calls, " +
            "r.finding_count, r.failure_text, r.verification_count, " +
            "v.item_index, v.agent, v.rule_id, v.severity, v.file_path, v.line_no, v.files_json, v.status AS v_status, " +
            "v.published, v.duration_ms AS v_duration_ms " +
            "FROM review_verifications v JOIN review_records r ON v.review_id = r.id" + filterWhere +
            " ORDER BY r.started_at_ms DESC, r.id ASC, v.item_index ASC LIMIT ? OFFSET ?",
            (rs, i) -> {
                Map<String, Object> item = readReviewHeader(rs, "r_status", "r_duration_ms");
                String parentId = (String) item.get("id");
                int idx = rs.getInt("item_index");
                item.put("reviewId", parentId);
                item.put("id", parentId + "/" + idx);
                item.put("index", idx);
                item.put("agent", rs.getString("agent"));
                item.put("rule", rs.getString("rule_id"));
                item.put("severity", rs.getString("severity"));
                item.put("path", rs.getString("file_path"));
                int lineVal = rs.getInt("line_no");
                item.put("line", rs.wasNull() ? null : lineVal);
                item.put("files", readJson(rs.getString("files_json"), STRINGS_TYPE));
                item.put("status", rs.getString("v_status"));
                item.put("published", rs.getInt("published") != 0);
                item.put("durationMs", rs.getLong("v_duration_ms"));
                return item;
            },
            pageParams.toArray());

        return Map.of("items", items, "total", total, "page", page, "size", size, "counts", counts);
    }

    public Map<String, FindingFilter.RuleStat> ruleStats() {
        Map<String, FindingFilter.RuleStat> totals = new LinkedHashMap<>();
        jdbc.query(
            "SELECT s.rule_id, SUM(s.triggered_count) AS t_sum, SUM(s.discarded_count) AS d_sum " +
            "FROM review_rule_stats s JOIN review_records r ON s.review_id = r.id " +
            "WHERE r.space_id = ? GROUP BY s.rule_id ORDER BY s.rule_id ASC",
            rs -> { totals.put(rs.getString(1), new FindingFilter.RuleStat(rs.getInt(2), rs.getInt(3))); },
            spaceId);
        return Map.copyOf(totals);
    }

    public void pruneReviewsBefore(long cutoffEpochMs) {
        tx.executeWithoutResult(status -> {
            List<String> expired = jdbc.query(
                "SELECT id FROM review_records WHERE space_id = ? AND started_at_ms < ?",
                (rs, i) -> rs.getString(1),
                spaceId, cutoffEpochMs);
            for (String id : expired) {
                jdbc.update("DELETE FROM review_verifications WHERE review_id = ?", id);
                jdbc.update("DELETE FROM review_rule_stats WHERE review_id = ?", id);
                jdbc.update("DELETE FROM review_records WHERE id = ?", id);
            }
        });
    }

    // ---- PR Sessions ----

    public static String sessionKey(Pull pull) {
        String raw;
        if (pull.gitlabOrigin() != null) {
            raw = "gitlab:" + pull.instanceId() + ":" + pull.repository() + "#" + pull.number();
        } else if (pull.platform() == Platform.GITLAB) {
            raw = "gitlab:" + pull.repository() + "#" + pull.number();
        } else {
            raw = "github:" + pull.repository() + "#" + pull.number();
        }
        return raw.length() <= 255 ? raw : "sha256:" + sha256Hex(raw);
    }

    public Optional<Archive.Session> loadSession(Pull pull) {
        List<String> rows = jdbc.query(
            "SELECT payload_json FROM pr_sessions WHERE space_id = ? AND session_key = ?",
            (rs, i) -> rs.getString(1),
            spaceId, sessionKey(pull));
        return rows.isEmpty() ? Optional.empty() : Optional.of(readJson(rows.get(0), Archive.Session.class));
    }

    public void saveSession(Pull pull, Archive.Session session) throws IOException {
        String key = sessionKey(pull);
        String json = mapper.writeValueAsString(session);
        upsertSessionRaw(key, pull.platform().name(), pull.gitlabOrigin(), pull.repository(), pull.number(), json);
    }

    public boolean sessionExists(String key) {
        List<Integer> rows = jdbc.query("SELECT 1 FROM pr_sessions WHERE space_id = ? AND session_key = ?", (rs, i) -> rs.getInt(1), spaceId, key);
        return !rows.isEmpty();
    }

    public void upsertSessionRaw(String key, String platform, String gitlabOrigin, String repository, int prNumber, String json) {
        String safeKey = key.length() <= 255 ? key : "sha256:" + sha256Hex(key);
        tx.executeWithoutResult(status -> upsertRow(
            () -> jdbc.update("UPDATE pr_sessions SET payload_json = ? WHERE space_id = ? AND session_key = ?", json, spaceId, safeKey),
            () -> jdbc.update(
                "INSERT INTO pr_sessions (space_id, session_key, platform, gitlab_origin, repository, pr_number, payload_json) VALUES (?,?,?,?,?,?,?)",
                spaceId, safeKey, platform, gitlabOrigin, repository, prNumber, json)));
    }

    public void deleteSession(Pull pull) {
        jdbc.update("DELETE FROM pr_sessions WHERE space_id = ? AND session_key = ?", spaceId, sessionKey(pull));
    }

    // ---- Rules ----

    public boolean hasAnyRules() {
        List<Integer> rows = jdbc.query("SELECT 1 FROM review_rules WHERE space_id = ? LIMIT 1", (rs, i) -> rs.getInt(1), spaceId);
        return !rows.isEmpty();
    }

    public Optional<String> loadRule(String category, String key) {
        List<String> rows = jdbc.query(
            "SELECT content FROM review_rules WHERE space_id = ? AND category = ? AND rule_key = ?",
            (rs, i) -> rs.getString(1),
            spaceId, category, key);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public Map<String, String> listRules(String category) {
        Map<String, String> map = new LinkedHashMap<>();
        jdbc.query(
            "SELECT rule_key, content FROM review_rules WHERE space_id = ? AND category = ? ORDER BY rule_key ASC",
            rs -> { map.put(rs.getString(1), rs.getString(2)); },
            spaceId, category);
        return map;
    }

    public void upsertRule(String category, String key, String content) {
        tx.executeWithoutResult(status -> upsertRow(
            () -> jdbc.update("UPDATE review_rules SET content = ? WHERE space_id = ? AND category = ? AND rule_key = ?", content, spaceId, category, key),
            () -> jdbc.update("INSERT INTO review_rules (space_id, category, rule_key, content) VALUES (?,?,?,?)", spaceId, category, key, content)));
    }

    public boolean deleteRule(String category, String key) {
        return jdbc.update("DELETE FROM review_rules WHERE space_id = ? AND category = ? AND rule_key = ?", spaceId, category, key) > 0;
    }

    // ---- Queue State ----

    public Optional<String> loadQueueState() {
        List<String> rows = jdbc.query("SELECT payload_json FROM job_queue_state WHERE id = ?", (rs, i) -> rs.getString(1), spaceId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public void saveQueueState(String json) {
        tx.executeWithoutResult(status -> upsertRow(
            () -> jdbc.update("UPDATE job_queue_state SET payload_json = ? WHERE id = ?", json, spaceId),
            () -> jdbc.update("INSERT INTO job_queue_state (id, payload_json) VALUES (?, ?)", spaceId, json)));
    }

    // ---- Notification Outbox ----

    public boolean outboxExists(String recordId) {
        List<Integer> rows = jdbc.query("SELECT 1 FROM notification_outbox WHERE record_id = ? AND space_id = ?", (rs, i) -> rs.getInt(1), recordId, spaceId);
        return !rows.isEmpty();
    }

    public void putOutbox(String recordId, String startedAt, String json) {
        tx.executeWithoutResult(status -> upsertRow(
            () -> jdbc.update("UPDATE notification_outbox SET started_at = ?, payload_json = ? WHERE record_id = ? AND space_id = ?", startedAt, json, recordId, spaceId),
            () -> jdbc.update("INSERT INTO notification_outbox (space_id, record_id, started_at, payload_json) VALUES (?,?,?,?)", spaceId, recordId, startedAt, json)));
    }

    public List<String> listOutboxOrdered() {
        return jdbc.query(
            "SELECT payload_json FROM notification_outbox WHERE space_id = ? ORDER BY started_at ASC, record_id ASC",
            (rs, i) -> rs.getString(1),
            spaceId);
    }

    public void deleteOutbox(String recordId) {
        jdbc.update("DELETE FROM notification_outbox WHERE record_id = ? AND space_id = ?", recordId, spaceId);
    }

    // ---- Agent State ----

    public void saveAgentState(String user, String session, String key, String encryptedPayload) {
        String u = normalizeKey(user == null ? "anonymous" : user, 64);
        String s = normalizeKey(session, 255);
        String k = normalizeKey(key, 128);
        tx.executeWithoutResult(status -> upsertRow(
            () -> jdbc.update("UPDATE agent_states SET payload = ? WHERE space_id = ? AND user_id = ? AND session_id = ? AND state_key = ?", encryptedPayload, spaceId, u, s, k),
            () -> jdbc.update("INSERT INTO agent_states (space_id, user_id, session_id, state_key, payload) VALUES (?,?,?,?,?)", spaceId, u, s, k, encryptedPayload)));
    }

    public Optional<String> loadAgentState(String user, String session, String key) {
        String u = normalizeKey(user == null ? "anonymous" : user, 64);
        String s = normalizeKey(session, 255);
        String k = normalizeKey(key, 128);
        List<String> rows = jdbc.query(
            "SELECT payload FROM agent_states WHERE space_id = ? AND user_id = ? AND session_id = ? AND state_key = ?",
            (rs, i) -> rs.getString(1),
            spaceId, u, s, k);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public boolean existsAgentSession(String user, String session) {
        String u = normalizeKey(user == null ? "anonymous" : user, 64);
        String s = normalizeKey(session, 255);
        List<Integer> rows = jdbc.query(
            "SELECT 1 FROM agent_states WHERE space_id = ? AND user_id = ? AND session_id = ? LIMIT 1",
            (rs, i) -> rs.getInt(1),
            spaceId, u, s);
        return !rows.isEmpty();
    }

    public void deleteAgentSession(String user, String session) {
        String u = normalizeKey(user == null ? "anonymous" : user, 64);
        String s = normalizeKey(session, 255);
        jdbc.update("DELETE FROM agent_states WHERE space_id = ? AND user_id = ? AND session_id = ?", spaceId, u, s);
    }

    public void deleteAgentState(String user, String session, String key) {
        String u = normalizeKey(user == null ? "anonymous" : user, 64);
        String s = normalizeKey(session, 255);
        String k = normalizeKey(key, 128);
        jdbc.update("DELETE FROM agent_states WHERE space_id = ? AND user_id = ? AND session_id = ? AND state_key = ?", spaceId, u, s, k);
    }

    public Set<String> listAgentSessionIds(String user) {
        String u = normalizeKey(user == null ? "anonymous" : user, 64);
        List<String> rows = jdbc.query(
            "SELECT DISTINCT session_id FROM agent_states WHERE space_id = ? AND user_id = ?",
            (rs, i) -> rs.getString(1),
            spaceId, u);
        return new HashSet<>(rows);
    }

    // ---- PR Open/Closed States ----

    public void setPrState(String prKey, String prState) {
        String safeKey = normalizeKey(prKey, 255);
        String state = "CLOSED".equals(prState) ? "CLOSED" : "OPEN";
        tx.executeWithoutResult(status -> upsertRow(
            () -> jdbc.update("UPDATE pr_states SET pr_state = ? WHERE space_id = ? AND pr_key = ?", state, spaceId, safeKey),
            () -> jdbc.update("INSERT INTO pr_states (space_id, pr_key, pr_state) VALUES (?,?,?)", spaceId, safeKey, state)));
    }

    public Optional<String> loadPrState(String prKey) {
        String safeKey = normalizeKey(prKey, 255);
        List<String> rows = jdbc.query("SELECT pr_state FROM pr_states WHERE space_id = ? AND pr_key = ?", (rs, i) -> rs.getString(1), spaceId, safeKey);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public Map<String, String> loadPrStates() {
        Map<String, String> result = new LinkedHashMap<>();
        jdbc.query("SELECT pr_key, pr_state FROM pr_states WHERE space_id = ?", rs -> {
            result.put(rs.getString(1), rs.getString(2));
        }, spaceId);
        return result;
    }

    // ---- Repository switch log ----

    public record RepositoryChange(boolean enabled, String username, long changedAt) {}

    public void logRepositoryChange(String repository, boolean enabled, String username) {
        jdbc.update("INSERT INTO repository_changes (space_id, repository, enabled, username, changed_at_ms) VALUES (?,?,?,?,?)",
            spaceId, normalizeKey(repository, 255), enabled ? 1 : 0, username, System.currentTimeMillis());
    }

    /** 每个仓库最近一次开关。 */
    public Map<String, RepositoryChange> latestRepositoryChanges() {
        Map<String, RepositoryChange> result = new LinkedHashMap<>();
        jdbc.query("SELECT c.repository, c.enabled, c.username, c.changed_at_ms FROM repository_changes c JOIN " +
            "(SELECT MAX(id) AS id FROM repository_changes WHERE space_id = ? GROUP BY repository) latest ON latest.id = c.id",
            rs -> { result.put(rs.getString(1), new RepositoryChange(rs.getInt(2) != 0, rs.getString(3), rs.getLong(4))); }, spaceId);
        return result;
    }

    // ---- Row counts summary (for diagnostics & migration verification) ----

    public Map<String, Integer> tableCounts() {
        Map<String, Integer> result = new LinkedHashMap<>();
        for (String table : List.of("spaces", "accounts", "team_invites", "repository_changes", "app_settings", "review_records", "review_verifications", "review_rule_stats",
                "pr_sessions", "pr_states", "review_rules", "job_queue_state", "notification_outbox", "agent_states")) {
            Integer c = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
            result.put(table, c == null ? 0 : c);
        }
        return result;
    }

    // ---- Helpers ----

    private List<Verification> loadVerificationsFor(String reviewId) {
        return jdbc.query(
            "SELECT payload_json FROM review_verifications WHERE review_id = ? ORDER BY item_index ASC",
            (rs, i) -> readJson(rs.getString(1), Verification.class),
            reviewId);
    }

    private Archive.Record readRecordRow(ResultSet rs, List<Verification> verifications) throws SQLException {
        return new Archive.Record(
            rs.getString("id"),
            rs.getString("repository"),
            rs.getInt("pr_number"),
            rs.getString("head_sha"),
            rs.getString("status"),
            rs.getString("started_at"),
            rs.getLong("duration_ms"),
            rs.getInt("model_calls"),
            rs.getInt("finding_count"),
            rs.getString("failure_text"),
            readJson(rs.getString("findings_json"), ISSUES_TYPE),
            readJson(rs.getString("discarded_json"), STRINGS_TYPE),
            readJson(rs.getString("rule_stats_json"), STATS_TYPE),
            readJson(rs.getString("subagents_json"), SUBAGENTS_TYPE),
            rs.getString("platform"),
            rs.getString("gitlab_origin"),
            rs.getString("source_branch"),
            rs.getString("target_branch"),
            verifications
        );
    }

    private static Map<String, Object> readReviewHeader(ResultSet rs) throws SQLException {
        return readReviewHeader(rs, "status", "duration_ms");
    }

    private static Map<String, Object> readReviewHeader(ResultSet rs, String statusCol, String durationCol) throws SQLException {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", rs.getString("id"));
        item.put("repository", rs.getString("repository"));
        item.put("number", rs.getInt("pr_number"));
        item.put("head", rs.getString("head_sha"));
        item.put("platform", rs.getString("platform"));
        String gitlabOrigin = rs.getString("gitlab_origin");
        if (gitlabOrigin != null) item.put("gitlabOrigin", gitlabOrigin);
        String sourceBranch = rs.getString("source_branch");
        if (sourceBranch != null) item.put("sourceBranch", sourceBranch);
        String targetBranch = rs.getString("target_branch");
        if (targetBranch != null) item.put("targetBranch", targetBranch);
        item.put("status", rs.getString(statusCol));
        item.put("startedAt", rs.getString("started_at"));
        item.put("durationMs", rs.getLong(durationCol));
        item.put("modelCalls", rs.getInt("model_calls"));
        item.put("findingCount", rs.getInt("finding_count"));
        item.put("failure", rs.getString("failure_text"));
        item.put("verificationCount", rs.getInt("verification_count"));
        return item;
    }

    private <T> T readJson(String json, Class<T> type) {
        try { return mapper.readValue(json, type); }
        catch (IOException e) { throw new IllegalStateException("数据库 JSON 反序列化失败", e); }
    }

    private <T> T readJson(String json, TypeReference<T> type) {
        try { return mapper.readValue(json, type); }
        catch (IOException e) { throw new IllegalStateException("数据库 JSON 反序列化失败", e); }
    }

    private static void upsertRow(java.util.function.IntSupplier updater, java.util.function.IntSupplier inserter) {
        if (updater.getAsInt() > 0) return;
        try { inserter.getAsInt(); }
        catch (DuplicateKeyException e) { updater.getAsInt(); }
    }

    private static long parseEpochMillis(String iso) {
        try { return Instant.parse(iso).toEpochMilli(); }
        catch (Exception e) { return Instant.now().toEpochMilli(); }
    }

    static String escapeLike(String value) {
        // 不用反斜杠：MySQL 会把字符串里的 '\\' 当成转义，整条 SQL 语法错误
        return value.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }

    private static String normalizeKey(String raw, int maxLen) {
        if (raw == null) return "";
        return raw.length() <= maxLen ? raw : sha256Hex(raw);
    }

    private static String sha256Hex(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

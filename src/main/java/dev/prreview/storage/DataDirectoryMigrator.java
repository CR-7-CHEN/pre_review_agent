package dev.prreview.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.agent.EncryptedAgentStateStore;
import dev.prreview.platform.Platform;
import dev.prreview.review.Archive;
import dev.prreview.review.OutcomeLedger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

public final class DataDirectoryMigrator {
    private static final Logger LOG = LoggerFactory.getLogger(DataDirectoryMigrator.class);

    public record Report(
        int settingsMigrated,
        int rulesMigrated,
        int reviewsMigrated,
        int sessionsMigrated,
        int queueMigrated,
        int outboxMigrated,
        int agentStatesMigrated
    ) {
        public int total() {
            return settingsMigrated + rulesMigrated + reviewsMigrated + sessionsMigrated
                + queueMigrated + outboxMigrated + agentStatesMigrated;
        }
    }

    private DataDirectoryMigrator() {}

    public static Report migrateIfPresent(Path dataDir, DatabaseStore db, ObjectMapper mapper) throws IOException {
        if (dataDir == null || !Files.isDirectory(dataDir)) {
            return new Report(0, 0, 0, 0, 0, 0, 0);
        }
        int settings = migrateSettings(dataDir, db);
        int rules = migrateRules(dataDir, db);
        int reviews = migrateReviews(dataDir, db, mapper);
        int sessions = migrateSessions(dataDir, db);
        migratePrStates(dataDir, db, mapper);
        int queue = migrateQueue(dataDir, db);
        int outbox = migrateOutbox(dataDir, db, mapper);
        int agentStates = migrateAgentStates(dataDir, db, mapper);
        Report report = new Report(settings, rules, reviews, sessions, queue, outbox, agentStates);
        if (report.total() > 0) {
            LOG.info("已从本地数据目录迁移至数据库：settings={}, rules={}, reviews={}, sessions={}, queue={}, outbox={}, agentStates={}",
                settings, rules, reviews, sessions, queue, outbox, agentStates);
        }
        return report;
    }

    private static int migrateSettings(Path dataDir, DatabaseStore db) throws IOException {
        Path file = dataDir.resolve("settings.json");
        if (!Files.isRegularFile(file) || db.loadSettings().isPresent()) return 0;
        String raw = Files.readString(file, StandardCharsets.UTF_8);
        if (raw.isBlank()) return 0;
        db.saveSettings(raw);
        return 1;
    }

    private static int migrateRules(Path dataDir, DatabaseStore db) throws IOException {
        Path rulesDir = dataDir.resolve("rules");
        if (!Files.isDirectory(rulesDir) || db.hasAnyRules()) return 0;
        int count = 0;
        Path instructions = rulesDir.resolve("AGENTS.md");
        if (Files.isRegularFile(instructions)) {
            db.upsertRule("INSTRUCTIONS", "AGENTS.md", Files.readString(instructions, StandardCharsets.UTF_8));
            count++;
        }
        Path sequence = rulesDir.resolve(".last-rule-id");
        if (Files.isRegularFile(sequence)) {
            db.upsertRule("META", "last_rule_id", Files.readString(sequence, StandardCharsets.UTF_8).trim());
            count++;
        }
        Path skillsDir = rulesDir.resolve("skills");
        if (Files.isDirectory(skillsDir)) {
            try (var stream = Files.newDirectoryStream(skillsDir, "*.md")) {
                for (Path file : stream) {
                    if (!Files.isRegularFile(file)) continue;
                    String name = file.getFileName().toString();
                    String id = name.substring(0, name.length() - 3);
                    db.upsertRule("RULE", id, Files.readString(file, StandardCharsets.UTF_8));
                    count++;
                }
            }
        }
        Path subagentsDir = rulesDir.resolve("subagents");
        if (Files.isDirectory(subagentsDir)) {
            try (var stream = Files.newDirectoryStream(subagentsDir, "*.md")) {
                for (Path file : stream) {
                    if (!Files.isRegularFile(file)) continue;
                    db.upsertRule("SUBAGENT", file.getFileName().toString(), Files.readString(file, StandardCharsets.UTF_8));
                    count++;
                }
            }
        }
        return count;
    }

    private static int migrateReviews(Path dataDir, DatabaseStore db, ObjectMapper mapper) throws IOException {
        Path reviewsDir = dataDir.resolve("reviews");
        if (!Files.isDirectory(reviewsDir)) return 0;
        int count = 0;
        try (var stream = Files.newDirectoryStream(reviewsDir, "*.json")) {
            for (Path file : stream) {
                if (!Files.isRegularFile(file)) continue;
                Archive.Record record = mapper.readValue(file.toFile(), Archive.Record.class);
                if (record == null || record.id() == null || db.reviewExists(record.id())) continue;
                db.upsertReview(record);
                count++;
            }
        }
        return count;
    }

    private static int migrateSessions(Path dataDir, DatabaseStore db) throws IOException {
        int count = 0;
        count += migrateSessionRoot(dataDir.resolve("sessions"), Platform.GITHUB, false, db);
        count += migrateSessionRoot(dataDir.resolve("sessions-gitlab"), Platform.GITLAB, false, db);
        count += migrateSessionRoot(dataDir.resolve("sessions-gitlab-scoped"), Platform.GITLAB, true, db);
        return count;
    }

    private static int migrateSessionRoot(Path root, Platform platform, boolean scoped, DatabaseStore db) throws IOException {
        if (!Files.isDirectory(root)) return 0;
        int count = 0;
        List<Path> files;
        try (var walk = Files.walk(root)) {
            files = walk.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".json")).toList();
        }
        for (Path file : files) {
            Path rel = root.relativize(file);
            int parts = rel.getNameCount();
            if (scoped ? parts < 3 : parts < 2) continue;
            String fileName = rel.getFileName().toString();
            int prNumber;
            try { prNumber = Integer.parseInt(fileName.substring(0, fileName.length() - 5)); }
            catch (NumberFormatException e) { continue; }

            String instanceId = scoped ? rel.getName(0).toString() : null;
            int repoStart = scoped ? 1 : 0;
            StringBuilder repo = new StringBuilder();
            for (int i = repoStart; i < parts - 1; i++) {
                if (repo.length() > 0) repo.append('/');
                repo.append(rel.getName(i).toString());
            }
            String repoPath = repo.toString();
            String key = scoped
                ? "gitlab:" + instanceId + ":" + repoPath + "#" + prNumber
                : (platform == Platform.GITLAB ? "gitlab:" : "github:") + repoPath + "#" + prNumber;
            if (db.sessionExists(key)) continue;
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            if (raw.isBlank()) continue;
            db.upsertSessionRaw(key, platform.name(), null, repoPath, prNumber, raw);
            count++;
        }
        return count;
    }

    private static void migratePrStates(Path dataDir, DatabaseStore db, ObjectMapper mapper) throws IOException {
        Path file = dataDir.resolve("pr-states.json");
        if (!Files.isRegularFile(file)) return;
        Map<String, String> map = mapper.readValue(file.toFile(), new com.fasterxml.jackson.core.type.TypeReference<>() {});
        for (var entry : map.entrySet()) {
            if (entry.getKey() != null && !entry.getKey().isBlank() && db.loadPrState(entry.getKey()).isEmpty()) {
                db.setPrState(entry.getKey(), entry.getValue());
            }
        }
    }

    private static int migrateQueue(Path dataDir, DatabaseStore db) throws IOException {
        Path file = dataDir.resolve("queue.json");
        if (!Files.isRegularFile(file) || db.loadQueueState().isPresent()) return 0;
        String raw = Files.readString(file, StandardCharsets.UTF_8);
        if (raw.isBlank()) return 0;
        db.saveQueueState(raw);
        return 1;
    }

    private static int migrateOutbox(Path dataDir, DatabaseStore db, ObjectMapper mapper) throws IOException {
        Path outboxDir = dataDir.resolve("outbox");
        if (!Files.isDirectory(outboxDir)) return 0;
        int count = 0;
        try (var stream = Files.newDirectoryStream(outboxDir, "*.json")) {
            for (Path file : stream) {
                if (!Files.isRegularFile(file)) continue;
                String raw = Files.readString(file, StandardCharsets.UTF_8);
                if (raw.isBlank()) continue;
                OutcomeLedger.Entry entry = mapper.readValue(raw, OutcomeLedger.Entry.class);
                if (entry == null || entry.record() == null || entry.record().id() == null) continue;
                String recordId = entry.record().id();
                if (db.outboxExists(recordId)) continue;
                db.putOutbox(recordId, entry.record().startedAt(), raw);
                count++;
            }
        }
        return count;
    }

    private static int migrateAgentStates(Path dataDir, DatabaseStore db, ObjectMapper mapper) throws IOException {
        Path stateDir = dataDir.resolve("agent-state");
        if (!Files.isDirectory(stateDir)) return 0;
        int count = 0;
        List<Path> files;
        try (var walk = Files.walk(stateDir)) {
            files = walk.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".json")).toList();
        }
        for (Path file : files) {
            Path rel = stateDir.relativize(file);
            if (rel.getNameCount() != 3) continue;
            String user = decodeB64(rel.getName(0).toString());
            String session = decodeB64(rel.getName(1).toString());
            String keyFile = rel.getName(2).toString();
            String key = decodeB64(keyFile.substring(0, keyFile.length() - 5));
            if (user == null || session == null || key == null) continue;
            if (db.loadAgentState(user, session, key).isPresent()) continue;
            EncryptedAgentStateStore.Envelope env = mapper.readValue(file.toFile(), EncryptedAgentStateStore.Envelope.class);
            if (env == null || env.payload() == null) continue;
            db.saveAgentState(user, session, key, env.payload());
            count++;
        }
        return count;
    }

    private static String decodeB64(String encoded) {
        try { return new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8); }
        catch (IllegalArgumentException e) { return null; }
    }
}

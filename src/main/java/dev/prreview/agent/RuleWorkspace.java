package dev.prreview.agent;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Pattern;

@Component
public class RuleWorkspace {
    private static final Pattern RULE_ID = Pattern.compile("R[1-9][0-9]{0,8}");
    private static final int MAX_LENGTH = 16000;
    private static final int MAX_RULES = 20;
    private static final String LEGACY_INSTRUCTIONS_HASH = "5b226d21d4520affd6141295f1656147481aa87e0d9f607b69f54952a4a28261";
    private final Path skills;
    private final Path instructions;
    private final Path sequence;

    public record Rule(String id, String content) {}
    public record Snapshot(String prompt, Set<String> ruleIds) {
        public Snapshot { ruleIds = Set.copyOf(ruleIds); }
    }
    public static final class Conflict extends RuntimeException {
        public Conflict() { super("规则已发生变化，请重新读取后再保存。"); }
    }

    @Autowired
    public RuleWorkspace(Environment env) throws IOException {
        this(Path.of(env.getProperty("APP_DATA_DIR", "./data")));
    }

    public RuleWorkspace(Path data) throws IOException {
        Path dir = data.resolve("rules");
        skills = dir.resolve("skills");
        instructions = dir.resolve("AGENTS.md");
        sequence = dir.resolve(".last-rule-id");
        if (Files.isSymbolicLink(dir) || Files.isSymbolicLink(skills)) throw new IOException("规则目录无效");
        Files.createDirectories(skills);
        if (!Files.exists(instructions, LinkOption.NOFOLLOW_LINKS)) {
            atomicWrite(instructions, template("AGENTS.md"));
        }
        if (!Files.exists(sequence, LinkOption.NOFOLLOW_LINKS)) {
            for (int i = 1; i <= 6; i++) {
                String name = "R" + i + ".md";
                Path file = skills.resolve(name);
                if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) atomicWrite(file, template("skills/" + name));
            }
            atomicWrite(sequence, Integer.toString(highestRuleNumber(ids())));
        }
    }

    public synchronized List<Rule> list() throws IOException {
        List<Rule> result = new ArrayList<>();
        for (String id : ids()) result.add(new Rule(id, readFile(ruleFile(id))));
        return List.copyOf(result);
    }

    public synchronized Snapshot snapshot() throws IOException {
        String general = readFile(instructions);
        // 仅更新旧版原样分发的提示词，保留运维在数据卷中定制的约定。
        if (isOldDefault(general)) general = template("AGENTS.md");
        var rules = list();
        var prompt = new StringBuilder(general);
        var active = new LinkedHashSet<String>();
        for (Rule rule : rules) {
            active.add(rule.id());
            prompt.append("\n\n[").append(rule.id()).append("]\n").append(rule.content());
        }
        prompt.append("\n\n本次有效规则编号：").append(String.join("、", active))
              .append("。只按列出的规则报告问题。R5 仅用于 PR 级意见；内置规则中 R3、R5、R6 可用于 PR 级意见。R7 及以后按证据范围用于行级或 PR 级意见。");
        return new Snapshot(prompt.toString(), active);
    }

    public String read() throws IOException { return snapshot().prompt(); }

    public synchronized Rule create(String content) throws IOException {
        validate(content);
        var existing = ids();
        if (existing.size() >= MAX_RULES)
            throw new IllegalArgumentException("最多保存 " + MAX_RULES + " 条规则，请先删除一条再新增。");
        int last;
        try { last = Integer.parseInt(readFile(sequence).trim()); }
        catch (NumberFormatException e) { throw new IOException("规则编号记录无效", e); }
        int highest = Math.max(last, highestRuleNumber(existing));
        if (highest >= 999999999) throw new IOException("规则编号已用完");
        int next = highest + 1;
        String id = "R" + next;
        atomicWrite(sequence, Integer.toString(next));
        atomicWrite(ruleFile(id), content);
        return new Rule(id, content);
    }

    public synchronized Rule update(String id, String previous, String content) throws IOException {
        validate(content);
        Path file = checkedCurrent(id, previous);
        atomicWrite(file, content);
        return new Rule(id, content);
    }

    public synchronized void delete(String id, String previous) throws IOException {
        Files.delete(checkedCurrent(id, previous));
    }

    private Path checkedCurrent(String id, String previous) throws IOException {
        Path file = ruleFile(id);
        if (previous == null) throw new IllegalArgumentException("请提供编辑前的规则内容。");
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) throw new NoSuchFileException(id);
        if (!readFile(file).equals(previous)) throw new Conflict();
        return file;
    }

    private List<String> ids() throws IOException {
        List<String> ids = new ArrayList<>();
        try (var files = Files.newDirectoryStream(skills, "*.md")) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                String id = name.substring(0, name.length() - 3);
                if (!RULE_ID.matcher(id).matches()) throw new IOException("规则文件名应使用 R 加正整数");
                ids.add(id);
            }
        }
        ids.sort(Comparator.comparingInt(id -> Integer.parseInt(id.substring(1))));
        return ids;
    }

    private static int highestRuleNumber(List<String> ids) {
        return ids.isEmpty() ? 6 : Math.max(6, Integer.parseInt(ids.get(ids.size()-1).substring(1)));
    }

    private Path ruleFile(String id) {
        if (id == null || !RULE_ID.matcher(id).matches()) throw new IllegalArgumentException("无效的规则编号。");
        return skills.resolve(id + ".md");
    }

    private static String template(String path) throws IOException {
        return new ClassPathResource("workspace-default/" + path).getContentAsString(StandardCharsets.UTF_8);
    }

    private static boolean isOldDefault(String text) {
        try {
            var sha = MessageDigest.getInstance("SHA-256");
            String normalized = text.replace("\r\n", "\n");
            return HexFormat.of().formatHex(sha.digest(normalized.getBytes(StandardCharsets.UTF_8))).equals(LEGACY_INSTRUCTIONS_HASH);
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private static String readFile(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("规则文件不可读取");
        return Files.readString(file);
    }

    private static void validate(String content) {
        if (content == null || content.isBlank() || content.length() > MAX_LENGTH || content.indexOf('\0') >= 0)
            throw new IllegalArgumentException("规则内容不能为空，最多 16000 字符且不能含空字符。");
    }

    private static void atomicWrite(Path file, String text) throws IOException {
        Path tmp = Files.createTempFile(file.getParent(), ".rule-", ".tmp");
        try {
            Files.writeString(tmp, text);
            try { Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(tmp); }
    }
}

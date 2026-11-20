package dev.prreview.agent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class RepoRuleLoader {
    private static final Logger LOG = LoggerFactory.getLogger(RepoRuleLoader.class);
    private static final Pattern FILE_NAME = Pattern.compile("([A-Za-z0-9][A-Za-z0-9_-]{0,63})\\.md");
    private static final Pattern NON_PROBLEM = Pattern.compile(
        "^\\s*(?:#{1,6}\\s+|[-*+]\\s+|\\d+\\.\\s+)?(?:\\*\\*|__)?不判为问题(?:\\*\\*|__)?(?:\\s*[:：]\\s*(.*)|\\s*)$");
    private static final Pattern PROBLEM = Pattern.compile(
        "^\\s*(?:#{1,6}\\s+|[-*+]\\s+|\\d+\\.\\s+)?(?:\\*\\*|__)?判为问题(?:\\*\\*|__)?(?:\\s*[:：]\\s*(.*)|\\s*)$");
    private static final Pattern SEVERITY = Pattern.compile(
        "^\\s*(?:#{1,6}\\s+|[-*+]\\s+|\\d+\\.\\s+)?(?:\\*\\*|__)?默认严重度(?:与类型)?(?:\\*\\*|__)?(?:\\s*[:：]\\s*(.*)|\\s*)$");
    private static final Pattern HEADING = Pattern.compile("^\\s*#{1,6}\\s+.+$");
    private static final Pattern SEVERITY_LEVEL = Pattern.compile("(?<![A-Za-z0-9])P[012](?![A-Za-z0-9])");
    private static final int MAX_REPO_RULES = 20;
    private static final int MAX_LENGTH = 16000;

    private enum Section { NONE, PROBLEM, NON_PROBLEM, SEVERITY }

    private RepoRuleLoader() {}

    public static List<RuleWorkspace.Rule> load(String repository, Map<String, String> files) {
        if (files == null || files.isEmpty()) return List.of();
        List<RuleWorkspace.Rule> result = new ArrayList<>();
        var sorted = new TreeMap<>(files);
        for (var entry : sorted.entrySet()) {
            String name = entry.getKey();
            Matcher fileMatcher = name == null ? null : FILE_NAME.matcher(name);
            if (fileMatcher == null || !fileMatcher.matches()) {
                LOG.warn("跳过仓库规则 {} ({})：文件名不合规", repository, name);
                continue;
            }
            if (result.size() >= MAX_REPO_RULES) {
                LOG.warn("跳过仓库规则 {} ({})：超过单仓库 {} 条上限", repository, name, MAX_REPO_RULES);
                continue;
            }
            String raw = entry.getValue();
            if (raw == null || raw.isBlank() || raw.length() > MAX_LENGTH || raw.indexOf('\0') >= 0) {
                LOG.warn("跳过仓库规则 {} ({})：内容为空、超长或含非法字符", repository, name);
                continue;
            }
            String normalized = raw.replace("\r\n", "\n").strip();
            List<String> missing = missingRequiredFields(normalized);
            if (!missing.isEmpty()) {
                LOG.warn("跳过仓库规则 {} ({})：缺少有效字段 {}", repository, name, String.join("、", missing));
                continue;
            }
            result.add(new RuleWorkspace.Rule("REPO:" + fileMatcher.group(1), normalized));
        }
        return List.copyOf(result);
    }

    private static List<String> missingRequiredFields(String content) {
        StringBuilder problem = new StringBuilder();
        StringBuilder nonProblem = new StringBuilder();
        StringBuilder severity = new StringBuilder();
        Section current = Section.NONE;
        for (String line : content.split("\n", -1)) {
            Matcher nonProblemMatch = NON_PROBLEM.matcher(line);
            if (nonProblemMatch.matches()) {
                current = Section.NON_PROBLEM;
                append(nonProblem, nonProblemMatch.group(1));
                continue;
            }
            Matcher problemMatch = PROBLEM.matcher(line);
            if (problemMatch.matches()) {
                current = Section.PROBLEM;
                append(problem, problemMatch.group(1));
                continue;
            }
            Matcher severityMatch = SEVERITY.matcher(line);
            if (severityMatch.matches()) {
                current = Section.SEVERITY;
                append(severity, severityMatch.group(1));
                continue;
            }
            if (HEADING.matcher(line).matches()) {
                current = Section.NONE;
                continue;
            }
            switch (current) {
                case PROBLEM -> append(problem, line);
                case NON_PROBLEM -> append(nonProblem, line);
                case SEVERITY -> append(severity, line);
                case NONE -> {}
            }
        }
        List<String> missing = new ArrayList<>();
        if (problem.toString().isBlank()) missing.add("判为问题");
        if (nonProblem.toString().isBlank()) missing.add("不判为问题");
        if (severity.toString().isBlank() || !SEVERITY_LEVEL.matcher(severity.toString()).find()) {
            missing.add("默认严重度(P0/P1/P2)");
        }
        return missing;
    }

    private static void append(StringBuilder target, String text) {
        String meaningful = text == null ? "" : text.replace("**", "").replace("__", "").strip();
        if (!meaningful.isEmpty()) {
            if (!target.isEmpty()) target.append('\n');
            target.append(meaningful);
        }
    }
}

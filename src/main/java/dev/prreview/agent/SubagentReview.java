package dev.prreview.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.finding.*;
import dev.prreview.tools.ReviewTools;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.harness.agent.subagent.AgentSpecLoader;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

public final class SubagentReview {
    public static final List<String> ORDER = List.of("security", "testing", "style", "team");

    public record SubagentMetric(String name, boolean skipped, String skipReason, long durationMs, int modelCalls, int findingCount,
                                 String status, String failure) {
        public SubagentMetric {
            if (status == null || status.isBlank()) status = skipped ? "SKIPPED" : "SUCCESS";
        }
        public SubagentMetric(String name, boolean skipped, String skipReason, long durationMs, int modelCalls, int findingCount) {
            this(name, skipped, skipReason, durationMs, modelCalls, findingCount, null, null);
        }
    }

    /** 子智能体评审失败：消息只含子智能体名称和原因类别，可直接写入评审记录、PR 说明和通知。 */
    public static final class Failed extends Exception {
        private final List<SubagentMetric> metrics;
        public Failed(String message, List<SubagentMetric> metrics, Throwable cause) {
            super(message, cause);
            this.metrics = List.copyOf(metrics);
        }
        public List<SubagentMetric> metrics() { return metrics; }
    }
    public record Result(Findings findings, List<SubagentMetric> metrics, List<String> discarded, Map<String, Integer> outOfScope, String partialFailure,
                         Map<String, String> ruleAgents) {
        public Result(Findings findings, List<SubagentMetric> metrics, List<String> discarded, Map<String,Integer> outOfScope, String partialFailure) {
            this(findings, metrics, discarded, outOfScope, partialFailure, Map.of());
        }
        public Result {
            ruleAgents = Map.copyOf(ruleAgents);
            discarded = discarded == null ? List.of() : List.copyOf(discarded);
            outOfScope = outOfScope == null ? Map.of() : Map.copyOf(outOfScope);
            partialFailure = partialFailure == null ? "" : partialFailure;
        }
        public Result(Findings findings, List<SubagentMetric> metrics) { this(findings, metrics, List.of(), Map.of(), ""); }
        public Result(Findings findings, List<SubagentMetric> metrics, List<String> discarded, Map<String, Integer> outOfScope) {
            this(findings, metrics, discarded, outOfScope, "");
        }
        public boolean isPartial() { return !partialFailure.isBlank(); }
    }

    private static final Pattern SAFE_RULE_ID =
        Pattern.compile("R[1-9][0-9]{0,8}|REPO:[A-Za-z0-9][A-Za-z0-9_-]{0,63}");

    private record Plan(SubagentDeclaration declaration, List<RuleWorkspace.Rule> globalRules,
                        List<RuleWorkspace.Rule> repoRules, Set<String> tools, String skipReason) {}
    private record TaskOutcome(String name, Findings findings, SubagentMetric metric, List<String> dropped) {}
    private record SubagentFailure(String reason, Throwable cause, long elapsedMs, int calls) {}

    private final ModelReview runner;

    public SubagentReview(ObjectMapper mapper) {
        this(mapper, ModelGate.unlimited());
    }

    public SubagentReview(ObjectMapper mapper, ModelGate gate) {
        this.runner = new ModelReview(mapper, gate);
    }

    public Result run(Model delegate, ReviewTools tools, Path data, Path subagentsDir,
                      RuleWorkspace.Snapshot snapshot, List<ChangedFile> reviewableFiles,
                      String session, Object previous, int roundsPerSubagent, Duration timeout,
                      AtomicInteger totalCalls, AgentStateStore state) throws Exception {
        return run(delegate, tools, data, subagentsDir, snapshot, reviewableFiles, session, previous,
            roundsPerSubagent, timeout, totalCalls, state, () -> false);
    }

    public Result run(Model delegate, ReviewTools tools, Path data, Path subagentsDir,
                      RuleWorkspace.Snapshot snapshot, List<ChangedFile> reviewableFiles,
                      String session, Object previous, int roundsPerSubagent, Duration timeout,
                      AtomicInteger totalCalls, AgentStateStore state,
                      java.util.function.BooleanSupplier deadlineExpired) throws Exception {
        Map<String, SubagentDeclaration> loaded = new LinkedHashMap<>();
        for (SubagentDeclaration d : AgentSpecLoader.loadFromDirectory(subagentsDir, subagentsDir.getParent())) {
            loaded.put(d.getName(), d);
        }
        List<Plan> plans = buildPlans(loaded, snapshot, reviewableFiles);
        List<Plan> active = plans.stream().filter(p -> p.skipReason() == null).toList();
        if (active.isEmpty()) {
            List<SubagentMetric> skippedMetrics = plans.stream()
                .map(p -> new SubagentMetric(p.declaration().getName(), true, p.skipReason(), 0L, 0, 0))
                .toList();
            return new Result(new Findings(List.of(), List.of()), skippedMetrics);
        }

        Instant deadline = Instant.now().plus(timeout);
        ExecutorService pool = Executors.newFixedThreadPool(active.size(), r -> {
            Thread t = new Thread(r, "review-subagent");
            t.setDaemon(true);
            return t;
        });
        ExecutorCompletionService<TaskOutcome> completion = new ExecutorCompletionService<>(pool);
        List<Future<TaskOutcome>> submitted = new ArrayList<>(active.size());
        Map<String, AtomicInteger> callsByName = new ConcurrentHashMap<>();
        Map<String, Instant> startedByName = new ConcurrentHashMap<>();
        Map<String, TaskOutcome> completed = new LinkedHashMap<>();
        Map<String, SubagentFailure> failures = new LinkedHashMap<>();
        try {
            for (Plan plan : active) {
                String name = plan.declaration().getName();
                AtomicInteger subCalls = callsByName.computeIfAbsent(name, k -> new AtomicInteger());
                submitted.add(completion.submit(() -> {
                    Instant started = Instant.now();
                    startedByName.put(name, started);
                    try {
                        Duration remaining = Duration.ofMillis(Math.max(1L, Duration.between(Instant.now(), deadline).toMillis()));
                        String roleBody = plan.declaration().getInlineAgentsBody();
                        String general = snapshot.instructions().isBlank()
                            ? roleBody
                            : snapshot.instructions() + "\n\n## 子智能体职责（" + name + "）\n" + roleBody;
                        RuleWorkspace.Snapshot subSnapshot = RuleWorkspace.buildSnapshot(general, plan.globalRules(), plan.repoRules());
                        Findings raw = runner.runWithBudget(
                            delegate, tools, data.resolve("runtime").resolve(name),
                            subSnapshot.prompt(), plan.tools(), session + "#" + name, previous,
                            roundsPerSubagent, remaining, totalCalls, subCalls, state);
                        Set<String> allowedRules = subSnapshot.ruleIds();
                        List<String> dropped = new ArrayList<>();
                        List<LineFinding> lines = new ArrayList<>();
                        for (LineFinding f : raw.lineFindings()) {
                            if (f == null) continue;
                            if (f.rule() != null && allowedRules.contains(f.rule())) lines.add(f); else dropped.add(f.rule());
                        }
                        List<PrFinding> prs = new ArrayList<>();
                        for (PrFinding f : raw.prFindings()) {
                            if (f == null) continue;
                            if (f.rule() != null && allowedRules.contains(f.rule())) prs.add(f); else dropped.add(f.rule());
                        }
                        return new TaskOutcome(
                            name,
                            new Findings(lines, prs),
                            new SubagentMetric(name, false, "", elapsed(started), subCalls.get(), lines.size() + prs.size()),
                            dropped
                        );
                    } catch (Throwable t) {
                        throw new SubagentException(name, t);
                    }
                }));
            }

            for (int i = 0; i < active.size(); i++) {
                long waitMs = Duration.between(Instant.now(), deadline).toMillis();
                Future<TaskOutcome> done;
                try {
                    if (waitMs <= 0) {
                        if (Thread.interrupted()) throw new InterruptedException();
                        done = completion.poll();
                    } else {
                        done = completion.poll(waitMs, TimeUnit.MILLISECONDS);
                    }
                } catch (InterruptedException e) {
                    submitted.forEach(f -> f.cancel(true));
                    // 总时限定时器先置到期标志再打断，借此区分到期和服务停止或评审取消
                    if (deadlineExpired.getAsBoolean()) {
                        drainReady(completion, completed, failures, callsByName, startedByName);
                        recordUnfinishedTimeouts(active, completed, failures, callsByName, startedByName);
                        if (!completed.isEmpty()) break;
                        Thread.currentThread().interrupt();
                        throw timedOut(active, plans, completed, failures, callsByName, startedByName);
                    }
                    Thread.currentThread().interrupt();
                    var metrics = failureMetrics(plans, completed, failures, callsByName, startedByName, null, null, INTERRUPTED_REASON);
                    throw new Failed("子智能体评审被中断：评审被取消或服务正在停止", metrics, e);
                }
                if (done == null) {
                    submitted.forEach(f -> f.cancel(true));
                    drainReady(completion, completed, failures, callsByName, startedByName);
                    recordUnfinishedTimeouts(active, completed, failures, callsByName, startedByName);
                    if (!completed.isEmpty()) break;
                    throw timedOut(active, plans, completed, failures, callsByName, startedByName);
                }
                try {
                    TaskOutcome outcome = done.get();
                    completed.put(outcome.name(), outcome);
                } catch (ExecutionException e) {
                    Throwable cause = unwrap(e.getCause());
                    String failedName = cause instanceof SubagentException se ? se.name : null;
                    Throwable root = cause instanceof SubagentException se ? se.getCause() : cause;
                    String reason = reason(root);
                    if (failedName == null || isFatal(root)) {
                        submitted.forEach(f -> f.cancel(true));
                        var metrics = failureMetrics(plans, completed, failures, callsByName, startedByName, failedName, reason,
                            failedName == null ? "因其他子智能体失败已取消" : "因「" + label(failedName) + "」失败已取消");
                        String who = failedName == null ? "" : label(failedName);
                        throw new Failed("子智能体评审失败：" + who + "（" + reason + "）", metrics, root);
                    }
                    if (TIMEOUT_REASON.equals(reason) || deadlineExpired.getAsBoolean()) {
                        failures.putIfAbsent(failedName, new SubagentFailure(TIMEOUT_REASON,
                            root instanceof TimeoutException ? root : new TimeoutException("子智能体评审超时"),
                            elapsed(startedByName.get(failedName)), usedCalls(callsByName, failedName)));
                        submitted.forEach(f -> f.cancel(true));
                        drainReady(completion, completed, failures, callsByName, startedByName);
                        recordUnfinishedTimeouts(active, completed, failures, callsByName, startedByName);
                        if (!completed.isEmpty()) break;
                        throw timedOut(active, plans, completed, failures, callsByName, startedByName);
                    }
                    failures.put(failedName, new SubagentFailure(reason, root,
                        elapsed(startedByName.get(failedName)), usedCalls(callsByName, failedName)));
                }
            }

            List<LineFinding> allLines = new ArrayList<>();
            List<PrFinding> allPrs = new ArrayList<>();
            List<SubagentMetric> metrics = new ArrayList<>();
            List<String> discarded = new ArrayList<>();
            Map<String, Integer> outOfScope = new LinkedHashMap<>();
            Map<String,String> ruleAgents = new LinkedHashMap<>();
            List<String> failedParts = new ArrayList<>();
            Throwable firstCause = null;
            for (Plan plan : plans) {
                String name = plan.declaration().getName();
                if (plan.skipReason() != null) {
                    metrics.add(new SubagentMetric(name, true, plan.skipReason(), 0L, 0, 0));
                } else if (completed.containsKey(name)) {
                    TaskOutcome outcome = completed.get(name);
                    plan.globalRules().forEach(rule -> ruleAgents.put(rule.id(), name));
                    plan.repoRules().forEach(rule -> ruleAgents.put(rule.id(), name));
                    allLines.addAll(outcome.findings().lineFindings());
                    allPrs.addAll(outcome.findings().prFindings());
                    metrics.add(outcome.metric());
                    for (String rule : outcome.dropped()) {
                        boolean safe = rule != null && SAFE_RULE_ID.matcher(rule).matches();
                        discarded.add("子智能体越界意见（" + name + " 报告了 " + (safe ? rule : "无效规则") + "）");
                        if (safe) outOfScope.merge(rule, 1, Integer::sum);
                    }
                } else {
                    SubagentFailure failed = failures.get(name);
                    String reason = failed == null ? "未完成" : failed.reason();
                    if (firstCause == null && failed != null) firstCause = failed.cause();
                    metrics.add(new SubagentMetric(name, false, "",
                        failed == null ? elapsed(startedByName.get(name)) : failed.elapsedMs(),
                        failed == null ? usedCalls(callsByName, name) : failed.calls(),
                        0, "FAILED", reason));
                    failedParts.add(label(name) + "（" + reason + "）");
                }
            }
            if (completed.isEmpty()) {
                throw new Failed("子智能体评审失败：" + String.join("；", failedParts), metrics, firstCause);
            }
            String partialFailure = failedParts.isEmpty() ? "" : "部分子智能体未完成：" + String.join("；", failedParts);
            return new Result(new Findings(List.copyOf(allLines), List.copyOf(allPrs)), List.copyOf(metrics), discarded, outOfScope, partialFailure, ruleAgents);
        } finally {
            pool.shutdownNow();
        }
    }

    static final String TIMEOUT_REASON = "超时（超过整次评审的总时限仍未完成）";
    static final String INTERRUPTED_REASON = "评审被取消或服务停止，已中断";

    /** 全局性配置或鉴权失败会影响全部子智能体，直接快速失败并取消其余任务；按错误类别判断，不看原因文案。 */
    static boolean isFatal(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof ModelReview.ModelFailure f) return f.global();
        }
        return false;
    }

    private static int usedCalls(Map<String, AtomicInteger> calls, String name) {
        return calls.containsKey(name) ? calls.get(name).get() : 0;
    }

    private static void drainReady(ExecutorCompletionService<TaskOutcome> completion,
                                   Map<String, TaskOutcome> completed,
                                   Map<String, SubagentFailure> failures,
                                   Map<String, AtomicInteger> calls, Map<String, Instant> started) {
        Future<TaskOutcome> ready;
        while ((ready = completion.poll()) != null) {
            try {
                TaskOutcome outcome = ready.get();
                completed.putIfAbsent(outcome.name(), outcome);
            } catch (ExecutionException e) {
                Throwable cause = unwrap(e.getCause());
                String name = cause instanceof SubagentException se ? se.name : null;
                Throwable root = cause instanceof SubagentException se ? se.getCause() : cause;
                if (name != null) {
                    failures.putIfAbsent(name, new SubagentFailure(reason(root), root,
                        elapsed(started.get(name)), usedCalls(calls, name)));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (CancellationException ignored) {}
        }
    }

    private static void recordUnfinishedTimeouts(List<Plan> active, Map<String, TaskOutcome> completed,
                                                 Map<String, SubagentFailure> failures,
                                                 Map<String, AtomicInteger> calls, Map<String, Instant> started) {
        for (Plan plan : active) {
            String name = plan.declaration().getName();
            if (!completed.containsKey(name) && !failures.containsKey(name)) {
                failures.put(name, new SubagentFailure(TIMEOUT_REASON, new TimeoutException("子智能体评审超时"),
                    elapsed(started.get(name)), usedCalls(calls, name)));
            }
        }
    }

    private static Failed timedOut(List<Plan> active, List<Plan> plans, Map<String, TaskOutcome> completed,
                                   Map<String, SubagentFailure> failures,
                                   Map<String, AtomicInteger> calls, Map<String, Instant> started) {
        List<String> timedOutLabels = new ArrayList<>();
        List<String> otherFailed = new ArrayList<>();
        for (Plan plan : active) {
            String name = plan.declaration().getName();
            if (completed.containsKey(name)) continue;
            SubagentFailure recorded = failures.get(name);
            if (recorded == null || TIMEOUT_REASON.equals(recorded.reason())) {
                timedOutLabels.add(label(name));
            } else {
                otherFailed.add(label(name) + "（" + recorded.reason() + "）");
            }
        }
        var metrics = failureMetrics(plans, completed, failures, calls, started, null, null, TIMEOUT_REASON);
        StringBuilder message = new StringBuilder("子智能体评审超时：")
            .append(String.join("、", timedOutLabels)).append(" 未在总时限内完成");
        if (!otherFailed.isEmpty()) {
            message.append("；其余失败：").append(String.join("；", otherFailed));
        }
        return new Failed(message.toString(), metrics, new TimeoutException("子智能体评审超时"));
    }
    private static final Map<String, String> LABELS = Map.of(
        "security", "安全", "testing", "测试覆盖", "style", "风格与聚焦", "team", "仓库专属规则", "verifier", "独立复审");

    public static String label(String name) { return LABELS.getOrDefault(name, name); }

    private static long elapsed(Instant started) {
        return started == null ? 0L : Math.max(0L, Duration.between(started, Instant.now()).toMillis());
    }

    private static final class SubagentException extends Exception {
        final String name;
        SubagentException(String name, Throwable cause) { super(cause); this.name = name; }
    }

    /** 失败时每个子智能体的状态：已完成的保留统计，已失败的保留各自原因，其余标为已取消或超时。 */
    private static List<SubagentMetric> failureMetrics(List<Plan> plans, Map<String, TaskOutcome> completed,
                                                       Map<String, SubagentFailure> priorFailures,
                                                       Map<String, AtomicInteger> calls, Map<String, Instant> started,
                                                       String failedName, String failedReason, String othersReason) {
        List<SubagentMetric> metrics = new ArrayList<>();
        for (Plan plan : plans) {
            String name = plan.declaration().getName();
            if (plan.skipReason() != null) {
                metrics.add(new SubagentMetric(name, true, plan.skipReason(), 0L, 0, 0));
                continue;
            }
            TaskOutcome outcome = completed.get(name);
            if (outcome != null) { metrics.add(outcome.metric()); continue; }
            SubagentFailure recorded = priorFailures.get(name);
            if (recorded != null) {
                metrics.add(new SubagentMetric(name, false, "", recorded.elapsedMs(), recorded.calls(), 0, "FAILED", recorded.reason()));
                continue;
            }
            int used = usedCalls(calls, name);
            long ms = elapsed(started.get(name));
            if (name.equals(failedName)) {
                metrics.add(new SubagentMetric(name, false, "", ms, used, 0, "FAILED", failedReason));
            } else if (TIMEOUT_REASON.equals(othersReason)) {
                metrics.add(new SubagentMetric(name, false, "", ms, used, 0, "FAILED", othersReason));
            } else {
                metrics.add(new SubagentMetric(name, false, "", ms, used, 0, "CANCELLED", othersReason));
            }
        }
        return List.copyOf(metrics);
    }

    /** 原因只取本服务定义的类别，不透出模型返回正文、异常消息中的数据或凭据。 */
    static String reason(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof ModelReview.ModelFailure f) return f.getMessage();
            if (t instanceof TimeoutException) return TIMEOUT_REASON;
            if (t instanceof com.fasterxml.jackson.core.JsonProcessingException) return "模型输出结构无效";
            if (t instanceof IllegalArgumentException && "模型输出格式错误".equals(t.getMessage())) return "模型输出结构无效";
            if (t instanceof InterruptedException || t instanceof CancellationException) return "执行被中断";
        }
        return "内部错误（" + (error == null ? "未知" : error.getClass().getSimpleName()) + "）";
    }

    private static Throwable unwrap(Throwable t) {
        Throwable cur = t;
        while (cur instanceof CompletionException || cur instanceof ExecutionException) {
            if (cur.getCause() == null) break;
            cur = cur.getCause();
        }
        return cur;
    }

    private static List<Plan> buildPlans(Map<String, SubagentDeclaration> loaded,
                                         RuleWorkspace.Snapshot snapshot,
                                         List<ChangedFile> reviewableFiles) throws Failed {
        Map<String, RuleWorkspace.Rule> globalById = new LinkedHashMap<>();
        for (RuleWorkspace.Rule r : snapshot.globalRules()) globalById.put(r.id(), r);

        Set<String> claimed = new HashSet<>();
        Map<String, List<RuleWorkspace.Rule>> globalBuckets = new LinkedHashMap<>();
        for (String name : List.of("security", "testing", "style")) {
            SubagentDeclaration decl = loaded.get(name);
            if (decl == null) continue;
            List<RuleWorkspace.Rule> bucket = new ArrayList<>();
            List<String> skills = decl.getSkills() == null ? List.of() : decl.getSkills();
            for (String skill : skills) {
                RuleWorkspace.Rule rule = globalById.get(skill);
                if (rule != null && claimed.add(rule.id())) bucket.add(rule);
            }
            globalBuckets.put(name, bucket);
        }
        List<RuleWorkspace.Rule> styleBucket = globalBuckets.computeIfAbsent("style", k -> new ArrayList<>());
        for (RuleWorkspace.Rule r : snapshot.globalRules()) {
            if (claimed.add(r.id())) styleBucket.add(r);
        }

        List<Plan> plans = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (String name : ORDER) {
            SubagentDeclaration decl = loaded.get(name);
            List<RuleWorkspace.Rule> assignedGlobal = List.copyOf(globalBuckets.getOrDefault(name, List.of()));
            List<RuleWorkspace.Rule> assignedRepo = "team".equals(name) ? snapshot.repoRules() : List.of();
            if (decl == null) {
                if (!assignedGlobal.isEmpty() || !assignedRepo.isEmpty()) missing.add(name);
                continue;
            }
            Set<String> allowedTools = resolveTools(decl);
            String skip = skipReason(name, assignedGlobal, assignedRepo, reviewableFiles);
            plans.add(new Plan(decl, assignedGlobal, assignedRepo, allowedTools, skip));
        }
        if (!missing.isEmpty()) throw missingDeclarations(missing, plans);
        return plans;
    }

    /** 分到了规则却缺少声明文件时整次评审失败，记录缺了哪个文件，其余子智能体记为未执行。 */
    private static Failed missingDeclarations(List<String> missing, List<Plan> plans) {
        Map<String, Plan> byName = new HashMap<>();
        for (Plan p : plans) byName.put(p.declaration().getName(), p);
        String first = label(missing.get(0));
        List<SubagentMetric> metrics = new ArrayList<>();
        for (String name : ORDER) {
            Plan plan = byName.get(name);
            if (missing.contains(name)) {
                metrics.add(new SubagentMetric(name, false, "", 0L, 0, 0, "FAILED", "缺少声明文件 " + name + ".md，分到的规则无法评审"));
            } else if (plan != null && plan.skipReason() != null) {
                metrics.add(new SubagentMetric(name, true, plan.skipReason(), 0L, 0, 0));
            } else if (plan != null) {
                metrics.add(new SubagentMetric(name, false, "", 0L, 0, 0, "CANCELLED", "因「" + first + "」缺少声明文件未执行"));
            }
        }
        String files = String.join("、", missing.stream().map(n -> n + ".md").toList());
        String who = String.join("、", missing.stream().map(SubagentReview::label).toList());
        return new Failed("子智能体评审失败：" + who + "（缺少声明文件 " + files + "）", metrics,
            new IllegalStateException("缺少子智能体声明文件：" + files));
    }

    private static Set<String> resolveTools(SubagentDeclaration decl) {
        if (decl.getTools() == null || decl.getTools().isEmpty()) return ModelReview.ALLOWED_TOOLS;
        Set<String> intersection = new LinkedHashSet<>();
        for (String t : decl.getTools()) {
            if (ModelReview.ALLOWED_TOOLS.contains(t)) intersection.add(t);
        }
        return intersection.isEmpty() ? ModelReview.ALLOWED_TOOLS : Set.copyOf(intersection);
    }

    static String skipReason(String subagentName, List<RuleWorkspace.Rule> globalRules,
                             List<RuleWorkspace.Rule> repoRules, List<ChangedFile> reviewableFiles) {
        if (globalRules.isEmpty() && repoRules.isEmpty()) return "未启用对应规则";
        if (reviewableFiles == null || reviewableFiles.isEmpty()) return "无可审查文本改动";
        if (!"security".equals(subagentName) && !"team".equals(subagentName)) {
            if (reviewableFiles.stream().allMatch(f -> isDoc(f.path()))) return "纯文档改动跳过";
            if (reviewableFiles.stream().allMatch(f -> isDoc(f.path()) || isConfig(f.path()))) return "纯配置改动跳过";
        }
        return null;
    }

    private static final Set<String> BUILD_FILES = Set.of(
        "pom.xml", "build.xml", "build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts",
        "package.json", "constraints.txt", "pyproject.toml", "setup.cfg", "pipfile", "go.mod", "cargo.toml",
        "gemfile", "composer.json", "cmakelists.txt", "makefile", "dockerfile");

    /** 构建与依赖文件会改变构建结果或依赖，按代码对待，既不算文档也不算配置。 */
    static boolean isBuild(String path) {
        if (path == null || path.isBlank()) return false;
        String lower = path.toLowerCase(Locale.ROOT);
        String base = lower.substring(lower.lastIndexOf('/') + 1);
        if (BUILD_FILES.contains(base)) return true;
        if (base.endsWith(".cmake") || base.endsWith(".csproj") || base.endsWith(".fsproj") || base.endsWith(".vbproj")) return true;
        if (base.endsWith(".txt") && (base.startsWith("requirements") || lower.contains("/requirements/") || lower.startsWith("requirements/"))) return true;
        return false;
    }

    static boolean isDoc(String path) {
        if (path == null || path.isBlank() || isBuild(path)) return false;
        String lower = path.toLowerCase(Locale.ROOT);
        String base = lower.substring(lower.lastIndexOf('/') + 1);
        if (lower.endsWith(".md") || lower.endsWith(".markdown") || lower.endsWith(".mdx") ||
            lower.endsWith(".txt") || lower.endsWith(".rst") || lower.endsWith(".adoc") || lower.endsWith(".asciidoc")) {
            return true;
        }
        return base.equals("license") || base.startsWith("license.") ||
               base.equals("notice") || base.startsWith("changelog") || base.startsWith("readme");
    }

    static boolean isConfig(String path) {
        if (path == null || path.isBlank() || isBuild(path)) return false;
        String lower = path.toLowerCase(Locale.ROOT);
        String base = lower.substring(lower.lastIndexOf('/') + 1);
        return lower.endsWith(".json") || lower.endsWith(".yaml") || lower.endsWith(".yml") ||
               lower.endsWith(".toml") || lower.endsWith(".xml") || lower.endsWith(".ini") ||
               lower.endsWith(".properties") || lower.endsWith(".conf") || lower.endsWith(".config") ||
               base.equals(".gitignore") || base.equals(".gitattributes") || base.equals(".editorconfig");
    }
}

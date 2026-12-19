package dev.prreview.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.finding.*;
import dev.prreview.tools.ReviewTools;
import dev.prreview.workspace.SafeFiles;
import io.agentscope.core.message.*;
import io.agentscope.core.model.*;
import io.agentscope.core.state.InMemoryAgentStateStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

class SubagentReviewTest {
    @TempDir Path dir;
    final ObjectMapper mapper = new ObjectMapper();

    @Test void loadsMarkdownDeclarationsIsolatesRulesRunsInParallelAndTracksMetrics() throws Exception {
        Path code = Files.createDirectories(dir.resolve("code/src"));
        Files.writeString(code.resolve("App.java"), "class App {\n  String token = \"secret_value_12345\";\n}\n");
        var workspace = new RuleWorkspace(dir);
        workspace.create("# R11 自定义接口规范\n\n检查接口返回值。");
        var repoRules = RepoRuleLoader.load("owner/repo", Map.of(
            "tx-rule.md", "# 事务检查\n\n默认严重度：P1\n\n判为问题：缺少事务边界\n\n不判为问题：只读查询\n"
        ));
        var snapshot = workspace.snapshot().withRepoRules(repoRules);

        var changed = List.of(new ChangedFile("src/App.java", "added",
            "@@ -0,0 +1,3 @@\n+class App {\n+  String token = \"secret_value_12345\";\n+}\n", 3, 0));
        var tools = new ReviewTools(new SafeFiles(dir.resolve("code"), 8000, 20), Map.of("title", "feat"), changed, changed, 8000);

        Map<String, String> promptsBySubagent = new ConcurrentHashMap<>();
        CyclicBarrier barrier = new CyclicBarrier(4);
        Model parallelModel = new Model() {
            public String getModelName() { return "fixture-parallel"; }
            public Flux<ChatResponse> stream(List<Msg> msgs, List<ToolSchema> schema, GenerateOptions opts) {
                return Flux.defer(() -> {
                    String allText = String.join("\n", msgs.stream().map(Msg::getTextContent).filter(Objects::nonNull).toList());
                    String bucket = allText.contains("[R2]") ? "security" : allText.contains("[R5]") ? "testing"
                        : allText.contains("[REPO:tx-rule]") ? "team" : "style";
                    promptsBySubagent.put(bucket, allText);
                    try { barrier.await(3, TimeUnit.SECONDS); }
                    catch (Exception e) { return Flux.error(new AssertionError("四个子智能体未并行执行", e)); }
                    String json = switch (bucket) {
                        case "security" -> "{\"lineFindings\":[{\"path\":\"src/App.java\",\"line\":2,\"severity\":\"P0\",\"rule\":\"R2\",\"evidence\":\"String token = \\\"secret_value_12345\\\";\",\"suggestion\":\"移除硬编码密钥\"}],\"prFindings\":[]}";
                        case "testing" -> "{\"lineFindings\":[],\"prFindings\":[{\"severity\":\"P1\",\"rule\":\"R5\",\"files\":[\"src/App.java\"],\"reason\":\"新增类缺少单元测试\",\"suggestion\":\"补充 AppTest\"}]}";
                        case "team" -> "{\"lineFindings\":[{\"path\":\"src/App.java\",\"line\":1,\"severity\":\"P1\",\"rule\":\"REPO:tx-rule\",\"evidence\":\"class App {\",\"suggestion\":\"明确事务边界\"}],\"prFindings\":[]}";
                        default -> "{\"lineFindings\":[{\"path\":\"src/App.java\",\"line\":1,\"severity\":\"P2\",\"rule\":\"R11\",\"evidence\":\"class App {\",\"suggestion\":\"补充接口返回值检查\"}],\"prFindings\":[]}";
                    };
                    return Flux.just(ChatResponse.builder().id(bucket).content(List.<ContentBlock>of(TextBlock.builder().text(json).build())).build());
                });
            }
        };

        var totalCalls = new AtomicInteger();
        var run = new SubagentReview(mapper).run(parallelModel, tools, dir, workspace.subagentsDirectory(),
            snapshot, changed, "owner/repo#1", Map.of(), 12, Duration.ofSeconds(8), totalCalls, new InMemoryAgentStateStore());

        assertThat(totalCalls.get()).isEqualTo(4);
        assertThat(promptsBySubagent.get("security")).contains("[R2]").doesNotContain("[R5]", "[R1]", "[R7]", "[R10]", "[R11]", "[REPO:tx-rule]");
        assertThat(promptsBySubagent.get("testing")).contains("[R5]").doesNotContain("[R2]", "[R1]", "[R7]", "[R10]", "[R11]", "[REPO:tx-rule]");
        assertThat(promptsBySubagent.get("style")).contains("[R1]", "[R3]", "[R4]", "[R6]", "[R7]", "[R8]", "[R9]", "[R10]", "[R11]")
            .doesNotContain("[R2]", "[R5]", "[REPO:tx-rule]", "缺少事务边界");
        assertThat(promptsBySubagent.get("team")).contains("[REPO:tx-rule]", "缺少事务边界", "不可信")
            .doesNotContain("[R1]", "[R2]", "[R3]", "[R4]", "[R5]", "[R6]", "[R7]", "[R8]", "[R9]", "[R10]", "[R11]");

        assertThat(run.findings().lineFindings()).extracting(LineFinding::rule).containsExactlyInAnyOrder("R2", "R11", "REPO:tx-rule");
        assertThat(run.findings().prFindings()).extracting(PrFinding::rule).containsExactly("R5");
        assertThat(run.metrics()).extracting(SubagentReview.SubagentMetric::name).containsExactly("security", "testing", "style", "team");
        assertThat(run.metrics()).hasSize(4).allSatisfy(m -> {
            assertThat(m.skipped()).isFalse();
            assertThat(m.modelCalls()).isEqualTo(1);
            assertThat(m.findingCount()).isEqualTo(1);
        });
    }

    @Test void pureDocsOrPureConfigSkipsTestingAndStyleSubagents() throws Exception {
        Path code = Files.createDirectories(dir.resolve("docs-repo/docs"));
        Files.writeString(code.resolve("guide.md"), "# 部署说明\n");
        var workspace = new RuleWorkspace(dir);
        var snapshot = workspace.snapshot();

        var docChange = List.of(new ChangedFile("docs/guide.md", "modified", "@@ -1 +1,2 @@\n # 部署说明\n+补充章节\n", 1, 0));
        var tools = new ReviewTools(new SafeFiles(dir.resolve("docs-repo"), 8000, 20), Map.of(), docChange, docChange, 8000);
        var invokedPrompts = new CopyOnWriteArrayList<String>();
        Model model = new Model() {
            public String getModelName() { return "fixture"; }
            public Flux<ChatResponse> stream(List<Msg> msgs, List<ToolSchema> schema, GenerateOptions opts) {
                invokedPrompts.add(String.join("\n", msgs.stream().map(Msg::getTextContent).filter(Objects::nonNull).toList()));
                return Flux.just(ChatResponse.builder().id("sec").content(List.<ContentBlock>of(
                    TextBlock.builder().text("{\"lineFindings\":[],\"prFindings\":[]}").build())).build());
            }
        };

        var totalCalls = new AtomicInteger();
        var run = new SubagentReview(mapper).run(model, tools, dir, workspace.subagentsDirectory(),
            snapshot, docChange, "owner/repo#2", Map.of(), 12, Duration.ofSeconds(5), totalCalls, new InMemoryAgentStateStore());

        assertThat(totalCalls.get()).isEqualTo(1);
        assertThat(invokedPrompts).singleElement().satisfies(p -> assertThat(p).contains("[R2]").doesNotContain("[R5]", "[R1]"));
        assertThat(run.metrics()).filteredOn(SubagentReview.SubagentMetric::skipped)
            .extracting(SubagentReview.SubagentMetric::name)
            .containsExactlyInAnyOrder("testing", "style", "team");
    }

    @Test void buildAndDependencyFilesAreNeitherDocsNorConfigSoNothingIsSkipped() {
        var rules = List.of(new RuleWorkspace.Rule("R1", "x"));
        java.util.function.Function<List<String>, String> skip = paths -> SubagentReview.skipReason("style", rules, List.of(),
            paths.stream().map(p -> new ChangedFile(p, "modified", "@@ -1 +1 @@\n-a\n+b\n", 1, 1)).toList());
        for (String build : List.of("pom.xml", "sub/pom.xml", "build.gradle", "build.gradle.kts", "settings.gradle.kts",
                "package.json", "web/package.json", "requirements.txt", "requirements-dev.txt", "requirements/prod.txt",
                "constraints.txt", "pyproject.toml", "setup.cfg", "Pipfile", "go.mod", "Cargo.toml", "Gemfile",
                "composer.json", "CMakeLists.txt", "cmake/deps.cmake", "Makefile", "Dockerfile", "app.csproj")) {
            assertThat(skip.apply(List.of(build))).as(build).isNull();
            assertThat(skip.apply(List.of("README.md", build))).as("README.md + " + build).isNull();
            assertThat(SubagentReview.skipReason("testing", rules, List.of(),
                List.of(new ChangedFile(build, "modified", "@@ -1 +1 @@\n-a\n+b\n", 1, 1)))).as("testing " + build).isNull();
        }
        assertThat(skip.apply(List.of("README.md", "docs/notes.txt", "docs/requirements.md"))).isEqualTo("纯文档改动跳过");
        assertThat(skip.apply(List.of("src/main/resources/application.yml", "README.md"))).isEqualTo("纯配置改动跳过");
    }

    @Test void outOfScopeFindingsAreDroppedButReportedAsDiscarded() throws Exception {
        Path code = Files.createDirectories(dir.resolve("scope-code"));
        Files.writeString(code.resolve("Main.java"), "class Main {}\n");
        var workspace = new RuleWorkspace(dir);
        var changed = List.of(new ChangedFile("Main.java", "added", "@@ -0,0 +1 @@\n+class Main {}\n", 1, 0));
        var tools = new ReviewTools(new SafeFiles(code, 8000, 20), Map.of(), changed, changed, 8000);
        Model model = new Model() {
            public String getModelName() { return "fixture"; }
            public Flux<ChatResponse> stream(List<Msg> msgs, List<ToolSchema> schema, GenerateOptions opts) {
                String allText = String.join("\n", msgs.stream().map(Msg::getTextContent).filter(Objects::nonNull).toList());
                String json = allText.contains("[R2]") || allText.contains("[R5]") ? "{\"lineFindings\":[],\"prFindings\":[]}"
                    : "{\"lineFindings\":[{\"path\":\"Main.java\",\"line\":1,\"severity\":\"P0\",\"rule\":\"R2\",\"evidence\":\"class Main {}\",\"suggestion\":\"越权\"},"
                    + "{\"path\":\"Main.java\",\"line\":1,\"severity\":\"P1\",\"rule\":\"<bad>\",\"evidence\":\"class Main {}\",\"suggestion\":\"无效\"}],"
                    + "\"prFindings\":[{\"severity\":\"P1\",\"rule\":\"R5\",\"files\":[\"Main.java\"],\"reason\":\"越权\",\"suggestion\":\"越权\"}]}";
                return Flux.just(ChatResponse.builder().id("x").content(List.<ContentBlock>of(TextBlock.builder().text(json).build())).build());
            }
        };
        var run = new SubagentReview(mapper).run(model, tools, dir, workspace.subagentsDirectory(),
            workspace.snapshot(), changed, "owner/repo#9", Map.of(), 4, Duration.ofSeconds(5), new AtomicInteger(), new InMemoryAgentStateStore());
        assertThat(run.findings().lineFindings()).isEmpty();
        assertThat(run.findings().prFindings()).isEmpty();
        assertThat(run.discarded()).containsExactly(
            "子智能体越界意见（style 报告了 R2）", "子智能体越界意见（style 报告了 无效规则）", "子智能体越界意见（style 报告了 R5）");
        assertThat(run.outOfScope()).containsEntry("R2", 1).containsEntry("R5", 1).hasSize(2);
    }

    private Model toolThenAnswerModel(Map<String, AtomicInteger> callsPerSubagent) {
        return new Model() {
            public String getModelName() { return "fixture"; }
            public Flux<ChatResponse> stream(List<Msg> msgs, List<ToolSchema> schema, GenerateOptions opts) {
                String allText = String.join("\n", msgs.stream().map(Msg::getTextContent).filter(Objects::nonNull).toList());
                String bucket = allText.contains("[R2]") ? "security" : allText.contains("[R5]") ? "testing" : "style";
                int n = callsPerSubagent.computeIfAbsent(bucket, k -> new AtomicInteger()).incrementAndGet();
                List<ContentBlock> content = n == 1
                    ? List.of(ToolUseBlock.builder().id(bucket + "-tool").name("list_changed_files").input(Map.of()).content("{}").build())
                    : List.of(TextBlock.builder().text("{\"lineFindings\":[],\"prFindings\":[]}").build());
                return Flux.just(ChatResponse.builder().id(bucket + n).content(content).build());
            }
        };
    }

    @Test void eachSubagentHasItsOwnRoundBudgetSoTheyDoNotStarveEachOther() throws Exception {
        Path code = Files.createDirectories(dir.resolve("budget-code"));
        Files.writeString(code.resolve("Main.java"), "class Main {}\n");
        var workspace = new RuleWorkspace(dir);
        var changed = List.of(new ChangedFile("Main.java", "added", "@@ -0,0 +1 @@\n+class Main {}\n", 1, 0));
        var tools = new ReviewTools(new SafeFiles(code, 8000, 20), Map.of(), changed, changed, 8000);

        var perSubagent = new ConcurrentHashMap<String, AtomicInteger>();
        var calls = new AtomicInteger();
        var run = new SubagentReview(mapper).run(toolThenAnswerModel(perSubagent), tools, dir, workspace.subagentsDirectory(),
            workspace.snapshot(), changed, "owner/repo#3", Map.of(), 2, Duration.ofSeconds(5), calls, new InMemoryAgentStateStore());
        assertThat(calls.get()).isEqualTo(6);
        assertThat(run.metrics()).filteredOn(m -> !m.skipped()).hasSize(3).allSatisfy(m -> assertThat(m.modelCalls()).isEqualTo(2));
    }

    @Test void aSubagentExceedingItsOwnRoundBudgetFailsTheReview() throws Exception {
        Path code = Files.createDirectories(dir.resolve("budget-code-2"));
        Files.writeString(code.resolve("Main.java"), "class Main {}\n");
        var workspace = new RuleWorkspace(dir);
        var changed = List.of(new ChangedFile("Main.java", "added", "@@ -0,0 +1 @@\n+class Main {}\n", 1, 0));
        var tools = new ReviewTools(new SafeFiles(code, 8000, 20), Map.of(), changed, changed, 8000);

        var calls = new AtomicInteger();
        var perSubagent = new ConcurrentHashMap<String, AtomicInteger>();
        assertThatThrownBy(() -> new SubagentReview(mapper).run(toolThenAnswerModel(perSubagent), tools, dir, workspace.subagentsDirectory(),
            workspace.snapshot(), changed, "owner/repo#4", Map.of(), 1, Duration.ofSeconds(5), calls, new InMemoryAgentStateStore()))
            .isInstanceOf(Exception.class);
        assertThat(perSubagent.values()).allSatisfy(n -> assertThat(n.get()).isLessThanOrEqualTo(1));
        assertThat(calls.get()).isLessThanOrEqualTo(3);
    }

    @Test @org.junit.jupiter.api.Timeout(4)
    void fatalAuthFailureInOneSubagentFailsFastAndCancelsSiblings() throws Exception {
        Path code = Files.createDirectories(dir.resolve("failfast-code"));
        Files.writeString(code.resolve("Main.java"), "class Main {}\n");
        var workspace = new RuleWorkspace(dir);
        var changed = List.of(new ChangedFile("Main.java", "added", "@@ -0,0 +1 @@\n+class Main {}\n", 1, 0));
        var tools = new ReviewTools(new SafeFiles(code, 8000, 20), Map.of(), changed, changed, 8000);
        CountDownLatch slowStarted = new CountDownLatch(1);
        CountDownLatch slowInterrupted = new CountDownLatch(1);
        Model model = new Model() {
            public String getModelName() { return "fixture"; }
            public Flux<ChatResponse> stream(List<Msg> msgs, List<ToolSchema> schema, GenerateOptions opts) {
                return Flux.defer(() -> {
                    String allText = String.join("\n", msgs.stream().map(Msg::getTextContent).filter(Objects::nonNull).toList());
                    if (allText.contains("[R2]")) {
                        slowStarted.countDown();
                        try { Thread.sleep(10_000); }
                        catch (InterruptedException e) { slowInterrupted.countDown(); Thread.currentThread().interrupt(); }
                        return Flux.error(new IllegalStateException("interrupted"));
                    }
                    if (allText.contains("[R1]")) {
                        try { slowStarted.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                        return Flux.error(new SubagentFailureRecordTest.HttpFailure(401));
                    }
                    return Flux.just(ChatResponse.builder().id("ok").content(List.<ContentBlock>of(
                        TextBlock.builder().text("{\"lineFindings\":[],\"prFindings\":[]}").build())).build());
                });
            }
        };

        long startMs = System.currentTimeMillis();
        assertThatThrownBy(() -> new SubagentReview(mapper).run(model, tools, dir, workspace.subagentsDirectory(),
            workspace.snapshot(), changed, "owner/repo#5", Map.of(), 4, Duration.ofSeconds(10), new AtomicInteger(), new InMemoryAgentStateStore()))
            .isInstanceOf(SubagentReview.Failed.class)
            .hasMessageContaining("模型认证失败");
        long elapsedMs = System.currentTimeMillis() - startMs;
        assertThat(elapsedMs).isLessThan(3000L);
        assertThat(slowInterrupted.await(2, TimeUnit.SECONDS)).isTrue();
    }

    @Test void recoverableFailureInOneSubagentDegradesAndKeepsCompletedSubagentFindings() throws Exception {
        Path code = Files.createDirectories(dir.resolve("degrade-code"));
        Files.writeString(code.resolve("Main.java"), "class Main {\n  String k = \"secret_value_12345\";\n}\n");
        var workspace = new RuleWorkspace(dir);
        var changed = List.of(new ChangedFile("Main.java", "added",
            "@@ -0,0 +1,3 @@\n+class Main {\n+  String k = \"secret_value_12345\";\n+}\n", 3, 0));
        var tools = new ReviewTools(new SafeFiles(code, 8000, 20), Map.of(), changed, changed, 8000);
        Model model = new Model() {
            public String getModelName() { return "fixture"; }
            public Flux<ChatResponse> stream(List<Msg> msgs, List<ToolSchema> schema, GenerateOptions opts) {
                String allText = String.join("\n", msgs.stream().map(Msg::getTextContent).filter(Objects::nonNull).toList());
                if (allText.contains("[R2]")) {
                    return Flux.just(ChatResponse.builder().id("sec").content(List.<ContentBlock>of(
                        TextBlock.builder().text("{\"lineFindings\":[{\"path\":\"Main.java\",\"line\":2,\"severity\":\"P0\",\"rule\":\"R2\",\"evidence\":\"String k = \\\"secret_value_12345\\\";\",\"suggestion\":\"移除密钥\"}],\"prFindings\":[]}").build())).build());
                }
                if (allText.contains("[R5]")) {
                    return Flux.just(ChatResponse.builder().id("test").content(List.<ContentBlock>of(
                        TextBlock.builder().text("{\"lineFindings\":[],\"prFindings\":[{\"severity\":\"P1\",\"rule\":\"R5\",\"files\":[\"Main.java\"],\"reason\":\"缺少测试\",\"suggestion\":\"补测试\"}]}").build())).build());
                }
                return Flux.just(ChatResponse.builder().id("style-tool").content(List.<ContentBlock>of(
                    ToolUseBlock.builder().id("t1").name("list_changed_files").input(Map.of()).content("{}").build())).build());
            }
        };

        var run = new SubagentReview(mapper).run(model, tools, dir, workspace.subagentsDirectory(),
            workspace.snapshot(), changed, "owner/repo#11", Map.of(), 1, Duration.ofSeconds(5), new AtomicInteger(), new InMemoryAgentStateStore());
        assertThat(run.isPartial()).isTrue();
        assertThat(run.partialFailure()).contains("部分子智能体未完成").contains("风格与聚焦").contains("模型轮数已达上限");
        assertThat(run.findings().lineFindings()).extracting(LineFinding::rule).containsExactly("R2");
        assertThat(run.findings().prFindings()).extracting(PrFinding::rule).containsExactly("R5");
        assertThat(run.metrics()).filteredOn(m -> m.name().equals("style")).singleElement()
            .satisfies(m -> assertThat(m.status()).isEqualTo("FAILED"));
        assertThat(run.metrics()).filteredOn(m -> m.name().equals("security")).singleElement()
            .satisfies(m -> assertThat(m.status()).isEqualTo("SUCCESS"));
    }

    @Test void missingSubagentDeclarationWithAssignedRulesFailsInsteadOfDroppingRules() throws Exception {
        Path code = Files.createDirectories(dir.resolve("missing-decl"));
        Files.writeString(code.resolve("Main.java"), "class Main {}\n");
        var workspace = new RuleWorkspace(dir);
        Files.delete(workspace.subagentsDirectory().resolve("style.md"));
        var changed = List.of(new ChangedFile("Main.java", "added", "@@ -0,0 +1 @@\n+class Main {}\n", 1, 0));
        var tools = new ReviewTools(new SafeFiles(code, 8000, 20), Map.of(), changed, changed, 8000);
        Model model = new Model() {
            public String getModelName() { return "fixture"; }
            public Flux<ChatResponse> stream(List<Msg> msgs, List<ToolSchema> schema, GenerateOptions opts) {
                return Flux.just(ChatResponse.builder().id("ok").content(List.<ContentBlock>of(
                    TextBlock.builder().text("{\"lineFindings\":[],\"prFindings\":[]}").build())).build());
            }
        };

        assertThatThrownBy(() -> new SubagentReview(mapper).run(model, tools, dir, workspace.subagentsDirectory(),
            workspace.snapshot(), changed, "owner/repo#6", Map.of(), 4, Duration.ofSeconds(5), new AtomicInteger(), new InMemoryAgentStateStore()))
            .isInstanceOf(SubagentReview.Failed.class)
            .hasMessageContaining("style.md");
    }

    @Test void missingRuleInSingleFindingIsDroppedWithoutFailingReview() throws Exception {
        Path code = Files.createDirectories(dir.resolve("missing-rule-code"));
        Files.writeString(code.resolve("Main.java"), "class Main {\n  void run() {}\n}\n");
        var workspace = new RuleWorkspace(dir);
        var changed = List.of(new ChangedFile("Main.java", "added", "@@ -0,0 +1,3 @@\n+class Main {\n+  void run() {}\n+}\n", 3, 0));
        var tools = new ReviewTools(new SafeFiles(code, 8000, 20), Map.of(), changed, changed, 8000);
        Model model = new Model() {
            public String getModelName() { return "fixture"; }
            public Flux<ChatResponse> stream(List<Msg> msgs, List<ToolSchema> schema, GenerateOptions opts) {
                String allText = String.join("\n", msgs.stream().map(Msg::getTextContent).filter(Objects::nonNull).toList());
                String json = allText.contains("[R2]") || allText.contains("[R5]")
                    ? "{\"lineFindings\":[],\"prFindings\":[]}"
                    : "{\"lineFindings\":["
                        + "{\"path\":\"Main.java\",\"line\":1,\"severity\":\"P1\",\"evidence\":\"class Main {\",\"suggestion\":\"缺少 rule 字段\"},"
                        + "{\"path\":\"Main.java\",\"line\":2,\"severity\":\"P1\",\"rule\":\"R1\",\"evidence\":\"void run() {}\",\"suggestion\":\"保留有效行级意见\"}"
                        + "],\"prFindings\":["
                        + "{\"severity\":\"P2\",\"files\":[\"Main.java\"],\"reason\":\"缺少 rule 字段\",\"suggestion\":\"应丢弃\"},"
                        + "{\"severity\":\"P2\",\"rule\":\"R3\",\"files\":[\"Main.java\"],\"reason\":\"包含无关改动\",\"suggestion\":\"拆出无关修改\"}"
                        + "]}";
                return Flux.just(ChatResponse.builder().id("x").content(List.<ContentBlock>of(TextBlock.builder().text(json).build())).build());
            }
        };

        var run = new SubagentReview(mapper).run(model, tools, dir, workspace.subagentsDirectory(),
            workspace.snapshot(), changed, "owner/repo#10", Map.of(), 4, Duration.ofSeconds(5), new AtomicInteger(), new InMemoryAgentStateStore());
        assertThat(run.findings().lineFindings()).extracting(LineFinding::rule).containsExactly("R1");
        assertThat(run.findings().prFindings()).extracting(PrFinding::rule).containsExactly("R3");
        assertThat(run.discarded()).containsExactly(
            "子智能体越界意见（style 报告了 无效规则）",
            "子智能体越界意见（style 报告了 无效规则）");
        assertThat(run.outOfScope()).isEmpty();
    }
}

package dev.prreview.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.finding.*;
import io.agentscope.core.message.*;
import io.agentscope.core.model.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

import java.nio.file.*;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

class ReviewCliTest {
    @TempDir Path dir;
    final ObjectMapper mapper = new ObjectMapper();

    @Test void liveModeRunsSubagentsLoadsRepoRulesAndOutputsMetricsAndRuleStats() throws Exception {
        Path sample = Files.createDirectory(dir.resolve("sample"));
        Files.writeString(sample.resolve("pr.json"), "{\"title\":\"feat\",\"description\":\"\",\"sourceBranch\":\"feat\",\"targetBranch\":\"main\"}");
        Files.writeString(sample.resolve("files.json"), mapper.writeValueAsString(List.of(
            new ChangedFile("src/App.java", "added", "@@ -0,0 +1,2 @@\n+class App {\n+  void badTx() {}\n+}\n", 3, 0)
        )));
        Path snippets = Files.createDirectories(sample.resolve("snippets/src"));
        Files.writeString(snippets.resolve("App.java"), "class App {\n  void badTx() {}\n}\n");
        Path repoRules = Files.createDirectories(sample.resolve(".pr-review/rules"));
        Files.writeString(repoRules.resolve("tx.md"), "# 事务规范\n\n默认严重度：P1\n\n判为问题：禁止在控制层开事务\n\n不判为问题：服务层事务\n");

        Model fakeModel = new Model() {
            public String getModelName() { return "fixture-cli"; }
            public Flux<ChatResponse> stream(List<Msg> msgs, List<ToolSchema> schema, GenerateOptions opts) {
                String text = String.join("\n", msgs.stream().map(Msg::getTextContent).filter(Objects::nonNull).toList());
                String json = text.contains("[REPO:tx]")
                    ? "{\"lineFindings\":[{\"path\":\"src/App.java\",\"line\":2,\"severity\":\"P1\",\"rule\":\"REPO:tx\",\"evidence\":\"void badTx() {}\",\"suggestion\":\"移至服务层\"}],\"prFindings\":[]}"
                    : text.contains("[R5]")
                        ? "{\"lineFindings\":[],\"prFindings\":[{\"severity\":\"P1\",\"rule\":\"R5\",\"files\":[\"src/App.java\"],\"reason\":\"缺少单测\",\"suggestion\":\"补充测试\"}]}"
                        : "{\"lineFindings\":[],\"prFindings\":[]}";
                if (text.contains("独立复审") && text.contains("\"rule\":\"R5\"") && msgs.get(msgs.size()-1).getRole() == MsgRole.USER) {
                    var tool = ToolUseBlock.builder().id("check-tests").name("grep")
                        .input(Map.of("pattern","badTx", "glob","**"))
                        .content("{\"pattern\":\"badTx\",\"glob\":\"**\"}").build();
                    return Flux.just(ChatResponse.builder().id("search").content(List.<ContentBlock>of(tool)).build());
                }
                if (text.contains("独立复审")) json = """
                    {"ruleCheck":"PASS","factCheck":"PASS","suggestionCheck":"PASS","proof":"void badTx() {}","reason":"证据匹配"}
                    """;
                return Flux.just(ChatResponse.builder().id("cli").content(List.<ContentBlock>of(TextBlock.builder().text(json).build())).build());
            }
        };

        Map<String, Object> output = ReviewCli.execute(sample, null, fakeModel);
        assertThat(output.get("mode")).isEqualTo("live");
        assertThat(output.get("status")).isEqualTo("SUCCESS");
        assertThat(output).doesNotContainKey("partialFailure");
        assertThat(output.get("modelCalls")).isEqualTo(7);
        @SuppressWarnings("unchecked")
        var lineFindings = (List<LineFinding>) output.get("lineFindings");
        assertThat(lineFindings).extracting(LineFinding::rule).containsExactly("REPO:tx");
        @SuppressWarnings("unchecked")
        var prFindings = (List<PrFinding>) output.get("prFindings");
        assertThat(prFindings).extracting(PrFinding::rule).containsExactly("R5");
        @SuppressWarnings("unchecked")
        var subagents = (List<SubagentReview.SubagentMetric>) output.get("subagents");
        assertThat(subagents).extracting(SubagentReview.SubagentMetric::name).containsExactly("security", "testing", "style", "team", "verifier");
        assertThat(subagents).allSatisfy(m -> assertThat(m.skipped()).isFalse());
        @SuppressWarnings("unchecked")
        var ruleStats = (Map<String, FindingFilter.RuleStat>) output.get("ruleStats");
        assertThat(ruleStats.get("REPO:tx")).isEqualTo(new FindingFilter.RuleStat(1, 0));
        assertThat(ruleStats.get("R5")).isEqualTo(new FindingFilter.RuleStat(1, 0));
    }

    @Test void trueQuoteCannotPublishFalseClaimAndVerifierSeesFreshRuleAndDiff() throws Exception {
        Files.writeString(dir.resolve("pr.json"), "{}");
        var change = new ChangedFile("Timeout.java", "added", "@@ -0,0 +1 @@\n+int timeoutSeconds = 30;\n", 1, 0);
        Files.writeString(dir.resolve("files.json"), mapper.writeValueAsString(List.of(change)));
        Path rules = Files.createDirectories(dir.resolve(".pr-review/rules"));
        Files.writeString(rules.resolve("timeout.md"), "判为问题：仅超时时间为零\n不判为问题：正数\n默认严重度：P1");
        Model fixture = new Model() {
            public String getModelName() { return "local"; }
            public Flux<ChatResponse> stream(List<Msg> msgs, List<ToolSchema> schema, GenerateOptions opts) {
                String text = String.join("\n", msgs.stream().map(Msg::getTextContent).filter(Objects::nonNull).toList());
                String json = "{\"lineFindings\":[],\"prFindings\":[]}";
                if (text.contains("独立复审")) {
                    assertThat(text).contains("仅超时时间为零", "+int timeoutSeconds = 30;")
                        .doesNotContain("上轮已发布位置", "初审私有数据");
                    json = """
                        {"ruleCheck":"FAIL","factCheck":"FAIL","suggestionCheck":"FAIL","reason":"实际值为正数"}
                        """;
                } else if (text.contains("[REPO:timeout]")) {
                    json = """
                        {"lineFindings":[{"path":"Timeout.java","line":1,"severity":"P1","rule":"REPO:timeout",
                        "evidence":"int timeoutSeconds = 30;","suggestion":"超时为零，应改为正数","internal":"初审私有数据"}],
                        "prFindings":[{"files":["Timeout.java"],"severity":"P1","rule":"REPO:timeout","reason":"超时为零","suggestion":"改为正数"}]}
                        """;
                }
                return Flux.just(ChatResponse.builder().id("mock").content(List.<ContentBlock>of(TextBlock.builder().text(json).build())).build());
            }
        };
        var result = ReviewCli.execute(dir, null, fixture);
        assertThat((List<?>)result.get("lineFindings")).isEmpty();
        assertThat((List<?>)result.get("prFindings")).isEmpty();
        assertThat(result.get("verifications").toString()).contains("REJECTED", "实际值为正数");
        assertThat(result.get("modelCalls")).isEqualTo(6);
    }

    @Test void fixtureModeRemainsCompatibleAndIncludesStatsFields() throws Exception {
        Path sample = Path.of("src/test/resources/quality/r5-before-tests");
        Map<String, Object> output = ReviewCli.execute(sample, sample.resolve("response.json"), null);
        assertThat(output.get("mode")).isEqualTo("fixture");
        assertThat(output.get("status")).isEqualTo("SUCCESS");
        assertThat(output).containsKeys("lineFindings", "prFindings", "discarded", "skipped", "modelCalls", "ruleStats", "subagents");
    }

    @Test void liveModeReportsPartialStatusWhenOneSubagentDegrades() throws Exception {
        Path sample = Files.createDirectory(dir.resolve("sample-partial"));
        Files.writeString(sample.resolve("pr.json"), "{\"title\":\"feat\",\"description\":\"\",\"sourceBranch\":\"feat\",\"targetBranch\":\"main\"}");
        Files.writeString(sample.resolve("files.json"), mapper.writeValueAsString(List.of(
            new ChangedFile("src/App.java", "added", "@@ -0,0 +1,2 @@\n+class App {\n+  void run() {}\n+}\n", 3, 0)
        )));
        Path snippets = Files.createDirectories(sample.resolve("snippets/src"));
        Files.writeString(snippets.resolve("App.java"), "class App {\n  void run() {}\n}\n");

        Model degradedModel = new Model() {
            public String getModelName() { return "fixture-cli-partial"; }
            public Flux<ChatResponse> stream(List<Msg> msgs, List<ToolSchema> schema, GenerateOptions opts) {
                String text = String.join("\n", msgs.stream().map(Msg::getTextContent).filter(Objects::nonNull).toList());
                if (text.contains("[R5]")) return Flux.error(new SubagentFailureRecordTest.HttpFailure(429));
                return Flux.just(ChatResponse.builder().id("ok").content(List.<ContentBlock>of(
                    TextBlock.builder().text("{\"lineFindings\":[],\"prFindings\":[]}").build())).build());
            }
        };

        Map<String, Object> output = ReviewCli.execute(sample, null, degradedModel);
        assertThat(output.get("status")).isEqualTo("PARTIAL");
        assertThat(output.get("partialFailure").toString()).contains("测试覆盖").contains("429");
    }
}

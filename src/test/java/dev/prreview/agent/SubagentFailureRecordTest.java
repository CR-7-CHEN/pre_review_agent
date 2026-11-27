package dev.prreview.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.finding.ChangedFile;
import dev.prreview.tools.ReviewTools;
import dev.prreview.workspace.SafeFiles;
import io.agentscope.core.message.*;
import io.agentscope.core.model.*;
import io.agentscope.core.state.InMemoryAgentStateStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.*;

class SubagentFailureRecordTest {
    @TempDir Path dir;
    final ObjectMapper mapper = new ObjectMapper();
    static final String EMPTY = "{\"lineFindings\":[],\"prFindings\":[]}";

    static final class HttpFailure extends RuntimeException implements ModelHttpException {
        private final int status;
        HttpFailure(int status) { super("upstream body must not leak"); this.status = status; }
        public Integer getStatusCode() { return status; }
    }

    private static String bucket(List<Msg> msgs) {
        String all = String.join("\n", msgs.stream().map(Msg::getTextContent).filter(Objects::nonNull).toList());
        return all.contains("[R2]") ? "security" : all.contains("[R5]") ? "testing" : "style";
    }

    private static Flux<ChatResponse> text(String json) {
        return Flux.just(ChatResponse.builder().id("x").content(List.<ContentBlock>of(TextBlock.builder().text(json).build())).build());
    }

    private static Flux<ChatResponse> toolCall(String id) {
        return Flux.just(ChatResponse.builder().id(id).content(List.<ContentBlock>of(
            ToolUseBlock.builder().id(id).name("list_changed_files").input(Map.of()).content("{}").build())).build());
    }

    private static Flux<ChatResponse> hang() {
        try { Thread.sleep(20_000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return Flux.error(new IllegalStateException("interrupted"));
    }

    private static Model model(Function<String, Flux<ChatResponse>> byBucket) {
        AtomicInteger seq = new AtomicInteger();
        return new Model() {
            public String getModelName() { return "fixture"; }
            public Flux<ChatResponse> stream(List<Msg> msgs, List<ToolSchema> schema, GenerateOptions opts) {
                String b = bucket(msgs);
                return Flux.defer(() -> {
                    Flux<ChatResponse> r = byBucket.apply(b);
                    return r == null ? toolCall(b + seq.incrementAndGet()) : r;
                });
            }
        };
    }

    private SubagentReview.Failed fail(Model model, int rounds, Duration timeout) throws Exception {
        return fail(model, rounds, timeout, w -> {});
    }

    private interface Prepare { void accept(RuleWorkspace workspace) throws Exception; }

    private SubagentReview.Failed fail(Model model, int rounds, Duration timeout, Prepare prepare) throws Exception {
        Path code = Files.createDirectories(dir.resolve("code"));
        Files.writeString(code.resolve("Main.java"), "class Main {}\n");
        var changed = List.of(new ChangedFile("Main.java", "added", "@@ -0,0 +1 @@\n+class Main {}\n", 1, 0));
        var workspace = new RuleWorkspace(dir);
        prepare.accept(workspace);
        var tools = new ReviewTools(new SafeFiles(code, 8000, 20), Map.of(), changed, changed, 8000);
        Throwable thrown = catchThrowable(() -> new SubagentReview(mapper).run(model, tools, dir, workspace.subagentsDirectory(),
            workspace.snapshot(), changed, "owner/repo#40", Map.of(), rounds, timeout, new AtomicInteger(), new InMemoryAgentStateStore()));
        assertThat(thrown).isInstanceOf(SubagentReview.Failed.class);
        return (SubagentReview.Failed) thrown;
    }

    private SubagentReview.Result run(Model model, int rounds, Duration timeout) throws Exception {
        Path code = Files.createDirectories(dir.resolve("code-run"));
        Files.writeString(code.resolve("Main.java"), "class Main {}\n");
        var changed = List.of(new ChangedFile("Main.java", "added", "@@ -0,0 +1 @@\n+class Main {}\n", 1, 0));
        var workspace = new RuleWorkspace(dir);
        var tools = new ReviewTools(new SafeFiles(code, 8000, 20), Map.of(), changed, changed, 8000);
        return new SubagentReview(mapper).run(model, tools, dir, workspace.subagentsDirectory(),
            workspace.snapshot(), changed, "owner/repo#42", Map.of(), rounds, timeout, new AtomicInteger(), new InMemoryAgentStateStore());
    }

    private static SubagentReview.SubagentMetric metric(List<SubagentReview.SubagentMetric> metrics, String name) {
        return metrics.stream().filter(m -> m.name().equals(name)).findFirst().orElseThrow();
    }

    private static SubagentReview.SubagentMetric metric(SubagentReview.Failed f, String name) {
        return metric(f.metrics(), name);
    }

    @Test @Timeout(15)
    void roundLimitFailureDegradesWhenOthersSucceedAndNamesTheFailingSubagent() throws Exception {
        var result = run(model(b -> b.equals("style") ? null : text(EMPTY)), 2, Duration.ofSeconds(10));

        assertThat(result.isPartial()).isTrue();
        assertThat(result.partialFailure()).contains("风格与聚焦").contains("模型轮数已达上限");
        assertThat(metric(result.metrics(), "style")).satisfies(m -> {
            assertThat(m.status()).isEqualTo("FAILED");
            assertThat(m.failure()).contains("模型轮数已达上限");
            assertThat(m.modelCalls()).isEqualTo(2);
        });
        for (String other : List.of("security", "testing")) {
            assertThat(metric(result.metrics(), other).status()).isEqualTo("SUCCESS");
        }
        assertThat(metric(result.metrics(), "team").status()).isEqualTo("SKIPPED");
    }

    @Test @Timeout(15)
    void rateLimitIsReportedAsACategoryWithoutTheUpstreamBody() throws Exception {
        var failed = fail(model(b -> Flux.error(new HttpFailure(429))), 4, Duration.ofSeconds(10));

        assertThat(failed.getMessage()).contains("安全").contains("限流").doesNotContain("upstream body");
        assertThat(metric(failed, "security")).satisfies(m -> {
            assertThat(m.status()).isEqualTo("FAILED");
            assertThat(m.failure()).contains("模型服务限流（429）");
        });
        assertThat(metric(failed, "testing").status()).isEqualTo("FAILED");
    }

    @Test @Timeout(15)
    void authenticationFailureFailsFastAndCancelsSiblings() throws Exception {
        var failed = fail(model(b -> b.equals("testing") ? Flux.error(new HttpFailure(401)) : hang()), 4, Duration.ofSeconds(10));
        assertThat(metric(failed, "testing").failure()).contains("模型认证失败");
        assertThat(metric(failed, "security").status()).isEqualTo("CANCELLED");
    }

    @Test @Timeout(15)
    void fatalDecisionFollowsTheFailureCategoryNotItsWording() throws Exception {
        // 文案不含认证字样，但属于影响全部子智能体的错误：仍须整次失败并取消其余
        var failed = fail(model(b -> b.equals("testing")
            ? Flux.error(new ModelReview.ModelFailure("改过措辞的全局错误", true)) : hang()), 4, Duration.ofSeconds(10));
        assertThat(metric(failed, "security").status()).isEqualTo("CANCELLED");
        // 文案带认证字样，但只影响单个子智能体：降级为部分完成
        var partial = run(model(b -> b.equals("testing")
            ? Flux.error(new ModelReview.ModelFailure("模型认证失败或无权限（401）", false)) : text(EMPTY)), 4, Duration.ofSeconds(10));
        assertThat(partial.isPartial()).isTrue();
    }

    @Test
    void requestFailuresAreCategorisedAsGlobalOrLocal() {
        for (int status : List.of(401, 403, 404))
            assertThat(ModelReview.requestFailure(new HttpFailure(status)).global()).as("HTTP %s", status).isTrue();
        assertThat(ModelReview.requestFailure(new java.net.ConnectException("x")).global()).isTrue();
        for (int status : List.of(429, 500, 400))
            assertThat(ModelReview.requestFailure(new HttpFailure(status)).global()).as("HTTP %s", status).isFalse();
        assertThat(ModelReview.requestFailure(new java.net.SocketTimeoutException("x")).global()).isFalse();
        assertThat(new ModelReview.ModelFailure(ModelReview.roundLimit(12)).global()).isFalse();
    }

    @Test @Timeout(15)
    void invalidModelOutputDegradesWhenOthersSucceedAndFailsWhenAllFail() throws Exception {
        var partial = run(model(b -> b.equals("testing") ? text("这不是 JSON") : text(EMPTY)), 4, Duration.ofSeconds(10));
        assertThat(partial.isPartial()).isTrue();
        assertThat(partial.partialFailure()).contains("测试覆盖").contains("模型输出结构无效");
        assertThat(metric(partial.metrics(), "testing").status()).isEqualTo("FAILED");
        assertThat(metric(partial.metrics(), "security").status()).isEqualTo("SUCCESS");

        var failed = fail(model(b -> text("这不是 JSON")), 4, Duration.ofSeconds(10));
        assertThat(failed.getMessage()).contains("测试覆盖").contains("模型输出结构无效");
        assertThat(metric(failed, "testing").status()).isEqualTo("FAILED");
    }

    private record Interrupted(SubagentReview.Result result, Throwable thrown) {}

    /** 模拟 ReviewService 的总时限定时器：先置到期标志再打断评审线程（expired=false 时模拟服务停止）。 */
    private Interrupted interruptWhileStyleRuns(boolean expired, boolean othersFinish) throws Exception {
        Path code = Files.createDirectories(dir.resolve("code-int-" + expired + "-" + othersFinish));
        Files.writeString(code.resolve("Main.java"), "class Main {}\n");
        var changed = List.of(new ChangedFile("Main.java", "added", "@@ -0,0 +1 @@\n+class Main {}\n", 1, 0));
        var workspace = new RuleWorkspace(dir);
        var tools = new ReviewTools(new SafeFiles(code, 8000, 20), Map.of(), changed, changed, 8000);
        var finished = new java.util.concurrent.CountDownLatch(othersFinish ? 2 : 0);
        Model model = model(b -> {
            if (!othersFinish || b.equals("style")) return hang();
            finished.countDown();
            return text(EMPTY);
        });
        var flag = new java.util.concurrent.atomic.AtomicBoolean();
        var result = new java.util.concurrent.atomic.AtomicReference<SubagentReview.Result>();
        var thrown = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Thread worker = new Thread(() -> {
            try {
                result.set(new SubagentReview(mapper).run(model, tools, dir, workspace.subagentsDirectory(), workspace.snapshot(), changed,
                    "owner/repo#41", Map.of(), 4, Duration.ofSeconds(30), new AtomicInteger(), new InMemoryAgentStateStore(), flag::get));
            } catch (Throwable t) { thrown.set(t); }
        });
        worker.start();
        assertThat(finished.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        Thread.sleep(300);
        flag.set(expired);
        worker.interrupt();
        worker.join(5000);
        assertThat(worker.isAlive()).isFalse();
        return new Interrupted(result.get(), thrown.get());
    }

    @Test @Timeout(20)
    void deadlineInterruptDegradesWhenSomeFinishedAndFailsWhenNoneFinished() throws Exception {
        var partialOutcome = interruptWhileStyleRuns(true, true);
        assertThat(partialOutcome.thrown()).isNull();
        var partial = partialOutcome.result();
        assertThat(partial.isPartial()).isTrue();
        assertThat(partial.partialFailure()).contains("超时").contains("风格与聚焦").doesNotContain("服务");
        assertThat(metric(partial.metrics(), "style")).satisfies(m -> {
            assertThat(m.status()).isEqualTo("FAILED");
            assertThat(m.failure()).contains("总时限");
        });
        assertThat(metric(partial.metrics(), "security").status()).isEqualTo("SUCCESS");
        assertThat(metric(partial.metrics(), "testing").status()).isEqualTo("SUCCESS");

        var allTimedOut = interruptWhileStyleRuns(true, false);
        assertThat(allTimedOut.thrown()).isInstanceOf(SubagentReview.Failed.class)
            .hasRootCauseInstanceOf(java.util.concurrent.TimeoutException.class);
    }

    @Test @Timeout(20)
    void shutdownInterruptIsNotReportedAsTimeout() throws Exception {
        Throwable thrown = interruptWhileStyleRuns(false, true).thrown();
        assertThat(thrown).isInstanceOf(SubagentReview.Failed.class);
        var failed = (SubagentReview.Failed) thrown;
        assertThat(failed.getMessage()).contains("中断").doesNotContain("超时");
        assertThat(metric(failed, "style")).satisfies(m -> {
            assertThat(m.status()).isEqualTo("CANCELLED");
            assertThat(m.failure()).contains("中断").doesNotContain("超时");
        });
    }

    @Test @Timeout(15)
    void invalidJsonOnTheOnlyAllowedRoundIsNotReportedAsRoundLimit() throws Exception {
        var failed = fail(model(b -> text("这不是 JSON")), 1, Duration.ofSeconds(10));
        assertThat(metric(failed, "testing")).satisfies(m -> {
            assertThat(m.failure()).isEqualTo("模型输出结构无效");
            assertThat(m.modelCalls()).isEqualTo(1);
        });
        assertThat(failed.getMessage()).contains("模型输出结构无效").doesNotContain("轮数");
    }

    @Test @Timeout(15)
    void missingDeclarationFileIsRecordedAgainstThatSubagent() throws Exception {
        var calls = new AtomicInteger();
        Model counting = new Model() {
            public String getModelName() { return "fixture"; }
            public Flux<ChatResponse> stream(List<Msg> msgs, List<ToolSchema> schema, GenerateOptions opts) {
                calls.incrementAndGet();
                return text(EMPTY);
            }
        };
        var failed = fail(counting, 4, Duration.ofSeconds(5), w -> Files.delete(w.subagentsDirectory().resolve("style.md")));

        assertThat(failed.getMessage()).contains("风格与聚焦").contains("style.md");
        assertThat(metric(failed, "style")).satisfies(m -> {
            assertThat(m.status()).isEqualTo("FAILED");
            assertThat(m.failure()).contains("缺少声明文件 style.md");
        });
        assertThat(metric(failed, "security").status()).isEqualTo("CANCELLED");
        assertThat(metric(failed, "testing").status()).isEqualTo("CANCELLED");
        assertThat(metric(failed, "team").status()).isEqualTo("SKIPPED");
        assertThat(calls.get()).isZero();
    }

    @Test @Timeout(15)
    void overallTimeoutDegradesAndKeepsFinishedSubagentsWhileMarkingUnfinishedOne() throws Exception {
        var result = run(model(b -> b.equals("style") ? hang() : text(EMPTY)), 4, Duration.ofSeconds(1));

        assertThat(result.isPartial()).isTrue();
        assertThat(result.partialFailure()).contains("超时").contains("风格与聚焦");
        assertThat(metric(result.metrics(), "style")).satisfies(m -> {
            assertThat(m.status()).isEqualTo("FAILED");
            assertThat(m.failure()).contains("总时限");
        });
        assertThat(metric(result.metrics(), "security")).satisfies(m -> {
            assertThat(m.status()).isEqualTo("SUCCESS");
            assertThat(m.modelCalls()).isEqualTo(1);
        });
    }

    @Test @Timeout(15)
    void mixedFailureBeforeOverallTimeoutReportsEachReasonSeparately() throws Exception {
        var failed = fail(model(b -> b.equals("security") ? Flux.error(new HttpFailure(429)) : hang()), 4, Duration.ofSeconds(1));

        assertThat(failed.getMessage())
            .contains("测试覆盖、风格与聚焦 未在总时限内完成")
            .contains("其余失败：安全（模型服务限流（429））")
            .doesNotContain("安全、测试覆盖");
        assertThat(metric(failed, "security").failure()).contains("模型服务限流（429）");
        assertThat(metric(failed, "testing").failure()).contains("总时限");
        assertThat(metric(failed, "style").failure()).contains("总时限");
    }
}

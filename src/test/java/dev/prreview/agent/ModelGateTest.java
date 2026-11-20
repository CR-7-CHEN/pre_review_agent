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
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

class ModelGateTest {
    @TempDir Path dir;
    final ObjectMapper mapper = new ObjectMapper();
    static final String EMPTY = "{\"lineFindings\":[],\"prFindings\":[]}";

    private record Fixture(Path data, RuleWorkspace workspace, ReviewTools tools, List<ChangedFile> changed) {}

    private Fixture fixture(String name) throws Exception {
        Path code = Files.createDirectories(dir.resolve(name));
        Files.writeString(code.resolve("Main.java"), "class Main {}\n");
        var changed = List.of(new ChangedFile("Main.java", "added", "@@ -0,0 +1 @@\n+class Main {}\n", 1, 0));
        return new Fixture(dir.resolve(name + "-data"), new RuleWorkspace(dir.resolve(name + "-data")),
            new ReviewTools(new SafeFiles(code, 8000, 20), Map.of(), changed, changed, 8000), changed);
    }

    private SubagentReview.Result review(ModelGate gate, Model model, Fixture f, String session, Duration timeout) throws Exception {
        return new SubagentReview(mapper, gate).run(model, f.tools(), f.data(),
            f.workspace().subagentsDirectory(), f.workspace().snapshot(), f.changed(), session, Map.of(), 4, timeout,
            new AtomicInteger(), new InMemoryAgentStateStore());
    }

    private static Flux<ChatResponse> answer() {
        return Flux.just(ChatResponse.builder().id("x").content(List.<ContentBlock>of(TextBlock.builder().text(EMPTY).build())).build());
    }

    private static Model slowModel(AtomicInteger inFlight, AtomicInteger maxInFlight, AtomicInteger calls) {
        return new Model() {
            public String getModelName() { return "fixture"; }
            public Flux<ChatResponse> stream(List<Msg> msgs, List<ToolSchema> schema, GenerateOptions opts) {
                return Flux.defer(() -> {
                    int now = inFlight.incrementAndGet();
                    maxInFlight.accumulateAndGet(now, Math::max);
                    try { Thread.sleep(300); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    finally { inFlight.decrementAndGet(); }
                    calls.incrementAndGet();
                    return answer();
                });
            }
        };
    }

    @Test @Timeout(20)
    void modelRequestsAcrossConcurrentReviewsNeverExceedTheGlobalLimit() throws Exception {
        var gate = new ModelGate(2);
        var inFlight = new AtomicInteger();
        var maxInFlight = new AtomicInteger();
        var calls = new AtomicInteger();
        Model model = slowModel(inFlight, maxInFlight, calls);
        var a = fixture("a");
        var b = fixture("b");
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> review(gate, model, a, "owner/repo#30", Duration.ofSeconds(10)));
            var second = pool.submit(() -> review(gate, model, b, "owner/repo#31", Duration.ofSeconds(10)));
            first.get();
            second.get();
        } finally {
            pool.shutdownNow();
        }
        assertThat(calls.get()).isEqualTo(6);
        assertThat(maxInFlight.get()).isLessThanOrEqualTo(2);
    }

    @Test @Timeout(20)
    void permitIsReturnedAfterAFailedRequest() throws Exception {
        var gate = new ModelGate(1);
        var f = fixture("fail");
        Model failing = new Model() {
            public String getModelName() { return "fixture"; }
            public Flux<ChatResponse> stream(List<Msg> msgs, List<ToolSchema> schema, GenerateOptions opts) {
                return Flux.error(new IllegalStateException("boom"));
            }
        };
        assertThatThrownBy(() -> review(gate, failing, f, "owner/repo#32", Duration.ofSeconds(5))).isInstanceOf(Exception.class);

        var calls = new AtomicInteger();
        review(gate, slowModel(new AtomicInteger(), new AtomicInteger(), calls), f, "owner/repo#33", Duration.ofSeconds(5));
        assertThat(calls.get()).isEqualTo(3);
    }

    @Test @Timeout(20)
    void permitIsReturnedWhenAReviewTimesOutMidRequest() throws Exception {
        var gate = new ModelGate(1);
        var f = fixture("hang");
        Model hanging = new Model() {
            public String getModelName() { return "fixture"; }
            public Flux<ChatResponse> stream(List<Msg> msgs, List<ToolSchema> schema, GenerateOptions opts) {
                return Flux.defer(() -> {
                    try { Thread.sleep(20_000); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    return Flux.error(new IllegalStateException("interrupted"));
                });
            }
        };
        assertThatThrownBy(() -> review(gate, hanging, f, "owner/repo#34", Duration.ofSeconds(1)))
            .isInstanceOf(SubagentReview.Failed.class).hasRootCauseInstanceOf(TimeoutException.class);

        var calls = new AtomicInteger();
        long start = System.currentTimeMillis();
        review(gate, slowModel(new AtomicInteger(), new AtomicInteger(), calls), f, "owner/repo#35", Duration.ofSeconds(5));
        assertThat(calls.get()).isEqualTo(3);
        assertThat(System.currentTimeMillis() - start).isLessThan(4000L);
    }

    @Test void rejectsNonPositiveLimit() {
        assertThatThrownBy(() -> new ModelGate(0)).isInstanceOf(IllegalArgumentException.class);
    }
}

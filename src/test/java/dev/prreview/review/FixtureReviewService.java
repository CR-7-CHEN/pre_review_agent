package dev.prreview.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.admin.ModelSettings;
import dev.prreview.admin.SettingsService;
import dev.prreview.agent.RuleWorkspace;
import dev.prreview.finding.DiffLines;
import dev.prreview.notify.NotificationService;
import dev.prreview.platform.PlatformClient;
import io.agentscope.core.message.*;
import io.agentscope.core.model.*;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;

public class FixtureReviewService extends ReviewService {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    boolean searchTests = true;
    String searchTerm;
    String searchGlob = "**";
    Model verifierModel;
    Function<String,String> verdict = FixtureReviewService::confirmed;

    public FixtureReviewService(Policy policy, PlatformClient platform, SettingsService settings, NotificationService notifications,
                                Archive archive, SourceFactory sources, Engine engine) throws Exception {
        super(policy, platform, settings, notifications, archive, sources, engine);
    }

    public FixtureReviewService(Policy policy, PlatformClient platform, SettingsService settings, NotificationService notifications,
                                Archive archive, RuleWorkspace rules, SourceFactory sources, SnapshotEngine engine) throws Exception {
        super(policy, platform, settings, notifications, archive, rules, sources, engine);
    }

    FixtureReviewService(Policy policy, PlatformClient platform, SettingsService settings, NotificationService notifications,
                         Archive archive, RuleWorkspace rules, SourceFactory sources, SubagentEngine engine) throws Exception {
        super(policy, platform, settings, notifications, archive, rules, sources, engine);
    }

    @Override protected Model createModel(ModelSettings settings) {
        if (verifierModel != null) return verifierModel;
        return new Model() {
            public String getModelName() { return "fixture"; }
            public Flux<ChatResponse> stream(List<Msg> msgs, List<ToolSchema> tools, GenerateOptions options) {
                String input = msgs.stream().filter(msg -> msg.getRole() == MsgRole.USER)
                    .map(Msg::getTextContent).findFirst().orElseThrow();
                if (searchTests && input.contains("\"rule\":\"R5\"") && msgs.get(msgs.size()-1).getRole() == MsgRole.USER) {
                    String pattern = searchTerm == null ? searchSymbol(input) : searchTerm;
                    Map<String,Object> args = Map.of("pattern",pattern, "glob",searchGlob);
                    var tool = ToolUseBlock.builder().id("check-tests").name("grep")
                        .input(args).content(MAPPER.valueToTree(args).toString()).build();
                    return Flux.just(ChatResponse.builder().id("verify-search").content(List.<ContentBlock>of(tool)).build());
                }
                String json = verdict.apply(input);
                return Flux.just(ChatResponse.builder().id("fixture-verify")
                    .content(List.<ContentBlock>of(TextBlock.builder().text(json).build())).build());
            }
        };
    }

    private static String searchSymbol(String input) {
        try {
            String proof = MAPPER.readTree(confirmed(input)).path("proof").asText();
            var symbol = Pattern.compile("\\b(?!void\\b|return\\b|try\\b|catch\\b)[a-zA-Z_]\\w{2,}").matcher(proof);
            if (!symbol.find()) throw new AssertionError("样本没有可搜索的改动标识符");
            return symbol.group();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    static String confirmed(String input) {
        try {
            var json = MAPPER.readTree(input);
            var c = json.path("candidate");
            String diff = json.path("diff").elements().next().asText();
            String proof;
            if ("system".equals(c.path("agent").asText())) proof = diff;
            else if (c.hasNonNull("line")) proof = DiffLines.right(diff).get(c.path("line").asInt()).strip();
            else proof = diff.lines().filter(line -> line.startsWith("+") && !line.startsWith("+++ "))
                .filter(line -> !line.contains("****"))
                .findFirst().orElseThrow().substring(1).strip();
            return """
                {"ruleCheck":"PASS","factCheck":"PASS","suggestionCheck":"PASS","reason":"代码与规则匹配","proof":%s}
                """.formatted(MAPPER.writeValueAsString(proof));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}

package dev.prreview.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.admin.*;
import dev.prreview.finding.*;
import dev.prreview.notify.*;
import dev.prreview.platform.*;
import io.agentscope.core.message.*;
import io.agentscope.core.model.*;
import reactor.core.publisher.Flux;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ReviewServiceTest {
    @TempDir Path dir;
    Policy policy;ObjectMapper mapper=new ObjectMapper();Archive archive;
    SettingsService settings=mock(SettingsService.class);
    FakePlatform platform=new FakePlatform();
    List<String> messages=new ArrayList<>();
    List<ChangedFile> full=List.of(),delta=List.of();
    Findings response=new Findings(List.of(),List.of());
    AtomicInteger engineCalls=new AtomicInteger();
    boolean ancestor=true;
    Exception engineError;
    FixtureReviewService service;
    @BeforeEach void setup()throws Exception {
        policy=new Policy(new MockEnvironment().withProperty("APP_DATA_DIR",dir.toString())
            .withProperty("GITHUB_TOKEN","fixture").withProperty("GITHUB_WEBHOOK_SECRET","fixture"));
        archive=new Archive(policy,mapper);
        when(settings.repositories()).thenReturn(Set.of("owner/repo"));
        when(settings.modelSnapshot()).thenReturn(new ModelSettings("https://fixture.invalid/v1","fixture","fixture"));
        when(settings.notificationSnapshot()).thenReturn(new NotificationSettings(NotificationSettings.Method.EMAIL,"test@example.invalid"));
        service=new FixtureReviewService(policy,platform,settings,new NotificationService((n,s,t)->messages.add(t)),archive,
            (pull,base)->new ReviewSource(){
                public Path root(){return dir;}
                public String mergeBase(String b,String h){return b;}
                public boolean ancestor(String older,String h){return older!=null&&ancestor;}
                public List<ChangedFile> diff(String b,String h,int max){return b.equals("0".repeat(40))?full:delta;}
                public void export(String h){}
                public Map<String,String> skipped(){return Map.of("unchanged.png","二进制文件");}
                public void close(){}
            },(model,tools,session,previous,timeout,calls)->{engineCalls.incrementAndGet();calls.incrementAndGet();if(engineError!=null)throw engineError;return response;});
    }
    ChangedFile file(int count) {
        StringBuilder patch=new StringBuilder("@@ -0,0 +1,"+count+" @@\n");
        for(int i=1;i<=count;i++)patch.append("+problem").append(i).append("\n");
        return new ChangedFile("src/a.java","added",patch.toString(),count,0);
    }
    List<LineFinding> lines(int count) {
        List<LineFinding> findings=new ArrayList<>();
        for(int i=1;i<=count;i++)findings.add(new LineFinding("src/a.java",i,"P2","R6","problem"+i,"重复注释没有说明原因，应删除"));
        return findings;
    }
    @Test void verifierDoesNotReintroduceCredentialsAfterToolCall() throws Exception {
        String value = "ghp_" + "Q".repeat(32);
        String code = "String apiKey = \""+value+"\";";
        full = List.of(new ChangedFile("src/a.java","added","@@ -0,0 +1 @@\n+"+code+"\n",1,0));
        response = new Findings(List.of(new LineFinding("src/a.java",1,"P0","R2",code,"移除凭据")),List.of());
        var exposed = new ArrayList<Boolean>();
        service.verifierModel = new Model() {
            public String getModelName() { return "fixture"; }
            public Flux<ChatResponse> stream(List<Msg> msgs,List<ToolSchema> tools,GenerateOptions options) {
                String input = msgs.stream().filter(msg -> msg.getRole()==MsgRole.USER)
                    .map(Msg::getTextContent).findFirst().orElseThrow();
                exposed.add(mapper.valueToTree(msgs.stream().map(Msg::getContent).toList()).toString().contains(value));
                ContentBlock reply = exposed.size()==1
                    ? ToolUseBlock.builder().id("diff-check").name("get_diff").input(Map.of("paths", List.of("src/a.java")))
                        .content("{\"paths\":[\"src/a.java\"]}").build()
                    : TextBlock.builder().text(FixtureReviewService.confirmed(input)).build();
                return Flux.just(ChatResponse.builder().id("fixture").content(List.of(reply)).build());
            }
        };
        service.review(platform.pull,()->true);
        assertThat(exposed).containsExactly(false,false);
        assertThat(platform.lines).hasSize(1);
        assertThat(mapper.writeValueAsString(archive.list())).doesNotContain(value);
    }

    @Test void failedSuggestionCannotTurnARealOrUncertainViolationIntoACleanReview() throws Exception {
        full=List.of(file(2));
        response=new Findings(lines(2),List.of());
        service.verdict=input->{
            String verdict=FixtureReviewService.confirmed(input).replace("\"suggestionCheck\":\"PASS\"","\"suggestionCheck\":\"FAIL\"");
            if(input.contains("\"line\":2"))return verdict.replace("\"factCheck\":\"PASS\"","\"factCheck\":\"UNKNOWN\"");
            return verdict;
        };
        service.review(platform.pull,()->true);
        var record=archive.list().get(0);
        assertThat(record.status()).isEqualTo("PARTIAL");
        assertThat(record.verifications()).extracting(v->v.status().name())
            .containsExactly("SUGGESTION_FAILED","INSUFFICIENT_EVIDENCE");
        assertThat(archive.load(platform.pull).head).isNull();
        assertThat(platform.lines).isEmpty();
        assertThat(platform.summary).doesNotContain("未发现不符合项");
        assertThat(messages.get(0)).doesNotContain("未发现不符合项");
    }

    @Test void contradictoryFactsAfterCorrectionDoNotAdvanceTheBaseline() throws Exception {
        full=List.of(file(1));
        response=new Findings(lines(1),List.of());
        service.verdict=input->{
            String verdict=FixtureReviewService.confirmed(input);
            if(input.contains("新的修改建议"))return verdict.replace("\"factCheck\":\"PASS\"","\"factCheck\":\"FAIL\"");
            return verdict.replace("\"suggestionCheck\":\"PASS\"","\"suggestionCheck\":\"FAIL\",\"correctedSuggestion\":\"新的修改建议\"");
        };
        service.review(platform.pull,()->true);
        var record=archive.list().get(0);
        assertThat(record.status()).isEqualTo("PARTIAL");
        assertThat(record.verifications().get(0).status().name()).isEqualTo("INSUFFICIENT_EVIDENCE");
        assertThat(record.verifications().get(0).attempts()).hasSize(2);
        assertThat(record.discarded()).hasSize(1);
        assertThat(platform.lines).isEmpty();
        assertThat(archive.load(platform.pull).head).isNull();
    }

    @Test void failedRegenerationKeepsOriginalAssessmentForAudit() throws Exception {
        full=List.of(file(1));
        response=new Findings(lines(1),List.of());
        var calls=new AtomicInteger();
        service.verdict=input->calls.incrementAndGet()==1
            ? FixtureReviewService.confirmed(input).replace("\"suggestionCheck\":\"PASS\"","\"suggestionCheck\":\"FAIL\"")
            : "invalid response";
        service.review(platform.pull,()->true);
        var record=archive.list().get(0);
        assertThat(record.status()).isEqualTo("PARTIAL");
        assertThat(record.verifications().get(0).attempts()).extracting(a->a.status().name())
            .containsExactly("SUGGESTION_FAILED","FAILED");
        assertThat(platform.lines).isEmpty();
    }

    @Test void missingCorrectionIsRequestedOnceAndRecheckedBeforePublication() throws Exception {
        full=List.of(file(1));
        response=new Findings(lines(1),List.of());
        var calls=new AtomicInteger();
        service.verdict=input->switch(calls.incrementAndGet()) {
            case 1 -> FixtureReviewService.confirmed(input).replace("\"suggestionCheck\":\"PASS\"","\"suggestionCheck\":\"FAIL\"");
            case 2 -> "{\"correctedSuggestion\":\"删除这段重复注释\"}";
            case 3 -> FixtureReviewService.confirmed(input);
            default -> throw new AssertionError("修正次数超限");
        };
        service.review(platform.pull,()->true);
        assertThat(calls.get()).isEqualTo(3);
        assertThat(platform.lines).extracting(LineFinding::suggestion).containsExactly("删除这段重复注释");
        var record=archive.list().get(0);
        assertThat(record.status()).isEqualTo("SUCCESS");
        assertThat(record.discarded()).isEmpty();
        assertThat(record.verifications().get(0).attempts()).hasSize(2);
    }

    @Test void sensitiveFileWarningIsIndependentOfTheModel() throws Exception {
        when(settings.modelSnapshot()).thenThrow(new AdminException("MODEL_NOT_CONFIGURED","尚未配置模型"));
        full=List.of(new ChangedFile(".env","added",null,1,0),new ChangedFile("old.key","removed",null,0,1));
        var attempts=new AtomicInteger();
        service.verdict=input->{attempts.incrementAndGet();return "{}";};
        service.review(platform.pull,()->true);
        assertThat(attempts.get()).isZero();
        verify(settings,never()).modelSnapshot();
        assertThat(platform.summary).contains("[P0][R2]","提交了疑似密钥文件",".env");
        var record=archive.list().get(0);
        assertThat(record.verifications()).singleElement().satisfies(v->{
            assertThat(v.candidate().agent()).isEqualTo("system");
            assertThat(v.candidate().files()).containsExactly(".env");
            assertThat(v.published()).isTrue();
        });
        assertThat(record.subagents()).noneMatch(m->"verifier".equals(m.name()));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"run,**","applyDiscount,**/*Test.java","apply,**","return,**"})
    void unrelatedOrNarrowSearchCannotProveMissingTests(String term,String glob) throws Exception {
        full=List.of(new ChangedFile("src/a.java","modified","@@ -1 +1 @@\n-old();\n+return applyDiscount();\n",1,1));
        Files.createDirectories(dir.resolve("src/test"));
        Files.writeString(dir.resolve("src/test/PaymentSpec.java"),"@Test void pays() { assertEquals(80, applyDiscount()); }");
        response=new Findings(List.of(),List.of(new PrFinding("P1","R5",List.of("src/a.java"),"缺少折扣测试","补充测试")));
        service.searchTerm=term;
        service.searchGlob=glob;
        service.review(platform.pull,()->true);
        var record=archive.list().get(0);
        assertThat(record.status()).isEqualTo("PARTIAL");
        assertThat(record.verifications().get(0).status().name()).isEqualTo("INSUFFICIENT_EVIDENCE");
        assertThat(platform.summary).doesNotContain("缺少折扣测试");
    }

    static final class AuthFailure extends RuntimeException implements ModelHttpException {
        public Integer getStatusCode(){return 401;}
    }

    @Test void authenticationFailureStopsTheVerifierAndBlocksEvenEarlierConfirmations() throws Exception {
        full=List.of(file(3));
        response=new Findings(lines(3),List.of());
        var seen=new HashSet<String>();
        service.verifierModel=new Model(){
            public String getModelName(){return "fixture";}
            public Flux<ChatResponse> stream(List<Msg> msgs,List<ToolSchema> tools,GenerateOptions options) {
                String input=msgs.stream().filter(msg->msg.getRole()==MsgRole.USER).map(Msg::getTextContent).findFirst().orElseThrow();
                seen.add(input);
                if(!input.contains("\"line\":1"))return Flux.error(new AuthFailure());
                return Flux.just(ChatResponse.builder().id("ok").content(List.<ContentBlock>of(
                    TextBlock.builder().text(FixtureReviewService.confirmed(input)).build())).build());
            }
        };
        service.review(platform.pull,()->true);
        var record=archive.list().get(0);
        assertThat(record.status()).isEqualTo("FAILED");
        assertThat(seen).hasSize(2);
        assertThat(record.failure()).contains("独立复审","401");
        assertThat(record.verifications()).noneMatch(v->v.published());
        assertThat(record.verifications()).anyMatch(v->v.status().name().equals("FAILED"));
        assertThat(platform.lines).isEmpty();
        assertThat(platform.summary).contains("评审未完成","401");
        assertThat(archive.load(platform.pull).head).isNull();
    }

    @Test void rejectionCountMatchesRuleStatsAndSummaryWithoutPublishingModelReason() throws Exception {
        full=List.of(file(1));
        response=new Findings(lines(1),List.of());
        service.verdict=input->FixtureReviewService.confirmed(input).replace("\"factCheck\":\"PASS\"","\"factCheck\":\"FAIL\"")
            .replace("代码与规则匹配","复查详情专属原因");
        service.review(platform.pull,()->true);
        var record=archive.list().get(0);
        assertThat(record.status()).isEqualTo("SUCCESS");
        assertThat(record.discarded()).hasSize(1);
        assertThat(record.discarded().get(0)).contains("R6","复审");
        assertThat(record.ruleStats().get("R6").discarded()).isEqualTo(1);
        assertThat(platform.summary).contains("丢弃：1").doesNotContain("复查详情专属原因");
    }

    @Test void interruptedPublicationMarksOnlyActualCallbacksAsPublished() throws Exception {
        var interrupted = new FakePlatform() {
            @Override public long publishLine(Pull p, LineFinding f, String key) {
                if (f.line() == 2) throw new GitHubClient.PlatformException(403);
                return super.publishLine(p, f, key);
            }
        };
        var checked = timedService(policy, interrupted, (rules,files,model,tools,session,previous,timeout,calls,expired) ->
            new dev.prreview.agent.SubagentReview.Result(new Findings(lines(2), List.of(
                new PrFinding("P1","R3",List.of("src/a.java"),"超出范围","移除额外功能"))),List.of()));
        full = List.of(file(2));
        checked.review(interrupted.pull,()->true);
        var stored = archive.list().get(0);
        assertThat(stored.status()).isEqualTo("FAILED");
        assertThat(stored.verifications()).extracting(v -> v.status().name()).containsOnly("CONFIRMED");
        assertThat(stored.verifications()).extracting(v -> v.published()).containsExactly(true,false,false);
        assertThat(messages.get(0)).doesNotContain("移除额外功能");
    }

    @Test void unsearchedTestCoverageAndNearbyUnrelatedQuotesCannotBeConfirmed() throws Exception {
        service.searchTests = false;
        full = List.of(file(2));
        response = new Findings(List.of(new LineFinding("src/a.java",1,"P1","R1","problem2","丢失了异常处理")),
            List.of(new PrFinding("P1","R5",List.of("src/a.java"),"缺测试","补测试")));
        service.review(platform.pull,()->true);
        var record = archive.list().get(0);
        assertThat(record.verifications()).extracting(v -> v.status().name())
            .containsExactly("INSUFFICIENT_EVIDENCE","INSUFFICIENT_EVIDENCE");
        assertThat(record.status()).isEqualTo("PARTIAL");
        assertThat(platform.lines).isEmpty();
        assertThat(platform.summary).doesNotContain("缺测试","未发现不符合项");
        assertThat(messages.get(0)).doesNotContain("缺测试","未发现不符合项");
    }

    @Test void noEligibleCandidatesSkipVerificationAndInvalidVerdictsDoNotPublish() throws Exception {
        full = List.of(file(1));
        response = new Findings(List.of(new LineFinding("src/a.java",1,"P1","R1","invented","建议")),List.of());
        service.review(platform.pull,()->true);
        assertThat(archive.list().get(0).modelCalls()).isEqualTo(1);
        assertThat(archive.list().get(0).verifications()).isEmpty();
        platform.pull = new Pull("owner/repo",3,"b".repeat(40));
        delta = full;
        response = new Findings(lines(1),List.of());
        service.verdict = input -> FixtureReviewService.confirmed(input).replace("\"proof\":","\"decision\":\"REJECTED\",\"proof\":");
        service.review(platform.pull,()->true);
        assertThat(platform.lines).isEmpty();
        assertThat(archive.list().get(0).status()).isEqualTo("PARTIAL");
    }

    @Test void onlyVerifiedItemsReachCommentsNotificationsAndHistory() throws Exception {
        full = List.of(file(4));
        response = new Findings(lines(4), List.of(new PrFinding("P1","R5",List.of("src/a.java"),"虚构的缺测","补充不存在的测试")));
        service.verdict = input -> {
            String pass = FixtureReviewService.confirmed(input);
            if (input.contains("\"line\":1")) return pass;
            if (input.contains("\"line\":2")) return pass.replace("\"factCheck\":\"PASS\"", "\"factCheck\":\"FAIL\"");
            if (input.contains("\"line\":3")) return pass.replace("\"ruleCheck\":\"PASS\"", "\"ruleCheck\":\"UNKNOWN\"");
            if (input.contains("\"line\":4")) return "{\"ruleCheck\":\"PASS\"}";
            return pass.replace("\"suggestionCheck\":\"PASS\"", "\"suggestionCheck\":\"FAIL\"");
        };
        service.review(platform.pull,()->true);
        var record = archive.list().get(0);
        assertThat(record.status()).isEqualTo("PARTIAL");
        assertThat(record.verifications()).extracting(v->v.status().name())
            .containsExactly("CONFIRMED","REJECTED","INSUFFICIENT_EVIDENCE","FAILED","SUGGESTION_FAILED");
        assertThat(record.verifications()).extracting(v->v.published()).containsExactly(true,false,false,false,false);
        assertThat(platform.lines).extracting(LineFinding::line).containsExactly(1);
        assertThat(platform.summary).doesNotContain("虚构的缺测");
        assertThat(messages.get(0)).doesNotContain("虚构的缺测","不存在的测试","src/a.java:2");
        assertThat(archive.load(platform.pull).head).isNull();
        assertThat(archive.load(platform.pull).published).hasSize(1);
        assertThat(record.ruleStats().get("R6")).isEqualTo(new FindingFilter.RuleStat(1,3));
    }

    @Test void correctedSuggestionNeedsItsOwnConfirmationAndCannotRetryAgain() throws Exception {
        full = List.of(file(2));
        response = new Findings(lines(2), List.of());
        service.verdict = input -> {
            String pass = FixtureReviewService.confirmed(input);
            if (input.contains("已核实的修正") && input.contains("\"line\":1")) return pass;
            return pass.replace("\"suggestionCheck\":\"PASS\"", "\"suggestionCheck\":\"FAIL\",\"correctedSuggestion\":\"已核实的修正\"");
        };
        service.review(platform.pull,()->true);
        assertThat(platform.lines).extracting(LineFinding::suggestion).containsExactly("已核实的修正");
        var records = archive.list().get(0).verifications();
        assertThat(records).allSatisfy(v -> assertThat(v.attempts()).hasSize(2));
        assertThat(records).extracting(v->v.status().name()).containsExactly("CONFIRMED","SUGGESTION_FAILED");
    }

    @Test void missingEvidenceAndConflictingVerdictsFailClosedAndSecretsAreMasked() throws Exception {
        full = List.of(file(3));
        response = new Findings(lines(3), List.of());
        String secret = "ghp_" + "a".repeat(32);
        service.verdict = input -> {
            String pass = FixtureReviewService.confirmed(input);
            if (input.contains("\"line\":1")) return pass.replace("problem1","invented");
            if (input.contains("\"line\":2")) return pass.replace("\"ruleCheck\":","\"ruleCheck\":\"FAIL\",\"ruleCheck\":");
            return pass.replace("代码与规则匹配",secret);
        };
        service.review(platform.pull,()->true);
        var record = archive.list().get(0);
        assertThat(record.verifications()).extracting(v->v.status().name())
            .containsExactly("INSUFFICIENT_EVIDENCE","FAILED","CONFIRMED");
        assertThat(mapper.writeValueAsString(record)).doesNotContain(secret);
        assertThat(platform.lines).extracting(LineFinding::line).containsExactly(3);
    }

    @Test void publishesAllTwentyCommentsAndReplacesPrLevelResultOnIncremental()throws Exception {
        full=List.of(file(20));response=new Findings(lines(20),List.of(new PrFinding("P1","R5",List.of("src/a.java"),"新增分支缺少测试","添加测试")));
        service.review(platform.pull,()->true);
        assertThat(platform.lines).hasSize(20);
        assertThat(platform.summary).contains("R5").doesNotContain("unchanged.png").contains("P0 0 条，P1 1 条，P2 20 条").doesNotContain("P2=");
        long summaryId=platform.summaryId;
        platform.pull=new Pull("owner/repo",3,"b".repeat(40));
        full=List.of(file(21));delta=List.of(new ChangedFile("src/a.java","modified","@@ -20 +20,2 @@\n problem20\n+problem21\n",1,0));
        response=new Findings(lines(21),List.of());
        service.review(platform.pull,()->true);
        assertThat(platform.lines).hasSize(21);
        assertThat(platform.summary).doesNotContain("[R5]").contains("增量");
        assertThat(platform.summaryId).isEqualTo(summaryId);
        assertThat(archive.load(platform.pull).head).isEqualTo(platform.pull.head());
        assertThat(archive.list()).hasSize(2);
        assertThat(messages).hasSize(2);
        assertThat(messages.get(0)).contains("src/a.java:20").contains("评审完成").contains("P0 0 条，P1 1 条，P2 20 条")
            .doesNotContain("SUCCESS").doesNotContain("P2=")
            .contains("建议：重复注释没有说明原因，应删除").contains("建议：添加测试").doesNotContain("problem1").doesNotContain("证据");
    }
    @Test void notificationOmitsEvidenceLinesCopiedIntoSuggestions()throws Exception {
        String evidence="return cachedValue.orElse(null);";
        full=List.of(new ChangedFile("src/a.java","added","@@ -0,0 +1 @@\n+"+evidence+"\n",1,0));
        response=new Findings(List.of(new LineFinding("src/a.java",1,"P1","R1",evidence,"不要这样写：\n"+evidence+"\n改为在找不到时抛出异常")),List.of());
        service.review(platform.pull,()->true);
        assertThat(platform.lines).hasSize(1);
        assertThat(messages).hasSize(1);
        assertThat(messages.get(0)).doesNotContain(evidence).contains("不要这样写").contains("改为在找不到时抛出异常").contains("证据代码已省略");
    }
    @Test void recordKeepsMaskedEvidenceForLineFindingsButNotificationDoesNot()throws Exception {
        String secret="fixture-only-long-secret";
        String code="return cachedValue.orElse(null);",leak="String key = \""+secret+"\";";
        full=List.of(new ChangedFile("src/a.java","added","@@ -0,0 +1,2 @@\n+"+code+"\n+"+leak+"\n",2,0));
        response=new Findings(List.of(new LineFinding("src/a.java",1,"P1","R1",code,"找不到时应抛出异常"),
            new LineFinding("src/a.java",2,"P0","R2",leak,"移除密钥")),
            List.of(new PrFinding("P1","R5",List.of("src/a.java"),"新增分支缺少测试","添加测试")));
        service.review(platform.pull,()->true);
        var record=archive.list().get(0);
        assertThat(record.findings()).filteredOn(i->"R1".equals(i.rule())).singleElement()
            .satisfies(i->assertThat(i.evidence()).isEqualTo(code));
        assertThat(record.findings()).filteredOn(i->"R2".equals(i.rule())).singleElement()
            .satisfies(i->assertThat(i.evidence()).isNotBlank().startsWith("St").doesNotContain(secret));
        assertThat(record.findings()).filteredOn(i->"R5".equals(i.rule())).singleElement()
            .satisfies(i->assertThat(i.evidence()).isNull());
        assertThat(messages.get(0)).doesNotContain(code).doesNotContain(secret);
    }
    @Test void subagentFailureIsRecordedWithTheFailingSubagentAndEachStatus()throws Exception {
        full=List.of(file(1));
        String reason="子智能体评审失败：风格与聚焦（模型轮数已达上限（12 轮））";
        var metrics=List.of(
            new dev.prreview.agent.SubagentReview.SubagentMetric("security",false,"",900,1,0,"CANCELLED","因「风格与聚焦」失败已取消"),
            new dev.prreview.agent.SubagentReview.SubagentMetric("style",false,"",1200,12,0,"FAILED","模型轮数已达上限（12 轮）"),
            new dev.prreview.agent.SubagentReview.SubagentMetric("team",true,"未启用对应规则",0,0,0));
        engineError=new dev.prreview.agent.SubagentReview.Failed(reason,metrics,new IllegalStateException("模型轮数已达上限（12 轮）"));
        service.review(platform.pull,()->true);
        var record=archive.list().get(0);
        assertThat(record.status()).isEqualTo("FAILED");
        assertThat(record.failure()).isEqualTo(reason);
        assertThat(record.subagents()).extracting(m->m.name()+":"+m.status()+":"+m.failure())
            .containsExactly("security:CANCELLED:因「风格与聚焦」失败已取消","style:FAILED:模型轮数已达上限（12 轮）","team:SKIPPED:null");
        assertThat(messages.get(0)).contains(reason);
        assertThat(platform.summary).contains(reason);
    }
    @Test void redactionAndForcePushKeepPublishedKeys()throws Exception {
        String secret="fixture-only-long-secret";
        String evidence="String key = \""+secret+"\";";
        full=List.of(new ChangedFile("src/a.java","added","@@ -0,0 +1 @@\n+"+evidence+"\n",1,0),
            new ChangedFile(".env","added","",0,0));
        response=new Findings(List.of(new LineFinding("src/a.java",1,"P0","R2",evidence,"移除 "+secret)),List.of());
        service.review(platform.pull,()->true);
        assertThat(platform.lines).singleElement().satisfies(f->assertThat(f.toString()).doesNotContain(secret));
        assertThat(platform.summary).contains("疑似密钥文件").doesNotContain(secret);
        platform.pull=new Pull("owner/repo",3,"c".repeat(40));ancestor=false;
        service.review(platform.pull,()->true);
        assertThat(platform.summary).contains("全量");
        assertThat(platform.lines).hasSize(1);
        try(var paths=Files.walk(dir)){
            for(Path p:paths.filter(Files::isRegularFile).toList())assertThat(Files.readString(p)).doesNotContain(secret);
        }
        assertThat(messages.toString()).doesNotContain(secret);
    }
    @Test void closedAndModelFailureAreRecordedAndFailureNotificationSurvivesGitHubFailure()throws Exception {
        platform.open=false;service.review(platform.pull,()->true);
        assertThat(engineCalls.get()).isZero();assertThat(platform.summary).isEmpty();assertThat(messages).isEmpty();
        assertThat(archive.list()).isEmpty();
        assertThat(archive.prStates()).containsEntry(Archive.prKey(platform.pull),"CLOSED");
        platform.open=true;platform.fail=true;service.review(platform.pull,()->true);
        assertThat(messages).hasSize(1);assertThat(messages.get(0)).contains("评审失败").doesNotContain("FAILED");
        assertThat(archive.list()).singleElement().satisfies(r->{
            assertThat(r.status()).isEqualTo("FAILED");
            assertThat(r.prState()).isEqualTo("OPEN");
        });
    }
    @Test void repositoryRemovedFromWhitelistCancelsWithoutCommentsOrNotifications()throws Exception {
        full=List.of(file(2));response=new Findings(lines(2),List.of());
        when(settings.repositories()).thenReturn(Set.of());
        service.review(platform.pull,()->true);
        assertThat(engineCalls.get()).isZero();assertThat(platform.lines).isEmpty();assertThat(platform.summary).isEmpty();assertThat(messages).isEmpty();
        when(settings.repositories()).thenReturn(Set.of("owner/repo"),Set.of());
        service.review(platform.pull,()->true);
        assertThat(engineCalls.get()).isEqualTo(1);assertThat(platform.lines).isEmpty();assertThat(platform.summary).isEmpty();assertThat(messages).isEmpty();
        assertThat(archive.list()).isEmpty();
    }
    @Test void outOfScopeCountsAreAddedToRuleStatsOnlyForActiveRules() {
        var merged=ReviewService.mergeOutOfScope(Map.of("R2",new FindingFilter.RuleStat(3,1)),Map.of("R2",2,"R5",1,"R99",4),Set.of("R2","R5"));
        assertThat(merged).containsEntry("R2",new FindingFilter.RuleStat(3,3)).containsEntry("R5",new FindingFilter.RuleStat(0,1)).doesNotContainKey("R99");
    }
    @Test void changingTheTargetBranchTriggersOneFullReviewOfTheSameHead()throws Exception {
        full=List.of(file(2));response=new Findings(lines(2),List.of());
        service.review(platform.pull,()->true);
        service.review(platform.pull,()->true);
        assertThat(engineCalls.get()).isEqualTo(1);
        platform.target="develop";
        service.review(platform.pull,()->true);
        assertThat(engineCalls.get()).isEqualTo(2);
        assertThat(platform.summary).contains("全量");
        service.review(platform.pull,()->true);
        assertThat(engineCalls.get()).isEqualTo(2);
        assertThat(archive.load(platform.pull).targetBranch).isEqualTo("develop");
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
    void oldSuccessfulSessionGetsOneFullReviewWhenTargetIsUnknown(boolean sameHead)throws Exception {
        Path session=dir.resolve("sessions/owner/repo/3.json");
        Files.createDirectories(session.getParent());
        Files.writeString(session,"{\"head\":\""+(sameHead?platform.pull.head():"d".repeat(40))+"\"}");
        platform.target="develop";
        service.review(platform.pull,()->true);
        assertThat(engineCalls.get()).isEqualTo(1);
        assertThat(platform.summary).contains("评审范围：全量评审");
        assertThat(archive.load(platform.pull).targetBranch).isEqualTo("develop");
        service.review(platform.pull,()->true);
        assertThat(engineCalls.get()).isEqualTo(1);
    }

    @Test void targetChangesDuringModelRunCancelPublication()throws Exception {
        var source=mock(ReviewSource.class);
        when(source.root()).thenReturn(dir);
        var candidate=new FixtureReviewService(policy,platform,settings,new NotificationService((n,s,t)->{}),archive,
            (pull,base)->source,(model,tools,session,previous,timeout,calls)->{
                platform.target="develop";
                return new Findings(List.of(),List.of());
            });
        candidate.review(platform.pull,()->true);
        assertThat(archive.list()).isEmpty();
        assertThat(platform.summary).isEmpty();
    }
    @Test void onlyAddedLinesArePublishedAndPlatformIsRecorded()throws Exception {
        full=List.of(new ChangedFile("src/a.java","modified","@@ -1,3 +1,4 @@\n context1\n+added\n context2\n context3\n",1,0));
        response=new Findings(List.of(
            new LineFinding("src/a.java",2,"P2","R6","added","新增行的问题"),
            new LineFinding("src/a.java",3,"P2","R4","context2","上下文行的问题")),List.of());
        service.review(platform.pull,()->true);
        assertThat(platform.lines).extracting(LineFinding::line).containsExactly(2);
        assertThat(platform.oldLines).containsExactly((Integer)null);
        assertThat(archive.list()).singleElement().satisfies(r->{
            assertThat(r.discarded()).singleElement().asString().contains("新增行");
            assertThat(r.platform()).isEqualTo("GITHUB");
            assertThat(r.sourceBranch()).isEqualTo("feature");
            assertThat(r.targetBranch()).isEqualTo("main");
        });
    }
    @Test void incrementalFailurePreservesPreviousSummaryWithoutNestingAcrossConsecutiveFailures()throws Exception {
        String commit1="a".repeat(40),commit2="b".repeat(40),commit3="c".repeat(40),commit4="d".repeat(40);
        full=List.of(file(1));
        response=new Findings(List.of(),List.of(new PrFinding("P1","R5",List.of("src/a.java"),"新增分支缺少测试","补充单元测试")));
        service.review(platform.pull,()->true);
        assertThat(platform.summary).contains("新增分支缺少测试").contains("补充单元测试");

        platform.pull=new Pull("owner/repo",3,commit2);
        engineError=new IllegalStateException("rate limited");
        service.review(platform.pull,()->true);
        assertThat(platform.summary).contains("评审未完成").contains(commit2)
            .contains("最近一次已完成评审的总结").contains(commit1)
            .contains("[P1][R5]").contains("新增分支缺少测试").contains("补充单元测试");

        platform.pull=new Pull("owner/repo",3,commit3);
        service.review(platform.pull,()->true);
        assertThat(platform.summary).contains(commit3).contains("新增分支缺少测试");
        assertThat(platform.summary.split("评审未完成",-1)).hasSize(2);

        platform.pull=new Pull("owner/repo",3,commit4);
        engineError=null;
        response=new Findings(List.of(),List.of());
        service.review(platform.pull,()->true);
        assertThat(platform.summary).doesNotContain("评审未完成").doesNotContain("[R5]").contains(commit4);
    }
    @Test void incrementalFailureFallsBackToPreviousPrIssuesForLegacySession()throws Exception {
        String oldHead="a".repeat(40),nextHead="b".repeat(40);
        var legacy=new Archive.Session();
        legacy.head=oldHead;legacy.targetBranch="main";legacy.summaryId=5L;
        legacy.previousPr=List.of(new Archive.Issue(null,null,List.of("src/a.java"),"R5","P1","新增分支缺少测试"));
        archive.save(platform.pull,legacy);
        platform.pull=new Pull("owner/repo",3,nextHead);
        engineError=new IllegalStateException("timeout");
        service.review(platform.pull,()->true);
        assertThat(platform.summary).contains("评审未完成").contains(nextHead)
            .contains("最近一次已完成评审的 PR 级意见").contains(oldHead)
            .contains("[P1][R5] 新增分支缺少测试").contains("src/a.java");
    }
    @Test void batchCapablePlatformPublishesAllLinesInOneBatchWithSingleOpenCheck()throws Exception {
        var batchPlatform=new FakePlatform() {
            int infoCalls;
            List<Integer> batchSizes=new ArrayList<>();
            @Override public Info info(Pull p){infoCalls++;return super.info(p);}
            @Override public int linePublishBatchSize(Pull p){return 50;}
            @Override public void publishLines(Pull p,List<LineComment> comments,PublishedCallback onPublished)throws Exception {
                batchSizes.add(comments.size());
                super.publishLines(p,comments,onPublished);
            }
        };
        var batchService=new FixtureReviewService(policy,batchPlatform,settings,new NotificationService((n,s,t)->{}),archive,
            (pull,base)->new ReviewSource(){
                public Path root(){return dir;}
                public String mergeBase(String b,String h){return b;}
                public boolean ancestor(String older,String h){return older!=null;}
                public List<ChangedFile> diff(String b,String h,int max){return full;}
                public void export(String h){}
                public Map<String,String> skipped(){return Map.of();}
                public void close(){}
            },(model,tools,session,previous,timeout,calls)->response);
        full=List.of(file(20));response=new Findings(lines(20),List.of());
        batchService.review(batchPlatform.pull,()->true);
        assertThat(batchPlatform.lines).hasSize(20);
        assertThat(batchPlatform.batchSizes).containsExactly(20);
        assertThat(batchPlatform.infoCalls).isEqualTo(3); // awaitDiffInfo + 1 batch assertOpen + summary assertOpen
    }
    @Test void partialSubagentDegradationPublishesCompletedFindingsAndAllowsRetryWithoutDuplicating()throws Exception {
        String code1="String key = \"fixture-secret-123456\";",code2="catch (Exception ignored) {}";
        full=List.of(new ChangedFile("src/a.java","added","@@ -0,0 +1,2 @@\n+"+code1+"\n+"+code2+"\n",2,0));
        AtomicInteger runCount=new AtomicInteger();
        var partialService=new FixtureReviewService(policy,platform,settings,new NotificationService((n,s,t)->messages.add(t)),archive,
            new dev.prreview.agent.RuleWorkspace(policy.data),
            (pull,base)->new ReviewSource(){
                public Path root(){return dir;}
                public String mergeBase(String b,String h){return b;}
                public boolean ancestor(String older,String h){return older!=null;}
                public List<ChangedFile> diff(String b,String h,int max){return full;}
                public void export(String h){}
                public Map<String,String> skipped(){return Map.of();}
                public void close(){}
            },(rules,reviewable,model,tools,session,previous,timeout,calls,expired)->{
                calls.addAndGet(2);
                if(runCount.incrementAndGet()==1) {
                    var metrics=List.of(
                        new dev.prreview.agent.SubagentReview.SubagentMetric("security",false,"",500,1,1,"SUCCESS",null),
                        new dev.prreview.agent.SubagentReview.SubagentMetric("testing",false,"",600,1,1,"SUCCESS",null),
                        new dev.prreview.agent.SubagentReview.SubagentMetric("style",false,"",1200,12,0,"FAILED","模型轮数已达上限（12 轮），未产出有效结果"));
                    return new dev.prreview.agent.SubagentReview.Result(
                        new Findings(List.of(new LineFinding("src/a.java",1,"P0","R2",code1,"移除密钥")),
                            List.of(new PrFinding("P1","R5",List.of("src/a.java"),"缺少测试","补测试"))),
                        metrics,List.of(),Map.of(),"部分子智能体未完成：风格与聚焦（模型轮数已达上限（12 轮），未产出有效结果）");
                }
                var metrics=List.of(
                    new dev.prreview.agent.SubagentReview.SubagentMetric("security",false,"",300,1,1,"SUCCESS",null),
                    new dev.prreview.agent.SubagentReview.SubagentMetric("testing",false,"",300,1,1,"SUCCESS",null),
                    new dev.prreview.agent.SubagentReview.SubagentMetric("style",false,"",400,1,1,"SUCCESS",null));
                return new dev.prreview.agent.SubagentReview.Result(
                    new Findings(List.of(new LineFinding("src/a.java",1,"P0","R2",code1,"移除密钥"),
                        new LineFinding("src/a.java",2,"P1","R1",code2,"不要吞掉异常")),
                        List.of(new PrFinding("P1","R5",List.of("src/a.java"),"缺少测试","补测试"))),
                    metrics);
            });

        partialService.review(platform.pull,()->true);
        assertThat(platform.lines).hasSize(1);
        assertThat(platform.summary).contains("评审部分完成").contains("未完成的评审维度").contains("风格与聚焦").contains("[P1][R5]");
        assertThat(archive.load(platform.pull).head).isNull();
        assertThat(archive.load(platform.pull).published).hasSize(1);
        assertThat(archive.list().get(0).status()).isEqualTo("PARTIAL");
        assertThat(messages.get(0)).contains("评审部分完成").contains("部分子智能体未完成：风格与聚焦");

        partialService.review(platform.pull,()->true);
        assertThat(runCount.get()).isEqualTo(2);
        assertThat(platform.lines).hasSize(2);
        assertThat(platform.summary).contains("评审完成").doesNotContain("评审部分完成").contains("[P1][R5]");
        assertThat(archive.load(platform.pull).head).isEqualTo(platform.pull.head());
        assertThat(archive.list().get(0).status()).isEqualTo("SUCCESS");
    }
    @Test void partialDegradationOnIncrementalCommitPreservesPreviousSummaryAndRealPublishError()throws Exception {
        String code="catch (Exception ignored) {}";
        full=List.of(new ChangedFile("src/a.java","added","@@ -0,0 +1 @@\n+"+code+"\n",1,0));
        AtomicInteger step=new AtomicInteger();
        var failingPublish=new FakePlatform() {
            boolean rejectPublish;
            @Override public long publishLine(Pull p,LineFinding f,String key,Integer oldLine) {
                if(rejectPublish)throw new GitHubClient.PlatformException(403);
                return super.publishLine(p,f,key,oldLine);
            }
        };
        var partialService=new FixtureReviewService(policy,failingPublish,settings,new NotificationService((n,s,t)->messages.add(t)),archive,
            new dev.prreview.agent.RuleWorkspace(policy.data),
            (pull,base)->new ReviewSource(){
                public Path root(){return dir;}
                public String mergeBase(String b,String h){return b;}
                public boolean ancestor(String older,String h){return older!=null;}
                public List<ChangedFile> diff(String b,String h,int max){return full;}
                public void export(String h){}
                public Map<String,String> skipped(){return Map.of();}
                public void close(){}
            },(rules,reviewable,model,tools,session,previous,timeout,calls,expired)->{
                int n=step.incrementAndGet();
                if(n==1) {
                    return new dev.prreview.agent.SubagentReview.Result(
                        new Findings(List.of(),List.of(new PrFinding("P1","R5",List.of("src/a.java"),"新增分支缺少测试","补充单测"))),
                        List.of(new dev.prreview.agent.SubagentReview.SubagentMetric("testing",false,"",100,1,1,"SUCCESS",null)));
                }
                return new dev.prreview.agent.SubagentReview.Result(
                    new Findings(List.of(),List.of()),
                    List.of(
                        new dev.prreview.agent.SubagentReview.SubagentMetric("security",false,"",100,1,0,"SUCCESS",null),
                        new dev.prreview.agent.SubagentReview.SubagentMetric("testing",false,"",200,1,0,"FAILED","模型服务限流（429）")),
                    List.of(),Map.of(),"部分子智能体未完成：测试覆盖（模型服务限流（429））");
            });

        partialService.review(failingPublish.pull,()->true);
        assertThat(failingPublish.summary).contains("新增分支缺少测试");

        failingPublish.pull=new Pull("owner/repo",3,"b".repeat(40));
        partialService.review(failingPublish.pull,()->true);
        assertThat(failingPublish.summary)
            .contains("评审部分完成")
            .contains("未完成的评审维度")
            .contains("测试覆盖：模型服务限流（429）")
            .contains("最近一次已完成评审的总结")
            .contains("新增分支缺少测试");

        var timedPolicy=new Policy(new MockEnvironment().withProperty("APP_DATA_DIR",dir.toString())
            .withProperty("GITHUB_TOKEN","fixture").withProperty("GITHUB_WEBHOOK_SECRET","fixture")
            .withProperty("REVIEW_TIMEOUT_SECONDS","1"));
        failingPublish.rejectPublish=true;
        failingPublish.pull=new Pull("owner/repo",3,"c".repeat(40));
        var timedService=new FixtureReviewService(timedPolicy,failingPublish,settings,new NotificationService((n,s,t)->messages.add(t)),archive,
            new dev.prreview.agent.RuleWorkspace(timedPolicy.data),
            (pull,base)->new ReviewSource(){
                public Path root(){return dir;}
                public String mergeBase(String b,String h){return b;}
                public boolean ancestor(String older,String h){return older!=null;}
                public List<ChangedFile> diff(String b,String h,int max){return full;}
                public void export(String h){}
                public Map<String,String> skipped(){return Map.of();}
                public void close(){}
            },(rules,reviewable,model,tools,session,previous,timeout,calls,expired)->{
                return new dev.prreview.agent.SubagentReview.Result(
                    new Findings(List.of(new LineFinding("src/a.java",1,"P1","R1",code,"不要吞异常")),List.of()),
                    List.of(
                        new dev.prreview.agent.SubagentReview.SubagentMetric("style",false,"",100,1,1,"SUCCESS",null),
                        new dev.prreview.agent.SubagentReview.SubagentMetric("testing",false,"",1000,1,0,"FAILED","超时（超过整次评审的总时限仍未完成）")),
                    List.of(),Map.of(),"部分子智能体未完成：测试覆盖（超时（超过整次评审的总时限仍未完成））");
            });
        timedService.review(failingPublish.pull,()->true);
        assertThat(archive.list().get(0)).satisfies(r->{
            assertThat(r.status()).isEqualTo("FAILED");
            assertThat(r.failure()).contains("403").doesNotContain("评审超时");
        });
    }
    Policy timedPolicy(String seconds,String grace) {
        var env=new MockEnvironment().withProperty("APP_DATA_DIR",dir.toString())
            .withProperty("GITHUB_TOKEN","fixture").withProperty("GITHUB_WEBHOOK_SECRET","fixture")
            .withProperty("REVIEW_TIMEOUT_SECONDS",seconds);
        if(grace!=null)env.withProperty("REVIEW_PUBLISH_GRACE_SECONDS",grace);
        return new Policy(env);
    }
    ReviewService timedService(Policy timed,PlatformClient target,ReviewService.SubagentEngine engine)throws Exception {
        return new FixtureReviewService(timed,target,settings,new NotificationService((n,s,t)->messages.add(t)),archive,
            new dev.prreview.agent.RuleWorkspace(timed.data),
            (pull,base)->new ReviewSource(){
                public Path root(){return dir;}
                public String mergeBase(String b,String h){return b;}
                public boolean ancestor(String older,String h){return older!=null;}
                public List<ChangedFile> diff(String b,String h,int max){return full;}
                public void export(String h){}
                public Map<String,String> skipped(){return Map.of();}
                public void close(){}
            },engine);
    }
    static void waitUntilExpired(java.util.function.BooleanSupplier expired) {
        long until=System.currentTimeMillis()+3000;
        while(!expired.getAsBoolean()&&System.currentTimeMillis()<until) {
            try{Thread.sleep(20);}catch(InterruptedException ignored){}
        }
    }
    static dev.prreview.agent.SubagentReview.Result timedResult(String code,boolean partial) {
        var findings=new Findings(List.of(new LineFinding("src/a.java",1,"P1","R1",code,"不要吞异常")),List.of());
        var done=new dev.prreview.agent.SubagentReview.SubagentMetric("style",false,"",100,1,1,"SUCCESS",null);
        if(!partial)return new dev.prreview.agent.SubagentReview.Result(findings,List.of(done));
        return new dev.prreview.agent.SubagentReview.Result(findings,
            List.of(done,new dev.prreview.agent.SubagentReview.SubagentMetric("testing",false,"",1000,1,0,"FAILED","超时（超过整次评审的总时限仍未完成）")),
            List.of(),Map.of(),"部分子智能体未完成：测试覆盖（超时（超过整次评审的总时限仍未完成））");
    }
    @Test @Timeout(20) void unverifiedResultsAtDeadlineAreBlockedWhetherFullOrPartial()throws Exception {
        String code="catch (Exception ignored) {}";
        full=List.of(new ChangedFile("src/a.java","added","@@ -0,0 +1 @@\n+"+code+"\n",1,0));
        AtomicBoolean partialRun=new AtomicBoolean();
        var timed=timedService(timedPolicy("1",null),platform,(rules,reviewable,model,tools,session,previous,timeout,calls,expired)->{
            waitUntilExpired(expired);
            return timedResult(code,partialRun.get());
        });

        timed.review(platform.pull,()->true);
        assertThat(archive.list().get(0)).satisfies(r->{
            assertThat(r.status()).isEqualTo("PARTIAL");
            assertThat(r.failure()).contains("独立复审","超时");
            assertThat(r.verifications()).singleElement().satisfies(v -> assertThat(v.published()).isFalse());
        });
        assertThat(platform.lines).isEmpty();
        assertThat(archive.load(platform.pull).head).isNull();

        partialRun.set(true);
        platform.pull=new Pull("owner/repo",3,"b".repeat(40));
        timed.review(platform.pull,()->true);
        assertThat(archive.list().get(0).status()).isEqualTo("PARTIAL");
    }
    @Test @Timeout(20) void publishingThatOverrunsTheGraceFailsAsTimeout()throws Exception {
        String code="catch (Exception ignored) {}";
        full=List.of(new ChangedFile("src/a.java","added","@@ -0,0 +1 @@\n+"+code+"\n",1,0));
        var slow=new FakePlatform() {
            @Override public long publishLine(Pull p,LineFinding f,String key,Integer oldLine) {
                try{Thread.sleep(10_000);}
                catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException("发布被打断");}
                return super.publishLine(p,f,key,oldLine);
            }
        };
        var timed=timedService(timedPolicy("1","1"),slow,(rules,reviewable,model,tools,session,previous,timeout,calls,expired)->{
            return timedResult(code,true);
        });

        long begin=System.nanoTime();
        timed.review(slow.pull,()->true);
        assertThat(java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-begin)).isLessThan(6000);
        assertThat(slow.lines).isEmpty();
        assertThat(archive.list().get(0)).satisfies(r->{
            assertThat(r.status()).isEqualTo("FAILED");
            assertThat(r.failure()).contains("评审超时");
        });
    }
    static class FakePlatform implements PlatformClient {
        Pull pull=new Pull("owner/repo",3,"a".repeat(40));
        boolean open=true,fail;String target="main";
        List<LineFinding> lines=new ArrayList<>();
        List<Integer> oldLines=new ArrayList<>();
        Map<String,Long> markers=new HashMap<>();
        long summaryId;String summary="";
        public Info info(Pull p) {if(fail)throw new GitHubClient.PlatformException(401);return new Info(pull,"0".repeat(40),"title","body","feature",target,open,false,false);}
        public Map<String,Long> comments(Pull p){return Map.copyOf(markers);}
        public long publishLine(Pull p,LineFinding f,String key){lines.add(f);markers.put(key,100L+lines.size());return 100+lines.size();}
        @Override public long publishLine(Pull p,LineFinding f,String key,Integer oldLine){oldLines.add(oldLine);return publishLine(p,f,key);}
        public long summary(Pull p,Long id,String text){summary=text;if(summaryId==0)summaryId=5;markers.put("summary",summaryId);return summaryId;}
    }
}

package dev.prreview.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.admin.*;
import dev.prreview.finding.*;
import dev.prreview.notify.*;
import dev.prreview.platform.*;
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
    ReviewService service;
    @BeforeEach void setup()throws Exception {
        policy=new Policy(new MockEnvironment().withProperty("APP_DATA_DIR",dir.toString())
            .withProperty("GITHUB_TOKEN","fixture").withProperty("GITHUB_WEBHOOK_SECRET","fixture"));
        archive=new Archive(policy,mapper);
        when(settings.repositories()).thenReturn(Set.of("owner/repo"));
        when(settings.modelSnapshot()).thenReturn(new ModelSettings("https://fixture.invalid/v1","fixture","fixture"));
        when(settings.notificationSnapshot()).thenReturn(new NotificationSettings(NotificationSettings.Method.EMAIL,"test@example.invalid"));
        service=new ReviewService(policy,platform,settings,new NotificationService((n,s,t)->messages.add(t)),archive,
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
        platform.open=true;platform.fail=true;service.review(platform.pull,()->true);
        assertThat(messages).hasSize(1);assertThat(messages.get(0)).contains("评审失败").doesNotContain("FAILED");
        assertThat(archive.list()).anySatisfy(r->assertThat(r.status()).isEqualTo("FAILED"));
    }
    @Test void repositoryRemovedFromWhitelistCancelsWithoutCommentsOrNotifications()throws Exception {
        full=List.of(file(2));response=new Findings(lines(2),List.of());
        when(settings.repositories()).thenReturn(Set.of());
        service.review(platform.pull,()->true);
        assertThat(engineCalls.get()).isZero();assertThat(platform.lines).isEmpty();assertThat(platform.summary).isEmpty();assertThat(messages).isEmpty();
        when(settings.repositories()).thenReturn(Set.of("owner/repo"),Set.of());
        service.review(platform.pull,()->true);
        assertThat(engineCalls.get()).isEqualTo(1);assertThat(platform.lines).isEmpty();assertThat(platform.summary).isEmpty();assertThat(messages).isEmpty();
        assertThat(archive.list()).hasSize(2).allSatisfy(r->assertThat(r.status()).isEqualTo("CANCELLED"));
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
        var candidate=new ReviewService(policy,platform,settings,new NotificationService((n,s,t)->{}),archive,
            (pull,base)->source,(model,tools,session,previous,timeout,calls)->{
                platform.target="develop";
                return new Findings(List.of(),List.of());
            });
        candidate.review(platform.pull,()->true);
        assertThat(archive.list()).singleElement().satisfies(record->assertThat(record.status()).isEqualTo("CANCELLED"));
        assertThat(platform.summary).isEmpty();
    }
    @Test void unchangedContextLinesArePublishedWithTheirOldLineNumberAndPlatformIsRecorded()throws Exception {
        full=List.of(new ChangedFile("src/a.java","modified","@@ -1,3 +1,4 @@\n context1\n+added\n context2\n context3\n",1,0));
        response=new Findings(List.of(
            new LineFinding("src/a.java",2,"P2","R6","added","新增行的问题"),
            new LineFinding("src/a.java",3,"P2","R4","context2","上下文行的问题")),List.of());
        service.review(platform.pull,()->true);
        assertThat(platform.lines).extracting(LineFinding::line).containsExactly(2,3);
        assertThat(platform.oldLines).containsExactly(null,2);
        assertThat(archive.list()).singleElement().satisfies(r->assertThat(r.platform()).isEqualTo("GITHUB"));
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

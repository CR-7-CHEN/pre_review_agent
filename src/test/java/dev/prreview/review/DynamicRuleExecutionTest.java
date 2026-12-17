package dev.prreview.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.admin.*;
import dev.prreview.finding.*;
import dev.prreview.notify.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DynamicRuleExecutionTest {
    @TempDir Path directory;
    @Test void oneSnapshotControlsPromptAndValidationWhileNextReviewUsesEdits()throws Exception {
        var modelCalls=new AtomicInteger();
        var platform=new ReviewServiceTest.FakePlatform();
        var policy=policy();var mapper=new ObjectMapper();var archive=new Archive(policy,mapper);
        var service=new FixtureReviewService(policy,platform,settings(),new NotificationService((n,s,t)->{}),archive,
            (pull,base)->source(),(model,tools,session,previous,timeout,calls)->{
                modelCalls.incrementAndGet();
                replaceRules("R8","新规则内容");
                return new Findings(List.of(new LineFinding("a.java",1,"P1","R7","problem","检查新增约束"),
                    new LineFinding("a.java",1,"P1","R8","problem","检查新增约束")),List.of());
            });
        replaceRules("R7","原规则内容");
        service.review(platform.pull,()->true);
        assertThat(platform.lines).extracting(LineFinding::rule).containsExactly("R7");
        platform.pull=new Pull("owner/repo",3,"b".repeat(40));
        service.review(platform.pull,()->true);
        assertThat(platform.lines).extracting(LineFinding::rule).containsExactly("R7","R8");
        assertThat(modelCalls.get()).isEqualTo(2);
    }
    @Test void noRulesRecordsFailureWithoutCallingModelOrAdvancingHead()throws Exception {
        var platform=new ReviewServiceTest.FakePlatform();var policy=policy();var mapper=new ObjectMapper();
        var archive=new Archive(policy,mapper);var calls=new AtomicInteger();var messages=new ArrayList<String>();
        var service=new FixtureReviewService(policy,platform,settings(),new NotificationService((n,s,t)->messages.add(t)),archive,
            (pull,base)->source(),(model,tools,session,previous,timeout,count)->{calls.incrementAndGet();return new Findings(List.of(),List.of());});
        deleteRules();
        service.review(platform.pull,()->true);
        assertThat(calls.get()).isZero();assertThat(archive.load(platform.pull).head).isNull();
        assertThat(archive.list()).singleElement().satisfies(r->{assertThat(r.status()).isEqualTo("FAILED");assertThat(r.failure()).contains("未配置评审规则");});
        assertThat(platform.summary).contains("未配置评审规则").doesNotContain("未发现不符合项");
        assertThat(messages).singleElement().asString().contains("未配置评审规则");
    }
    @Test void noRulesReportsNoRulesEvenWhenModelIsNotConfigured()throws Exception {
        var platform=new ReviewServiceTest.FakePlatform();var policy=policy();var mapper=new ObjectMapper();
        var archive=new Archive(policy,mapper);
        var settings=settings();
        when(settings.modelSnapshot()).thenThrow(new AdminException("MODEL_NOT_CONFIGURED","尚未配置模型"));
        var service=new FixtureReviewService(policy,platform,settings,new NotificationService((n,s,t)->{}),archive,
            (pull,base)->source(),(model,tools,session,previous,timeout,count)->new Findings(List.of(),List.of()));
        deleteRules();
        service.review(platform.pull,()->true);
        verify(settings,never()).modelSnapshot();
        assertThat(archive.list()).singleElement().satisfies(r->{
            assertThat(r.status()).isEqualTo("FAILED");
            assertThat(r.failure()).contains("未配置评审规则");
        });
    }
    @Test void redeliveryOfReviewedHeadKeepsItsSummaryAfterRulesAreDeleted()throws Exception {
        var platform=new ReviewServiceTest.FakePlatform();var policy=policy();
        var archive=new Archive(policy,new ObjectMapper());
        var service=new FixtureReviewService(policy,platform,settings(),new NotificationService((n,s,t)->{}),archive,
            (pull,base)->source(),(model,tools,session,previous,timeout,count)->new Findings(List.of(),List.of()));
        service.review(platform.pull,()->true);
        String completed=platform.summary;
        assertThat(completed).contains("评审完成");
        deleteRules();
        service.review(platform.pull,()->true);
        assertThat(platform.summary).isEqualTo(completed);
    }
    Policy policy(){return new Policy(new MockEnvironment().withProperty("APP_DATA_DIR",directory.toString())
        .withProperty("GITHUB_TOKEN","fixture").withProperty("GITHUB_WEBHOOK_SECRET","fixture"));}
    SettingsService settings(){
        var settings=mock(SettingsService.class);when(settings.repositories()).thenReturn(Set.of("owner/repo"));
        when(settings.modelSnapshot()).thenReturn(new ModelSettings("https://fixture.invalid","fixture","fixture"));
        when(settings.notificationSnapshot()).thenReturn(new NotificationSettings(NotificationSettings.Method.EMAIL,"test@example.invalid"));
        return settings;
    }
    ReviewSource source(){return new ReviewSource(){
        public Path root(){return directory;}public String mergeBase(String b,String h){return b;}public boolean ancestor(String old,String h){return false;}
        public List<ChangedFile> diff(String b,String h,int max){return List.of(new ChangedFile("a.java","added","@@ -0,0 +1 @@\n+problem\n",1,0));}
        public void export(String h){}public Map<String,String> skipped(){return Map.of();}public void close(){}
    };}
    void deleteRules()throws Exception{
        try(var files=Files.list(directory.resolve("rules/skills"))){for(Path p:files.toList())Files.delete(p);}
    }
    void replaceRules(String id,String text)throws Exception{
        deleteRules();Files.writeString(directory.resolve("rules/skills").resolve(id+".md"),"# "+id+"\n\n"+text+"\n");
    }
}

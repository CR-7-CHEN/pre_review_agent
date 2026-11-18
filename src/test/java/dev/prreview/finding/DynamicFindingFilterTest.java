package dev.prreview.finding;

import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class DynamicFindingFilterTest {
    final ChangedFile source=new ChangedFile("a.java","added","@@ -0,0 +1 @@\n+problem\n",1,0);
    LineFinding line(String id){return new LineFinding(source.path(),1,"P1",id,"problem","解决实际问题");}
    PrFinding pr(String id){return new PrFinding("P1",id,List.of(source.path()),"存在整体问题","修复整体问题");}
    @Test void customIdsSupportBothScopesButDeletedAndInventedIdsAreRejected(){
        var input=new Findings(List.of(line("R7"),line("R8"),line("R1"),line("FAKE")),
            List.of(pr("R7"),pr("R8"),pr("R3"),pr("FAKE")));
        var result=new FindingFilter().filter(input,List.of(source),List.of(source),Set.of(),0,Set.of("R7","R8"));
        assertThat(result.lines()).extracting(a->a.finding().rule()).containsExactly("R7","R8");
        assertThat(result.prFindings()).extracting(PrFinding::rule).containsExactly("R7","R8");
        assertThat(result.discarded()).hasSize(4);
    }
    @Test void retainedBuiltinRulesKeepTheirOriginalScope(){
        var ids=Set.of("R1","R2","R3","R4","R5","R6");
        var result=new FindingFilter().filter(new Findings(List.of(line("R5")),List.of(pr("R1"),pr("R2"),pr("R4"))),
            List.of(source),List.of(source),Set.of(),0,ids);
        assertThat(result.lines()).isEmpty();assertThat(result.prFindings()).isEmpty();
        assertThat(result.discarded()).hasSize(4);
    }
    @Test void removingR2StopsFileFindingsWithoutWeakeningSensitiveProtection(){
        String hidden=UUID.randomUUID().toString();
        String evidence="token=\""+hidden+"\";";
        var java=new ChangedFile("a.java","added","@@ -0,0 +1 @@\n+"+evidence+"\n",1,0);
        var sensitive=new ChangedFile(".env","added","@@ -0,0 +1 @@\n+"+hidden+"\n",1,0);
        var input=new Findings(List.of(new LineFinding("a.java",1,"P0","R2",evidence,"删除"),
            new LineFinding(".env",1,"P1","R7",hidden,"读取此文件")),
            List.of(new PrFinding("P1","R7",List.of("a.java"),"不应复述 "+hidden,"去掉 "+hidden)));
        var result=new FindingFilter().filter(input,List.of(java,sensitive),List.of(java,sensitive),Set.of(),0,Set.of("R7"));
        assertThat(result.lines()).isEmpty();
        assertThat(result.prFindings()).singleElement().satisfies(f->assertThat(f.rule()).isEqualTo("R7"));
        assertThat(result.toString()).doesNotContain(hidden).doesNotContain("疑似密钥文件");
    }
    @Test void zeroEnabledRulesCannotPublishAnything(){
        var sensitive=new ChangedFile(".env","added","",0,0);
        var result=new FindingFilter().filter(new Findings(List.of(line("R1")),List.of(pr("R3"))),
            List.of(source),List.of(source,sensitive),Set.of(),0,Set.of());
        assertThat(result.lines()).isEmpty();assertThat(result.prFindings()).isEmpty();
    }
}

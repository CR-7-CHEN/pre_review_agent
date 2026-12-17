package dev.prreview.finding;

import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class FindingFilterTest {
    private final ChangedFile file = new ChangedFile("src/A.java", "modified", "@@ -1,2 +1,3 @@\n class A {\n+  throw new Error();\n }", 1, 0);

    @Test void rejectsUnanchoredEvidenceAndWrongPrFiles() {
        var input = new Findings(List.of(line(99,"throw new Error();"), line(2,"imaginary")),
                List.of(new PrFinding("P1","R5",List.of("missing.java"),"缺少测试","补测试")));
        var result = new FindingFilter().filter(input,List.of(file),List.of(file),Set.of(),0);
        assertThat(result.lines()).isEmpty();
        assertThat(result.prFindings()).isEmpty();
        assertThat(result.discarded()).hasSize(3);
    }

    @Test void deduplicatesByRawEvidenceAndKeepsAllSeveritiesWithoutDefaultLimit() {
        var findings = new ArrayList<LineFinding>();
        var patch = new StringBuilder("@@ -0,0 +1,20 @@\n");
        for(int i=1;i<=20;i++) { patch.append("+value ").append(i).append('\n'); findings.add(new LineFinding("x.java",i,"P2","R4","value "+i,"复用工具")); }
        var diff = List.of(new ChangedFile("x.java","added",patch.toString(),20,0));
        var first = new FindingFilter().filter(new Findings(findings,List.of()),diff,diff,Set.of(),0);
        assertThat(first.lines()).hasSize(20);
        var keys = new HashSet<String>(); first.lines().forEach(a -> keys.add(a.key()));
        assertThat(new FindingFilter().filter(new Findings(findings,List.of()),diff,diff,keys,0).lines()).isEmpty();
    }

    @Test void masksCredentialsInEveryOutputEvenWithoutAnR2Report() {
        String github="ghp_"+"A1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6Q7r8";
        String quoted="Sup3rS3cretValue!";
        String dbPassword="Hunter2Pass";
        String openai="sk-proj-abcdefghijklmnop1234";
        String pem="-----BEGIN RSA PRIVATE KEY-----\nMIIEowIBAAKCAQEAfixture\n-----END RSA PRIVATE KEY-----";
        String evidence="String dsn = \"postgres://app:"+dbPassword+"@db/main\";";
        var diff=List.of(new ChangedFile("src/A.java","added","@@ -0,0 +1 @@\n+"+evidence,1,0));
        var result=new FindingFilter().filter(new Findings(
                List.of(new LineFinding("src/A.java",1,"P1","R1",evidence,"改用配置读取，不要写死 "+github+"，也不要写 password = \""+quoted+"\"")),
                List.of(new PrFinding("P2","R6",List.of("src/A.java"),"多余的调试密钥 "+openai,"删除这段：\n"+pem))),diff,diff,Set.of(),0);
        assertThat(result.lines()).hasSize(1);
        assertThat(result.prFindings()).hasSize(1);
        assertThat(result.toString()).doesNotContain(github,quoted,dbPassword,openai,"MIIEowIBAAKCAQEAfixture");
        assertThat(result.lines().get(0).finding().suggestion()).contains("改用配置读取").contains("gh").contains("***");
    }

    @Test void ordinaryWordsAboutCredentialsAreNotMasked() {
        String suggestion="把 token 校验移到 filter 里，password 字段改用 char[]，调用 getToken() 前先判空";
        var diff=List.of(file);
        var result=new FindingFilter().filter(new Findings(List.of(line(2,"throw new Error();")).stream()
                .map(f->new LineFinding(f.path(),f.line(),f.severity(),f.rule(),f.evidence(),suggestion)).toList(),List.of()),diff,diff,Set.of(),0);
        assertThat(result.lines().get(0).finding().suggestion()).isEqualTo(suggestion);
    }

    @Test void masksR2EveryOutputAndGeneratesSensitiveFileFindingWithoutContent() {
        String secret="example-private-token-123456";
        var diff=List.of(new ChangedFile("a.java","added","@@ -0,0 +1 @@\n+token=\""+secret+"\";",1,0),
                new ChangedFile(".env","added",secret,1,0));
        var result=new FindingFilter().filter(new Findings(List.of(new LineFinding("a.java",1,"P0","R2","token=\""+secret+"\";",secret)),
                List.of(new PrFinding("P0","R2",List.of("a.java"),secret,secret))),diff,diff,Set.of(),0);
        assertThat(result.lines()).hasSize(1);
        assertThat(result.toString()).doesNotContain(secret);
        assertThat(result.prFindings()).hasSize(1);
        assertThat(result.prFindings().get(0).files()).containsExactly(".env");
    }

    @Test void prFindingsAreReevaluatedAndInvalidShapeIsDiscarded() {
        var valid=new PrFinding("P1","R5",List.of("src/A.java"),"新增分支缺少测试","补测试");
        var filter=new FindingFilter();
        assertThat(filter.filter(new Findings(List.of(),List.of(valid)),List.of(file),List.of(file),Set.of(),0).prFindings()).hasSize(1);
        assertThat(filter.filter(new Findings(List.of(),List.of()),List.of(file),List.of(file),Set.of(),0).prFindings()).isEmpty();
        assertThat(filter.filter(new Findings(Arrays.asList((LineFinding)null),List.of()),List.of(file),List.of(file),Set.of(),0).discarded()).hasSize(1);
    }

    private LineFinding line(int n,String evidence) { return new LineFinding(file.path(),n,"P1","R1",evidence,"修复根因"); }

    @Test void incrementalFindingMustAlsoBeAddressableOnCurrentPullRequest() {
        var delta=new ChangedFile("src/A.java","modified","@@ -10 +10 @@\n-removed intermediate work\n+restored original",1,1);
        var full=new ChangedFile("src/A.java","modified","@@ -100 +100 @@\n-old\n+changed",1,1);
        var input=new Findings(List.of(line(10,"restored original")),List.of());
        var filter=new FindingFilter();
        assertThat(filter.filter(input,List.of(delta),List.of(full),Set.of(),0).lines()).isEmpty();
        assertThat(filter.filter(input,List.of(delta),List.of(),Set.of(),0).lines()).isEmpty();
        assertThat(filter.filter(input,List.of(delta),List.of(delta),Set.of(),0).lines()).hasSize(1);
        var context=new ChangedFile("src/A.java","modified","@@ -10 +10,2 @@\n restored original\n+new change",1,0);
        assertThat(filter.filter(input,List.of(context),List.of(delta),Set.of(),0).lines()).isEmpty();
        assertThat(filter.filter(input,List.of(delta),List.of(context),Set.of(),0).lines()).isEmpty();
    }

    @Test void cannotRebroadcastSecretThroughAnotherRuleAndIgnoresDeletedSensitiveFile() {
        String value="example-"+"private-fixture";
        var first=new ChangedFile("a.java","added","@@ -0,0 +1,2 @@\n+token=\""+value+"\";\n+throw new Error();",2,0);
        var diff=List.of(first,new ChangedFile(".env","removed",null,0,1));
        var input=new Findings(List.of(new LineFinding("a.java",2,"P1","R1","throw new Error();","不要重复 "+value),
                new LineFinding("a.java",1,"P0","R2","token=\""+value+"\";",value)),
                List.of(new PrFinding("P1","R5",List.of("a.java"),"不要显示 "+value,value)));
        var result=new FindingFilter().filter(input,diff,diff,Set.of(),0);
        assertThat(result.lines()).hasSize(2);
        assertThat(result.prFindings()).hasSize(1);
        assertThat(result.toString()).doesNotContain(value);
    }

    @Test void missingRuleInLineOrPrFindingIsDiscardedWithoutThrowing() {
        var missingLine = new LineFinding(file.path(), 2, "P1", null, "throw new Error();", "缺少规则编号");
        var validLine = line(2, "throw new Error();");
        var missingPr = new PrFinding("P1", null, List.of(file.path()), "缺少规则编号", "补规则");
        var validPr = new PrFinding("P1", "R5", List.of(file.path()), "缺少测试", "补测试");
        var result = new FindingFilter().filter(
            new Findings(List.of(missingLine, validLine), List.of(missingPr, validPr)),
            List.of(file), List.of(file), Set.of(), 0);
        assertThat(result.lines()).singleElement().satisfies(a -> assertThat(a.finding().rule()).isEqualTo("R1"));
        assertThat(result.prFindings()).singleElement().satisfies(p -> assertThat(p.rule()).isEqualTo("R5"));
        assertThat(result.discarded()).containsExactly("行级意见格式或规则无效", "PR 级意见规则、文件或格式无效");
    }
}

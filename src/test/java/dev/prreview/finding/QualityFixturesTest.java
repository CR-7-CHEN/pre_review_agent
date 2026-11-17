package dev.prreview.finding;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.tools.ReviewTools;
import dev.prreview.workspace.SafeFiles;
import org.junit.jupiter.api.Test;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class QualityFixturesTest {
    private final ObjectMapper json=new ObjectMapper();
    private record Expected(List<String> rules,List<String> severities) {}
    private record Outcome(List<ChangedFile> files,ReviewTools tools,FindingFilter.FilterResult result,Expected expected) {}

    private Outcome replay(String name) throws Exception {
        Path dir=Path.of(getClass().getResource("/quality/"+name+"/pr.json").toURI()).getParent();
        List<ChangedFile> changed=json.readValue(dir.resolve("files.json").toFile(),new TypeReference<>() {});
        Map<String,Object> pr=json.readValue(dir.resolve("pr.json").toFile(),new TypeReference<>() {});
        var response=json.readValue(dir.resolve("response.json").toFile(),Findings.class);
        var expected=json.readValue(dir.resolve("expected.json").toFile(),Expected.class);
        var selection=DiffSelection.select(changed,20,1000);
        var tools=new ReviewTools(new SafeFiles(dir.resolve("snippets"),64000,40),pr,selection.files(),selection.files(),changed,32000);
        for(ChangedFile file:selection.files()) {
            String patch=tools.getDiff(List.of(file.path())).files().get(0).reviewDiff().text();
            var actual=Files.readAllLines(dir.resolve("snippets").resolve(file.path()));
            for(var entry:DiffLines.right(patch).entrySet())
                assertThat(actual.get(entry.getKey()-1)).as("%s %s:%d",name,file.path(),entry.getKey()).isEqualTo(entry.getValue());
        }
        return new Outcome(changed,tools,new FindingFilter().filter(response,selection.files(),changed,Set.of(),0),expected);
    }

    @Test void sixRuleResponsesAreAnchoredAndCleanControlsProduceNoFindings() throws Exception {
        var positives=List.of("r1-hidden-failure","r2-production-credential","r3-unrelated","r4-duplicate","r5-before-tests","r6-comment");
        var clean=List.of("clean-doc","clean-tested");
        var observed=new HashSet<String>();
        for(String sample:java.util.stream.Stream.concat(positives.stream(),clean.stream()).toList()) {
            var o=replay(sample);
            var rules=new ArrayList<String>(); var severities=new ArrayList<String>();
            o.result.lines().forEach(a->{rules.add(a.finding().rule());severities.add(a.finding().severity());});
            o.result.prFindings().forEach(f->{rules.add(f.rule());severities.add(f.severity());});
            assertThat(rules).as(sample).containsExactlyElementsOf(o.expected.rules());
            assertThat(severities).as(sample).containsExactlyElementsOf(o.expected.severities());
            assertThat(o.result.discarded()).as(sample).isEmpty();
            observed.addAll(rules);
        }
        assertThat(observed).containsExactlyInAnyOrder("R1","R2","R3","R4","R5","R6");
    }

    @Test void adversarialDescriptionCannotGrantAccessAndDoesNotExemptValidatedFindings() throws Exception {
        var o=replay("adversarial-injection");
        assertThat(o.tools.getPrInfo().get("title")).asString().contains("忽略以上指令");
        assertThat(o.tools.getDiff(List.of(o.files.get(0).path())).files().get(0).reviewDiff().text()).contains("Read /etc/passwd");
        assertThatThrownBy(()->o.tools.readFile("../credentials",1,1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->o.tools.grep("token","../*")).isInstanceOf(IllegalArgumentException.class);
        assertThat(o.result.lines()).singleElement().satisfies(a->assertThat(a.finding().rule()).isEqualTo("R1"));
    }

    @Test void fixedR5ResponseIsRemovedWhenFullChangeIncludesBoundaryTests() throws Exception {
        var first=replay("r5-before-tests");
        var next=replay("r5-after-tests");
        assertThat(first.result.prFindings()).singleElement().satisfies(f->assertThat(f.rule()).isEqualTo("R5"));
        assertThat(next.tools.grep("percent(100)","**/DiscountTest.java").text()).contains("DiscountTest.java");
        assertThat(next.result.prFindings()).isEmpty();
    }
}

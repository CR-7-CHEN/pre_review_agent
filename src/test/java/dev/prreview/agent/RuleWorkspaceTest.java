package dev.prreview.agent;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import static org.assertj.core.api.Assertions.*;

class RuleWorkspaceTest {
    @TempDir Path dir;
    @Test void restartPreservesEditedRulesAndNextReadTakesEffect()throws Exception {
        var initial=new RuleWorkspace(dir);
        assertThat(initial.read()).contains("R1","R6","R7","R8","R9","R10");
        Path rule=dir.resolve("rules/skills/R1.md");
        Files.writeString(rule,"R1 自定义规则测试");
        assertThat(initial.read()).contains("R1 自定义规则测试");
        var restarted=new RuleWorkspace(dir);
        assertThat(restarted.read()).contains("R1 自定义规则测试");
        assertThat(Files.readString(rule)).isEqualTo("R1 自定义规则测试");
    }
}

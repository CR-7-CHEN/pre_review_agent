package dev.prreview.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.agent.RuleWorkspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.*;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class RuleAdminTest {
    @TempDir Path dir;
    final ObjectMapper json=new ObjectMapper();

    @Test void adminCrudFeedsThePromptAndChecksStaleWrites() throws Exception {
        var rules=new RuleWorkspace(dir);
        var mvc=MockMvcBuilders.standaloneSetup(new RuleController(rules)).build();
        var url="/api/admin/rules";
        mvc.perform(get(url)).andExpect(status().isOk()).andExpect(jsonPath("$[9].id").value("R10"));
        mvc.perform(post(url).contentType("application/json").content(body("内容 A")))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.id").value("R11"));
        var snapshot=rules.snapshot();
        var update=json.writeValueAsString(Map.of("content","内容 B","previousContent","内容 A"));
        mvc.perform(put(url+"/R11").contentType("application/json").content(update)).andExpect(status().isOk());
        mvc.perform(put(url+"/R11").contentType("application/json").content(update)).andExpect(status().isConflict());
        mvc.perform(delete(url+"/R11").contentType("application/json").content(json.writeValueAsString(Map.of("previousContent","内容 A"))))
            .andExpect(status().isConflict());
        assertThat(snapshot.prompt()).contains("内容 A").doesNotContain("内容 B");
        assertThat(rules.snapshot().prompt()).contains("内容 B").doesNotContain("内容 A");
        mvc.perform(delete(url+"/R11").contentType("application/json").content(json.writeValueAsString(Map.of("previousContent","内容 B"))))
            .andExpect(status().isOk());
        assertThat(new RuleWorkspace(dir).snapshot().ruleIds()).doesNotContain("R11");
        mvc.perform(post(url).contentType("application/json").content(body("下一条"))).andExpect(jsonPath("$.id").value("R12"));
        mvc.perform(post(url).contentType("application/json").content(body("   "))).andExpect(status().isBadRequest());
        mvc.perform(post(url).contentType("application/json").content(body("a".repeat(16001)))).andExpect(status().isBadRequest());
        mvc.perform(put(url+"/AGENTS.md").contentType("application/json").content(update)).andExpect(status().isBadRequest());
    }

    @Test void deletingAllRulesSurvivesRestartAndUpgradePreservesLocalEdits() throws Exception {
        var skills=Files.createDirectories(dir.resolve("rules/skills"));
        Files.writeString(skills.resolve("R5.md"),"已有的自定义缺测标准");
        var rules=new RuleWorkspace(dir);
        assertThat(rules.snapshot().prompt()).contains("已有的自定义缺测标准");
        for (var entry:rules.list()) rules.delete(entry.id(),entry.content());
        var restarted=new RuleWorkspace(dir);
        assertThat(restarted.list()).isEmpty();
        assertThat(restarted.create("新的业务规范").id()).isEqualTo("R11");
    }

    @Test void capsSavedRulesAtTwentyAndAllowsCreationAfterDeletingOne() throws Exception {
        var rules=new RuleWorkspace(dir);
        var mvc=MockMvcBuilders.standaloneSetup(new RuleController(rules)).build();
        var url="/api/admin/rules";
        for (int i=11; i<20; i++) rules.create("规则 "+i);
        mvc.perform(post(url).contentType("application/json").content(body("第 20 条")))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.id").value("R20"));
        mvc.perform(post(url).contentType("application/json").content(body("第 21 条")))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("最多保存 20 条规则，请先删除一条再新增。"));
        assertThat(rules.list()).hasSize(20);

        rules.update("R20","第 20 条","修改第 20 条");
        rules.delete("R20","修改第 20 条");
        mvc.perform(post(url).contentType("application/json").content(body("补充规则")))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.id").value("R21"));
        assertThat(rules.list()).hasSize(20);
    }

    private String body(String value) throws Exception {
        return json.writeValueAsString(Map.of("content",value));
    }
}

package dev.prreview.agent;

import io.agentscope.core.model.Model;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.permission.*;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Path;

public final class ReviewHarness {
    public static HarnessAgent build(Model model, Toolkit tools, Path workspace, String prompt, int rounds) {
        return build(model,tools,workspace,prompt,rounds,new InMemoryAgentStateStore());
    }
    public static HarnessAgent build(Model model, Toolkit tools, Path workspace, String prompt, int rounds,AgentStateStore state) {
        var permissions=PermissionContextState.builder().mode(PermissionMode.DONT_ASK);
        var names=java.util.Set.copyOf(tools.getToolNames());
        for(String name:names)permissions.addAllowRule(name,new PermissionRule(name,null,PermissionBehavior.ALLOW,"review-policy"));
        var agent=HarnessAgent.builder().name("pr-review").model(model).toolkit(tools).workspace(workspace)
            .stateStore(state)
            .permissionContext(permissions.build())
            .sysPrompt(prompt).maxIters(rounds).maxRetries(1).enableMetaTool(false)
            .disableFilesystemTools().disableShellTool().disableWebTools().disableToolsConfig()
            .disableDynamicSkills().disableDefaultWorkspaceSkills().skillsEnabled(false)
            .disableDynamicSubagents().disableSubagents().enableTaskList(false)
            .disableMemoryTools().disableMemoryHooks().disableTranscript()
            .disableWorkspaceContext().disableAtPathExpansion().disableToolResultEviction()
            .compaction(CompactionConfig.builder().triggerTokens(24000).triggerMessages(60)
                .keepTokens(4000).flushBeforeCompact(false).offloadBeforeCompact(false).build())
            .enableAgentTracingLog(false).build();
        agent.getToolkit().removeTool("wait_async_results");
        if(agent.getStateStore()!=state)throw new IllegalStateException("会话存储未绑定");
        if(!agent.getToolkit().getToolNames().equals(names)) {
            agent.close();throw new IllegalStateException("智能体工具边界错误");
        }
        return agent;
    }
}

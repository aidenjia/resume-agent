package com.resumeagent.agent;

import io.agentscope.core.model.Model;
import io.agentscope.core.skill.repository.ClasspathSkillRepository;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.tool.MemorySearchTool;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

final class ResumeAgentFactory {

    static final String LOAD_SKILL = "load_skill_through_path";
    static final String WRITE_TODO = "todo_write";

    private static final List<String> ALLOWED_TOOLS =
            List.of(
                    LOAD_SKILL,
                    EvidenceTools.LIST_REQUIREMENTS,
                    EvidenceTools.READ_BLOCKS,
                    ConfirmedFactTools.NAME);

    private final Path workspace;
    private final boolean readOnlyMemory;
    private final boolean traceEnabled;

    ResumeAgentFactory(Path workspace, boolean readOnlyMemory, boolean traceEnabled) {
        this.workspace = workspace;
        this.readOnlyMemory = readOnlyMemory;
        this.traceEnabled = traceEnabled;
    }

    Runtime open(EvidenceTools tools, ConfirmedFactTools facts, Model model, boolean taskList)
            throws IOException {
        Files.createDirectories(workspace);
        var repository = new ClasspathSkillRepository("skills");
        try {
            var toolkit = new Toolkit();
            toolkit.registerTool(tools);
            if (facts.available()) toolkit.registerTool(facts);
            var agent =
                    HarnessAgent.builder()
                            .name("resume-agent-evidence-match")
                            .agentId("resume-agent-evidence-match")
                            .sysPrompt("分析本次岗位要求与简历，先读取岗位匹配 Skill，再根据工具返回的证据生成逐条结论。")
                            .model(model)
                            .toolkit(toolkit)
                            .workspace(workspace)
                            .skillRepository(repository)
                            .enableAgentTracingLog(traceEnabled)
                            .disableDefaultWorkspaceSkills()
                            .disableDynamicSkills()
                            .disableFilesystemTools()
                            .disableShellTool()
                            .disableWorkspaceContext()
                            .disableAtPathExpansion()
                            .disableMemoryTools()
                            .disableMemoryHooks()
                            .stateStore(new InMemoryAgentStateStore())
                            .disableTranscript()
                            .disableCompaction()
                            .disableToolResultEviction()
                            .disableSubagents()
                            .disableToolsConfig()
                            .enableTaskList(taskList)
                            .maxIters((taskList ? 8 : 6) + (readOnlyMemory ? 2 : 0))
                            .build();
            var runtimeToolkit = agent.getToolkit();
            for (String name : List.copyOf(runtimeToolkit.getToolNames())) {
                if (!ALLOWED_TOOLS.contains(name) && !(taskList && WRITE_TODO.equals(name))) {
                    runtimeToolkit.removeTool(name);
                }
            }
            if (readOnlyMemory) {
                // Avoid the blanket memory switch, which also installs save and session search.
                var managedWorkspace = agent.getWorkspaceManager();
                runtimeToolkit.registerTool(new MemorySearchTool(managedWorkspace));
                runtimeToolkit.registerTool(new ReadOnlyWorkspaceMemory(managedWorkspace));
            }
            return new Runtime(agent, repository);
        } catch (RuntimeException error) {
            repository.close();
            throw error;
        }
    }

    record Runtime(HarnessAgent agent, ClasspathSkillRepository repository)
            implements AutoCloseable {
        @Override
        public void close() {
            try {
                agent.close();
            } finally {
                repository.close();
            }
        }
    }
}

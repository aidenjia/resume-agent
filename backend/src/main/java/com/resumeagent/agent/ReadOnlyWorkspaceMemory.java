package com.resumeagent.agent;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.harness.agent.tool.MemoryGetTool;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.util.regex.Pattern;

/** Keeps native line reading scoped to memory notes rather than arbitrary workspace files. */
public final class ReadOnlyWorkspaceMemory {
    static final String SEARCH = "memory_search";
    static final String GET = "memory_get";
    private static final Pattern DAILY_NOTE =
            Pattern.compile("memory/[\\p{L}\\p{N}_-][\\p{L}\\p{N}_.-]*\\.md");
    private final MemoryGetTool reader;

    ReadOnlyWorkspaceMemory(WorkspaceManager workspace) {
        reader = new MemoryGetTool(workspace);
    }

    static boolean isReadTool(String name) {
        return SEARCH.equals(name) || GET.equals(name);
    }

    @Tool(
            name = GET,
            readOnly = true,
            description = "Read lines from a workspace memory note returned by memory_search.")
    public String read(
            RuntimeContext context,
            @ToolParam(
                            name = "path",
                            description = "MEMORY.md or a Markdown note directly in memory/")
                    String path,
            @ToolParam(name = "startLine", description = "First line, 1-based and inclusive")
                    int startLine,
            @ToolParam(name = "endLine", description = "Last line, inclusive") int endLine) {
        if (path == null || !("MEMORY.md".equals(path) || DAILY_NOTE.matcher(path).matches())) {
            return "Error: only workspace memory notes are readable";
        }
        if (startLine < 1 || endLine < startLine) return "Error: invalid memory line range";
        return reader.memoryGet(context, path, startLine, endLine);
    }
}

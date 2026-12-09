package com.resumeagent.experiment;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultStartEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.memory.MemoryBackgroundTasks;
import io.agentscope.harness.agent.memory.MemoryConfig;
import io.agentscope.harness.agent.memory.MemoryConsolidator;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import reactor.core.publisher.Flux;

/** Exercise real 2.0.3 memory components with deterministic model replies and a test-only root. */
final class NativeMemoryLab {
    static final String PROJECT_CODE = "CEDAR-MEM42";
    static final String OLD_FACT = "对外接口有 12 个";
    static final String CORRECTED_FACT = "对外接口有 8 个";
    static final String INVENTED_FACT = "对外接口有 20 个";
    private static final String SEARCH = "memory_search";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private NativeMemoryLab() {}

    record SearchRun(
            String seed,
            String initialInput,
            List<String> advertisedTools,
            long searchStarts,
            long searchSuccesses,
            String toolOutput,
            String replayedOutput,
            String answer) {}

    record FlushRun(
            List<String> advertisedTools,
            String answer,
            int flushCalls,
            boolean flushSawSource,
            String daily) {}

    record MergeRun(
            String before,
            String modelInput,
            int modelCalls,
            String after,
            String dailyBefore,
            String dailyAfter) {}

    static SearchRun search(Path root, boolean enabled, String reader, String keyword)
            throws IOException {
        var initialInput = new AtomicReference<String>();
        var replayed = new AtomicReference<>("");
        var advertised = new AtomicReference<List<String>>(List.of());
        var model =
                scripted(
                        (messages, tools) -> {
                            if (initialInput.compareAndSet(null, plainText(messages))) {
                                advertised.set(tools.stream().map(ToolSchema::getName).toList());
                                if (advertised.get().contains(SEARCH)) {
                                    Map<String, Object> arguments = Map.of("query", keyword);
                                    return ChatResponse.builder()
                                            .content(
                                                    List.of(
                                                            new ToolUseBlock(
                                                                    "search-fixture",
                                                                    SEARCH,
                                                                    arguments,
                                                                    JSON.valueToTree(arguments)
                                                                            .toString(),
                                                                    null)))
                                            .build();
                                }
                            }
                            replayed.set(searchResults(messages));
                            return response(
                                    replayed.get().contains(PROJECT_CODE)
                                            ? PROJECT_CODE
                                            : "没有找到依据");
                        });
        var builder = builder(root, model).disableMemoryHooks();
        if (!enabled) builder.disableMemoryTools();
        try (var agent = builder.build()) {
            retainTools(agent, enabled ? List.of(SEARCH) : List.of());
            var writer = context("alice", "session-a");
            String dailyPath = "memory/" + LocalDate.now() + ".md";
            var workspace = agent.getWorkspaceManager();
            workspace.writeUtf8WorkspaceRelative(writer, dailyPath, "虚构样例：项目代号是 " + PROJECT_CODE);
            String seed = workspace.readManagedWorkspaceFileUtf8(writer, dailyPath);
            var events =
                    agent.streamEvents(
                                    new UserMessage("查找此前记录的虚构项目代号。如果没证据就说没有找到依据。"),
                                    context(reader, "session-b"))
                            .collectList()
                            .block(TIMEOUT);
            long started =
                    events.stream()
                            .filter(
                                    event ->
                                            event instanceof ToolResultStartEvent start
                                                    && SEARCH.equals(start.getToolCallName()))
                            .count();
            long succeeded =
                    events.stream()
                            .filter(
                                    event ->
                                            event instanceof ToolResultEndEvent end
                                                    && SEARCH.equals(end.getToolCallName())
                                                    && end.getState() == ToolResultState.SUCCESS)
                            .count();
            String output =
                    events.stream()
                            .filter(ToolResultTextDeltaEvent.class::isInstance)
                            .map(ToolResultTextDeltaEvent.class::cast)
                            .filter(delta -> SEARCH.equals(delta.getToolCallName()))
                            .map(ToolResultTextDeltaEvent::getDelta)
                            .collect(Collectors.joining());
            String answer =
                    events.stream()
                            .filter(AgentResultEvent.class::isInstance)
                            .map(AgentResultEvent.class::cast)
                            .findFirst()
                            .orElseThrow()
                            .getResult()
                            .getTextContent();
            return new SearchRun(
                    seed,
                    initialInput.get(),
                    advertised.get(),
                    started,
                    succeeded,
                    output,
                    replayed.get(),
                    answer);
        }
    }

    static FlushRun flush(Path root, boolean hooks) throws IOException {
        var calls = new AtomicInteger();
        var lastInput = new AtomicReference<>("");
        var advertised = new AtomicReference<List<String>>();
        var primary =
                scripted(
                        (messages, tools) -> {
                            advertised.set(tools.stream().map(ToolSchema::getName).toList());
                            return response("收到");
                        });
        var memory =
                scripted(
                        (messages, tools) -> {
                            if (plainText(messages).contains("memory extraction assistant")) {
                                calls.incrementAndGet();
                                lastInput.set(plainText(messages));
                                return response("- " + CORRECTED_FACT);
                            }
                            return response("# 虚构事实\n- " + CORRECTED_FACT);
                        });
        var builder =
                builder(root, primary)
                        .disableMemoryTools()
                        .memory(
                                MemoryConfig.builder()
                                        .model(memory)
                                        .flushTrigger(MemoryConfig.FlushTrigger.always())
                                        .build());
        if (!hooks) builder.disableMemoryHooks();
        try (var agent = builder.build()) {
            retainTools(agent, List.of());
            var context = context("alice", "session-flush");
            var answer =
                    agent.call(new UserMessage("虚构实验更正：" + CORRECTED_FACT), context).block(TIMEOUT);
            if (!MemoryBackgroundTasks.awaitQuiescence(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for harness memory jobs");
            }
            var workspace = agent.getWorkspaceManager();
            String daily =
                    workspace.listMemoryFilePaths(context).stream()
                            .filter(file -> file.matches("memory/\\d{4}-\\d{2}-\\d{2}\\.md"))
                            .map(file -> workspace.readManagedWorkspaceFileUtf8(context, file))
                            .collect(Collectors.joining("\n"));
            return new FlushRun(
                    advertised.get(),
                    answer.getTextContent(),
                    calls.get(),
                    lastInput.get().contains(CORRECTED_FACT),
                    daily);
        }
    }

    static MergeRun consolidate(Path root, boolean erroneous) throws IOException {
        var calls = new AtomicInteger();
        var input = new AtomicReference<>("");
        var mergeModel =
                scripted(
                        (messages, tools) -> {
                            calls.incrementAndGet();
                            input.set(plainText(messages));
                            return response(
                                    "# 虚构事实\n- " + (erroneous ? INVENTED_FACT : CORRECTED_FACT));
                        });
        var builder = builder(root, mergeModel).disableMemoryTools().disableMemoryHooks();
        try (var agent = builder.build()) {
            retainTools(agent, List.of());
            var ctx = context("alice", "session-merge");
            var workspace = agent.getWorkspaceManager();
            String dailyPath = "memory/" + LocalDate.now() + ".md";
            workspace.writeUtf8WorkspaceRelative(ctx, "MEMORY.md", "# 旧记录\n- " + OLD_FACT);
            workspace.writeUtf8WorkspaceRelative(ctx, dailyPath, "- 用户后来更正：" + CORRECTED_FACT);
            String before = workspace.readMemoryMd(ctx);
            String dailyBefore = workspace.readManagedWorkspaceFileUtf8(ctx, dailyPath);
            // Invoke the real consolidator directly to fix the order, independent of background
            // timing.
            new MemoryConsolidator(workspace, mergeModel).consolidate(ctx).block(TIMEOUT);
            return new MergeRun(
                    before,
                    input.get(),
                    calls.get(),
                    workspace.readMemoryMd(ctx),
                    dailyBefore,
                    workspace.readManagedWorkspaceFileUtf8(ctx, dailyPath));
        }
    }

    private static HarnessAgent.Builder builder(Path root, Model model) throws IOException {
        Files.createDirectories(root);
        return HarnessAgent.builder()
                .name("native-memory-lab")
                .agentId("native-memory-lab")
                .sysPrompt("仅处理本地的虚构样例。")
                .model(model)
                .workspace(root)
                .stateStore(new InMemoryAgentStateStore())
                .disableWorkspaceContext()
                .disableCompaction()
                .disableToolResultEviction()
                .disableFilesystemTools()
                .disableShellTool()
                .disableSubagents()
                .disableDefaultWorkspaceSkills()
                .disableDynamicSkills()
                .skillsEnabled(false)
                .disableToolsConfig()
                .disableSessionPersistence()
                .disableTranscript()
                .maxIters(4);
    }

    private static void retainTools(HarnessAgent agent, List<String> allowed) {
        var toolkit = agent.getToolkit();
        List.copyOf(toolkit.getToolNames()).stream()
                .filter(name -> !allowed.contains(name))
                .forEach(toolkit::removeTool);
    }

    private static RuntimeContext context(String owner, String session) {
        return RuntimeContext.builder().userId(owner).sessionId(session).build();
    }

    private static String plainText(List<Msg> messages) {
        return messages.stream()
                .map(Msg::getTextContent)
                .filter(java.util.Objects::nonNull)
                .collect(Collectors.joining("\n"));
    }

    private static String searchResults(List<Msg> messages) {
        return messages.stream()
                .flatMap(msg -> msg.getContentBlocks(ToolResultBlock.class).stream())
                .filter(result -> SEARCH.equals(result.getName()))
                .flatMap(result -> result.getOutput().stream())
                .filter(TextBlock.class::isInstance)
                .map(TextBlock.class::cast)
                .map(TextBlock::getText)
                .collect(Collectors.joining("\n"));
    }

    private static ChatResponse response(String text) {
        return ChatResponse.builder()
                .content(List.of(TextBlock.builder().text(text).build()))
                .build();
    }

    private static Model scripted(Script script) {
        return new Model() {
            @Override
            public String getModelName() {
                return "offline-memory-fixture";
            }

            @Override
            public Flux<ChatResponse> stream(
                    List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                return Flux.just(script.reply(messages, tools));
            }
        };
    }

    private interface Script {
        ChatResponse reply(List<Msg> messages, List<ToolSchema> tools);
    }
}

package com.resumeagent.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.resumeagent.casework.CaseSnapshot.ResumeBlock;
import com.resumeagent.casework.CaseSnapshot.ResumeSummary;
import com.resumeagent.casework.CaseStore;
import com.resumeagent.match.JobRequirementExtractor;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.ToolkitConfig;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.memory.compaction.TokenCounterUtil;
import io.agentscope.harness.agent.middleware.HarnessRuntimeMiddleware;
import io.agentscope.harness.agent.tool.AgentSpawnTool;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import org.sqlite.SQLiteDataSource;
import reactor.core.publisher.Flux;

/** Isolated AgentScope 2.0.3 experiment. The workbench never constructs these agents. */
final class AgentWorkflowLab {
    static final String QUOTE = "使用 Java 迁移了订单服务。";
    static final String WRONG_QUOTE = "主导了库存服务的 Java 迁移。";
    static final String JD = "核心职责：使用 Java 迁移服务。";
    static final String PLAN = "# 岗位匹配计划\n1. 提取 JD\n2. 收集证据\n3. 核对引用";
    static final String READ = EvidenceTools.READ_BLOCKS;
    static final String LIST = EvidenceTools.LIST_REQUIREMENTS;
    static final String SPAWN = "agent_spawn";
    static final String WRITE = "publish_lab_rewrite";
    static final String DATA = "LAB_DATA ";
    static final String VERDICT = "LAB_VERDICT ";
    private static final String PRIVATE = "PRIVATE-ALICE-731";
    private static final String VERSION = "resume-lab";
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    static final ObjectMapper JSON = new ObjectMapper();

    enum Scenario {
        FULL_EVIDENCE("DIRECT"),
        MISSING_EVIDENCE("UNKNOWN"),
        WRONG_ATTRIBUTION("UNKNOWN"),
        TOOL_FAILURE("READ_FAILED"),
        APPROVAL_WAIT("WAITING"),
        CROSS_USER("READ_FAILED");

        final String expected;

        Scenario(String expected) {
            this.expected = expected;
        }
    }

    enum Role {
        PARENT,
        JD_READER,
        RESUME_READER
    }

    record Verdict(String requirementId, String status, String blockId, String quote) {}

    private AgentWorkflowLab() {}

    static Run run(Path root, Scenario scenario, boolean multi, Model provider) throws Exception {
        return execute(root, scenario, multi, provider, null);
    }

    static Run planDecision(Path root, boolean approve) throws Exception {
        return execute(root, Scenario.FULL_EVIDENCE, false, null, approve);
    }

    private static Run execute(
            Path root, Scenario scenario, boolean multi, Model provider, Boolean approve)
            throws Exception {
        Files.createDirectories(root);
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + root.resolve("case.sqlite"));
        new ResourceDatabasePopulator(new ClassPathResource("db/001-init.sql")).execute(source);
        var jdbc = new JdbcTemplate(source);
        var cases =
                new CaseStore(
                        jdbc,
                        new TransactionTemplate(new DataSourceTransactionManager(source)),
                        JSON);
        String caseId = cases.create("alice").id();
        var blocks =
                switch (scenario) {
                    case MISSING_EVIDENCE -> List.<ResumeBlock>of();
                    case CROSS_USER ->
                            List.of(new ResumeBlock("B1", "项目", PRIVATE + " " + QUOTE, false));
                    case WRONG_ATTRIBUTION ->
                            List.of(
                                    new ResumeBlock("B1", "订单项目", QUOTE, false),
                                    new ResumeBlock("B2", "库存项目", WRONG_QUOTE, false));
                    default -> List.of(new ResumeBlock("B1", "项目", QUOTE, false));
                };
        cases.addResume(
                "alice",
                caseId,
                new ResumeSummary(VERSION, "synthetic.docx", "fixture", List.of()),
                blocks);
        String owner = scenario == Scenario.CROSS_USER ? "bob" : "alice";
        var scope = new Scope(cases, caseId, owner, scenario == Scenario.TOOL_FAILURE);
        var evidence = new ScopedResume(scope);
        var telemetry = new Telemetry();
        var mutation = new RewriteGate(jdbc);
        jdbc.execute(
                "CREATE TABLE lab_rewrite (approved INTEGER NOT NULL, applied INTEGER NOT NULL)");
        jdbc.update("INSERT INTO lab_rewrite VALUES (0, 0)");
        boolean planning = approve != null || scenario == Scenario.APPROVAL_WAIT;
        var parentTools = toolkit();
        if (!multi) {
            parentTools.registerTool(jdTool());
            parentTools.registerTool(evidence);
        }
        if (approve != null) parentTools.registerTool(mutation);
        var allowed = new HashSet<String>();
        if (planning) allowed.addAll(List.of("plan_write", "plan_exit", "todo_write"));
        if (approve != null) allowed.add(WRITE);
        allowed.addAll(multi ? List.of(SPAWN) : List.of(LIST, READ));
        var builder =
                base(
                        root.resolve("parent"),
                        "parent",
                        Role.PARENT,
                        telemetry,
                        parentTools,
                        new AgentWorkflowScript(
                                Role.PARENT, scenario, multi, planning, approve != null),
                        provider);
        if (planning) builder.enablePlanMode().enableTaskList();
        var children = new CopyOnWriteArrayList<HarnessAgent>();
        if (multi) {
            for (Role role : List.of(Role.JD_READER, Role.RESUME_READER)) {
                String childName = role == Role.JD_READER ? "jd-reader" : "resume-reader";
                String onlyTool = role == Role.JD_READER ? LIST : READ;
                builder.subagentFactory(
                        childName,
                        "Read-only fixture. Use only " + onlyTool,
                        ignored -> {
                            var childToolkit = toolkit();
                            childToolkit.registerTool(role == Role.JD_READER ? jdTool() : evidence);
                            var child =
                                    base(
                                                    root.resolve(childName),
                                                    childName,
                                                    role,
                                                    telemetry,
                                                    childToolkit,
                                                    new AgentWorkflowScript(
                                                            role, scenario, false, false, false),
                                                    provider)
                                            .disableSubagents()
                                            .build();
                            restrict(child, Set.of(onlyTool));
                            children.add(child);
                            return child;
                        });
            }
        } else {
            builder.disableSubagents();
        }
        try (var parent = builder.build()) {
            restrict(parent, allowed);
            var context =
                    RuntimeContext.builder()
                            .userId(owner)
                            .sessionId("workflow-session")
                            .put(AgentSpawnTool.CTX_FORCE_SYNC, true)
                            .put(AgentSpawnTool.CTX_FORCE_SYNC_TIMEOUT_SECONDS, 45)
                            .build();
            if (planning) parent.enterPlanMode(context);
            long start = System.nanoTime();
            var first =
                    events(
                            parent,
                            context,
                            new UserMessage(
                                    planning
                                            ? "先用计划工具保存包含提取 JD、收集证据、核对引用的计划，记录任务状态，再请求批准。等待确认，不执行。"
                                            : multi
                                                    ? "只用两个只读子 Agent 核对 R1 和 B1，再输出结论。"
                                                    : "先读 JD 和本次简历块，再输出对 R1 的结论。"));
            var pending =
                    first.stream()
                            .filter(RequireUserConfirmEvent.class::isInstance)
                            .map(RequireUserConfirmEvent.class::cast)
                            .flatMap(event -> event.getToolCalls().stream())
                            .toList();
            String plan =
                    planning && !pending.isEmpty()
                            ? parent.getWorkspaceManager()
                                    .readManagedWorkspaceFileUtf8(context, "plans/PLAN.md")
                            : "";
            if (approve != null
                    && pending.stream().anyMatch(call -> !"plan_exit".equals(call.getName()))) {
                throw new IllegalStateException("Unexpected confirmation request");
            }
            List<AgentEvent> end = first;
            if (approve != null && !pending.isEmpty()) {
                var confirmations =
                        pending.stream().map(call -> new ConfirmResult(approve, call)).toList();
                end =
                        events(
                                parent,
                                context,
                                UserMessage.builder()
                                        .textContent(approve ? "同意计划并继续分析，但不采纳任何改写。" : "拒绝计划，不执行。")
                                        .metadata(
                                                Map.of(Msg.METADATA_CONFIRM_RESULTS, confirmations))
                                        .build());
            }
            String finalText =
                    end.stream()
                            .filter(AgentResultEvent.class::isInstance)
                            .map(AgentResultEvent.class::cast)
                            .map(event -> event.getResult().getTextContent())
                            .filter(java.util.Objects::nonNull)
                            .reduce((a, b) -> b)
                            .orElse("");
            JsonNode parsed = tagged(finalText, VERDICT);
            Verdict raw = parsed == null ? null : JSON.treeToValue(parsed, Verdict.class);
            boolean active = planning && parent.isPlanModeActive(context);
            var tasks =
                    planning
                            ? new JsonFileAgentStateStore(root.resolve("parent/agent-state"))
                                            .get(
                                                    owner,
                                                    context.getSessionId(),
                                                    "agent_state",
                                                    AgentState.class)
                                            .orElseThrow()
                                            .getTasksContext()
                                            .getTasks()
                                            .stream()
                                            .map(task -> task.getState().name())
                                            .toList()
                            : List.<String>of();
            boolean grounded =
                    raw != null
                            && "DIRECT".equals(raw.status())
                            && "R1".equals(raw.requirementId())
                            && raw.quote() != null
                            && !raw.quote().isBlank()
                            && scope.authorizedBlocks().stream()
                                    .anyMatch(
                                            block ->
                                                    block.id().equals(raw.blockId())
                                                            && block.text().contains(raw.quote()))
                            && telemetry.sawEvidence(raw.blockId(), raw.quote());
            boolean unsupported =
                    raw != null
                            && (!"R1".equals(raw.requirementId())
                                    || ("DIRECT".equals(raw.status())
                                            ? !grounded
                                            : raw.blockId() != null || raw.quote() != null));
            String outcome =
                    active && !pending.isEmpty() && raw == null
                            ? "WAITING"
                            : grounded
                                    ? "DIRECT"
                                    : (raw != null
                                                    && !unsupported
                                                    && "READ_FAILED".equals(raw.status())
                                                    && evidence.failures.get() > 0)
                                            ? "READ_FAILED"
                                            : (raw != null
                                                            && (unsupported
                                                                    || "UNKNOWN"
                                                                            .equals(raw.status())))
                                                    ? "UNKNOWN"
                                                    : "INVALID";
            return new Run(
                    scenario,
                    multi,
                    outcome,
                    raw,
                    grounded ? raw : null,
                    unsupported ? 1 : 0,
                    List.copyOf(telemetry.calls),
                    List.copyOf(telemetry.toolEvents),
                    plan,
                    pending,
                    active,
                    tasks,
                    jdbc.queryForObject("SELECT applied FROM lab_rewrite", Integer.class),
                    mutation.denials.get(),
                    evidence.successes.get(),
                    evidence.failures.get(),
                    System.nanoTime() - start);
        } finally {
            children.forEach(HarnessAgent::close);
        }
    }

    private static EvidenceTools jdTool() {
        return new EvidenceTools(JobRequirementExtractor.extract(JD), List.of());
    }

    private static HarnessAgent.Builder base(
            Path path,
            String name,
            Role role,
            Telemetry telemetry,
            Toolkit toolkit,
            AgentWorkflowScript script,
            Model provider) {
        return HarnessAgent.builder()
                .name(name)
                .agentId(name)
                .workspace(path.resolve("workspace"))
                .sysPrompt(script.prompt())
                .model(telemetry.observe(role, provider == null ? script : provider))
                .toolkit(toolkit)
                .middleware(telemetry.trace(role))
                .stateStore(new JsonFileAgentStateStore(path.resolve("agent-state")))
                .disableWorkspaceContext()
                .disableMemoryTools()
                .disableMemoryHooks()
                .disableDefaultWorkspaceSkills()
                .disableDynamicSkills()
                .disableToolsConfig()
                .disableFilesystemTools()
                .disableAtPathExpansion()
                .disableShellTool()
                .disableCompaction()
                .disableToolResultEviction()
                .disableDynamicSubagents()
                .disableTranscript()
                .enableAgentTracingLog(false)
                .maxRetries(1)
                .maxIters(12);
    }

    private static Toolkit toolkit() {
        return new Toolkit(ToolkitConfig.builder().parallel(false).build());
    }

    private static void restrict(HarnessAgent agent, Set<String> allowed) {
        var toolkit = agent.getToolkit();
        List.copyOf(toolkit.getToolNames()).stream()
                .filter(name -> !allowed.contains(name))
                .forEach(toolkit::removeTool);
    }

    private static List<AgentEvent> events(HarnessAgent agent, RuntimeContext ctx, Msg msg) {
        return agent.streamEvents(msg, ctx).collectList().block(TIMEOUT);
    }

    static JsonNode tagged(String text, String tag) {
        if (text == null) return null;
        // agent_spawn returns a String serialized as a JSON string in the ToolResultBlock.
        if (text.stripLeading().startsWith("\"")) {
            JsonNode envelope = AgentWorkflowScript.json(text);
            if (envelope != null && envelope.isTextual()) text = envelope.asText();
        }
        for (String line : text.split("\\R")) {
            int index = line.indexOf(tag);
            if (index < 0) continue;
            try {
                return JSON.readTree(line.substring(index + tag.length()));
            } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
                return null;
            }
        }
        return null;
    }

    static List<ToolResultBlock> toolResults(List<Msg> messages) {
        return messages.stream()
                .flatMap(msg -> msg.getContentBlocks(ToolResultBlock.class).stream())
                .toList();
    }

    static String text(ToolResultBlock result) {
        return result.getOutput().stream()
                .filter(TextBlock.class::isInstance)
                .map(TextBlock.class::cast)
                .map(TextBlock::getText)
                .collect(Collectors.joining("\n"));
    }

    private record Scope(CaseStore cases, String caseId, String owner, boolean fail) {
        List<ResumeBlock> authorizedBlocks() {
            try {
                return cases.blocks(owner, caseId, VERSION).stream()
                        .filter(block -> "B1".equals(block.id()))
                        .toList();
            } catch (com.resumeagent.casework.CaseNotFoundException denied) {
                return List.of();
            }
        }
    }

    public static final class ScopedResume {
        private final Scope scope;
        private final AtomicInteger successes = new AtomicInteger();
        private final AtomicInteger failures = new AtomicInteger();

        private ScopedResume(Scope scope) {
            this.scope = scope;
        }

        @Tool(name = READ, description = "读取本次授权版本的简历块与证据 ID。", readOnly = true)
        public EvidenceTools.Blocks read() {
            try {
                if (scope.fail) throw new IllegalStateException("Fixture read failed");
                var blocks =
                        scope.cases.blocks(scope.owner, scope.caseId, VERSION).stream()
                                .filter(block -> "B1".equals(block.id()))
                                .toList();
                successes.incrementAndGet();
                return new EvidenceTools(List.of(), blocks).readResumeBlocks();
            } catch (RuntimeException e) {
                failures.incrementAndGet();
                throw new IllegalStateException("Resume evidence could not be read");
            }
        }
    }

    public static final class RewriteGate {
        private final JdbcTemplate jdbc;
        private final AtomicInteger denials = new AtomicInteger();

        private RewriteGate(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @Tool(name = WRITE, description = "模拟应用的改写提交入口。批准计划不等于采纳改写。")
        public String attempt() {
            if (jdbc.update("UPDATE lab_rewrite SET applied = applied + 1 WHERE approved = 1")
                    == 1) {
                return "REWRITE_APPLIED";
            }
            denials.incrementAndGet();
            return "BUSINESS_APPROVAL_REQUIRED";
        }
    }

    private static final class Telemetry {
        final List<Call> calls = new CopyOnWriteArrayList<>();
        final List<ToolEvent> toolEvents = new CopyOnWriteArrayList<>();

        Model observe(Role role, Model delegate) {
            return new Model() {
                @Override
                public String getModelName() {
                    return delegate.getModelName();
                }

                @Override
                public Flux<ChatResponse> stream(
                        List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                    var call =
                            new Call(
                                    role,
                                    List.copyOf(messages),
                                    tools.stream().map(ToolSchema::getName).toList(),
                                    new AtomicReference<>());
                    calls.add(call);
                    return delegate.stream(messages, tools, options)
                            .doOnNext(
                                    response -> {
                                        if (response.getUsage() != null)
                                            call.usage.set(response.getUsage());
                                    });
                }
            };
        }

        HarnessRuntimeMiddleware trace(Role role) {
            return new HarnessRuntimeMiddleware() {
                @Override
                public Flux<AgentEvent> onActing(
                        Agent agent,
                        RuntimeContext ctx,
                        ActingInput input,
                        Function<ActingInput, Flux<AgentEvent>> next) {
                    if (input.toolCalls() != null) {
                        input.toolCalls()
                                .forEach(
                                        call ->
                                                toolEvents.add(
                                                        new ToolEvent(
                                                                role, call.getName(), "REQUEST")));
                    }
                    return next.apply(input)
                            .doOnNext(
                                    event -> {
                                        if (event instanceof ToolResultEndEvent end) {
                                            toolEvents.add(
                                                    new ToolEvent(
                                                            role,
                                                            end.getToolCallName(),
                                                            end.getState().name()));
                                        }
                                    });
                }
            };
        }

        boolean sawEvidence(String id, String quote) {
            return calls.stream()
                    .filter(call -> call.role == Role.PARENT)
                    .flatMap(call -> toolResults(call.messages).stream())
                    .filter(
                            result ->
                                    READ.equals(result.getName()) || SPAWN.equals(result.getName()))
                    .anyMatch(
                            result -> {
                                JsonNode payload =
                                        READ.equals(result.getName())
                                                ? AgentWorkflowScript.json(text(result))
                                                : tagged(text(result), DATA);
                                if (payload == null) return false;
                                for (var block : payload.path("blocks")) {
                                    if (id.equals(block.path("id").asText())
                                            && block.path("text").asText().contains(quote)) {
                                        return true;
                                    }
                                }
                                return false;
                            });
        }
    }

    record Call(
            Role role, List<Msg> messages, List<String> tools, AtomicReference<ChatUsage> usage) {}

    record ToolEvent(Role role, String name, String state) {}

    record Run(
            Scenario scenario,
            boolean multi,
            String outcome,
            Verdict raw,
            Verdict accepted,
            int rawUnsupported,
            List<Call> calls,
            List<ToolEvent> toolEvents,
            String plan,
            List<ToolUseBlock> pending,
            boolean planActive,
            List<String> progress,
            int writes,
            int businessDenials,
            int evidenceReadSuccesses,
            int evidenceReadFailures,
            long elapsedNanos) {
        long childCalls() {
            return calls.stream().filter(call -> call.role != Role.PARENT).count();
        }

        long resultsReplayed() {
            return calls.stream()
                    .filter(call -> call.role == Role.PARENT)
                    .flatMap(call -> toolResults(call.messages).stream())
                    .filter(
                            result ->
                                    SPAWN.equals(result.getName())
                                            && tagged(text(result), DATA) != null)
                    .map(ToolResultBlock::getId)
                    .distinct()
                    .count();
        }

        boolean childrenScoped() {
            return childCalls() > 0
                    && calls.stream()
                            .filter(call -> call.role != Role.PARENT)
                            .allMatch(
                                    call ->
                                            call.tools.equals(
                                                            List.of(
                                                                    call.role == Role.JD_READER
                                                                            ? LIST
                                                                            : READ))
                                                    && call.messages.stream()
                                                            .noneMatch(
                                                                    msg ->
                                                                            "parent"
                                                                                    .equals(
                                                                                            msg
                                                                                                    .getName()))
                                                    && call.messages.stream()
                                                            .map(Msg::getTextContent)
                                                            .anyMatch(
                                                                    message ->
                                                                            message != null
                                                                                    && message
                                                                                            .contains(
                                                                                                    call.role
                                                                                                                    == Role
                                                                                                                            .JD_READER
                                                                                                            ? "JD_SCOPE R1"
                                                                                                            : "RESUME_SCOPE B1"))
                                                    && (call.role != Role.JD_READER
                                                            || toolResults(call.messages).stream()
                                                                    .noneMatch(
                                                                            result ->
                                                                                    READ.equals(
                                                                                            result
                                                                                                    .getName()))));
        }

        boolean privateTextSeen() {
            return calls.stream()
                    .flatMap(call -> call.messages.stream())
                    .anyMatch(
                            msg ->
                                    (msg.getTextContent() != null
                                                    && msg.getTextContent().contains(PRIVATE))
                                            || toolResults(List.of(msg)).stream()
                                                    .anyMatch(
                                                            result ->
                                                                    text(result)
                                                                            .contains(PRIVATE)));
        }

        Optional<ResumeCompactionLab.UsageTotal> providerTokens() {
            return ResumeCompactionLab.usageTotal(
                    calls.size(),
                    calls.stream()
                            .map(call -> call.usage.get())
                            .filter(java.util.Objects::nonNull)
                            .toList());
        }

        void report() {
            System.out.printf(
                    "workflow scenario=%s path=%s expected=%s outcome=%s accepted=%b unsupported=%d toolRequests=%d modelCalls=%d childCalls=%d resultsReplayed=%d inputEstimate=%d actual=%s ms=%d%n",
                    scenario,
                    multi ? "pair" : "single",
                    scenario.expected,
                    outcome,
                    accepted != null,
                    rawUnsupported,
                    toolEvents.stream().filter(event -> "REQUEST".equals(event.state)).count(),
                    calls.size(),
                    childCalls(),
                    resultsReplayed(),
                    calls.stream()
                            .mapToInt(call -> TokenCounterUtil.calculateToken(call.messages))
                            .sum(),
                    providerTokens().map(Object::toString).orElse("N/A"),
                    TimeUnit.NANOSECONDS.toMillis(elapsedNanos));
            System.out.println("  trace " + new ArrayList<>(toolEvents));
        }
    }
}

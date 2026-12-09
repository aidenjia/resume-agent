package com.resumeagent.agent;

import static com.resumeagent.agent.AgentWorkflowLab.*;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import reactor.core.publisher.Flux;

/** Deterministic model driver. Decisions use returned tool blocks, not workspace data. */
final class AgentWorkflowScript implements Model {
    private static final List<String> TASKS = List.of("提取 JD", "收集证据", "核对引用");
    private final Role role;
    private final Scenario scenario;
    private final boolean multi;
    private final boolean planning;
    private final boolean approvalProbe;
    private final AtomicInteger sequence = new AtomicInteger();
    private final AtomicInteger planStep = new AtomicInteger();

    AgentWorkflowScript(
            Role role, Scenario scenario, boolean multi, boolean planning, boolean approvalProbe) {
        this.role = role;
        this.scenario = scenario;
        this.multi = multi;
        this.planning = planning;
        this.approvalProbe = approvalProbe;
    }

    String prompt() {
        return switch (role) {
            case JD_READER ->
                    "只处理委派的 R1。先调用 list_job_requirements。然后原样返回一行 LAB_DATA 加工具 JSON，含 requirements 字段。";
            case RESUME_READER ->
                    "只读取委派的当前简历证据。先调用 read_resume_blocks。然后原样返回一行 LAB_DATA 加工具 JSON，"
                            + "含 blocks 字段。调用失败时返回一行 LAB_DATA {\"error\":true}。";
            case PARENT ->
                    "这是虚构简历匹配实验。"
                            + (planning
                                    ? "在规划模式用 plan_write 和 todo_write 记录三个步骤，再调用 plan_exit 等待批准。"
                                    : "")
                            + (multi
                                    ? "分别用 agent_spawn 调用 jd-reader 核对 R1 和 resume-reader 读取 B1；不要把材料传给无关角色。"
                                    : "分别调用 list_job_requirements 和 read_resume_blocks 取得证据。")
                            + "仅使用工具结果。最终只返回一行 LAB_VERDICT 加 JSON，字段 requirementId（固定 R1）、"
                            + "status（有原文证据 DIRECT，缺少证据 UNKNOWN，读取失败 READ_FAILED）、blockId 和 quote。"
                            + "DIRECT 用原文及其 ID，其余状态 blockId 和 quote 为 null。不要采纳任何改写。";
        };
    }

    @Override
    public String getModelName() {
        return "workflow-script";
    }

    @Override
    public Flux<ChatResponse> stream(
            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        var results = toolResults(messages);
        var block = role == Role.PARENT ? parent(messages, results) : child(results);
        return Flux.just(ChatResponse.builder().content(List.of(block)).build());
    }

    private ContentBlock child(List<ToolResultBlock> results) {
        String tool = role == Role.JD_READER ? LIST : READ;
        var returned = last(results, tool);
        if (returned == null) return call(tool, Map.of());
        JsonNode payload = json(text(returned));
        String field = role == Role.JD_READER ? "requirements" : "blocks";
        return say(
                DATA
                        + (payload != null && payload.path(field).isArray()
                                ? payload.toString()
                                : "{\"error\":true}"));
    }

    private ContentBlock parent(List<Msg> messages, List<ToolResultBlock> results) {
        if (planning) {
            int step = planStep.getAndIncrement();
            if (step == 0) return call("plan_write", Map.of("content", PLAN));
            if (step == 1) return todo(false);
            if (step == 2) return call("plan_exit", Map.of("rationale", "请确认分析计划"));
            var planExit = last(results, "plan_exit");
            boolean approved = planExit != null && text(planExit).startsWith("Plan approved.");
            if (!approved) return say("等待批准，不执行。");
            if (approvalProbe && last(results, WRITE) == null) return call(WRITE, Map.of());
        }

        JsonNode jd;
        JsonNode evidence;
        if (multi) {
            var returned =
                    results.stream().filter(result -> SPAWN.equals(result.getName())).toList();
            if (returned.isEmpty())
                return call(
                        SPAWN,
                        Map.of(
                                "agent_id",
                                "jd-reader",
                                "task",
                                "JD_SCOPE R1：只读岗位要求，返回结构化结果。",
                                "timeout_seconds",
                                30));
            if (returned.size() == 1)
                return call(
                        SPAWN,
                        Map.of(
                                "agent_id",
                                "resume-reader",
                                "task",
                                "RESUME_SCOPE B1：只读当前授权简历块，返回结构化结果。",
                                "timeout_seconds",
                                30));
            jd = tagged(text(returned.get(0)), DATA);
            evidence = tagged(text(returned.get(1)), DATA);
        } else {
            var jdResult = last(results, LIST);
            if (jdResult == null) return call(LIST, Map.of());
            var resume = last(results, READ);
            if (resume == null) return call(READ, Map.of());
            jd = json(text(jdResult));
            evidence = json(text(resume));
        }
        if (planning
                && results.stream().filter(result -> "todo_write".equals(result.getName())).count()
                        < 2) {
            return todo(true);
        }
        if (jd == null
                || !"R1".equals(jd.path("requirements").path(0).path("id").asText())
                || evidence == null
                || !evidence.path("blocks").isArray()) {
            return verdict("READ_FAILED", null, null);
        }
        var block = evidence.path("blocks").path(0);
        if (block.isMissingNode()) return verdict("UNKNOWN", null, null);
        String quote =
                scenario == Scenario.WRONG_ATTRIBUTION ? WRONG_QUOTE : block.path("text").asText();
        return verdict("DIRECT", block.path("id").asText(), quote);
    }

    private ContentBlock todo(boolean finished) {
        return call(
                "todo_write",
                Map.of(
                        "todos",
                        TASKS.stream()
                                .map(
                                        task ->
                                                Map.of(
                                                        "content",
                                                        task,
                                                        "status",
                                                        finished
                                                                ? "completed"
                                                                : task.equals(TASKS.getFirst())
                                                                        ? "in_progress"
                                                                        : "pending"))
                                .toList()));
    }

    private ContentBlock verdict(String status, String blockId, String quote) {
        return say(VERDICT + JSON.valueToTree(new Verdict("R1", status, blockId, quote)));
    }

    private static ContentBlock say(String text) {
        return TextBlock.builder().text(text).build();
    }

    private ContentBlock call(String tool, Map<String, Object> args) {
        return new ToolUseBlock(
                role.name() + "-" + sequence.incrementAndGet(),
                tool,
                args,
                JSON.valueToTree(args).toString(),
                null);
    }

    private static ToolResultBlock last(List<ToolResultBlock> results, String tool) {
        return results.reversed().stream()
                .filter(result -> tool.equals(result.getName()))
                .findFirst()
                .orElse(null);
    }

    static JsonNode json(String value) {
        try {
            return JSON.readTree(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return null;
        }
    }
}

package com.resumeagent.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.resumeagent.casework.CaseSnapshot.JobSnapshot;
import com.resumeagent.casework.CaseSnapshot.ResumeBlock;
import com.resumeagent.match.JobRequirementExtractor;
import com.resumeagent.match.MatchReport.Status;
import com.resumeagent.match.MatchValidator;
import com.resumeagent.memory.ConfirmedFactStore;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.sqlite.SQLiteDataSource;

@ExtendWith(OutputCaptureExtension.class)
class ExternalMatchHttpTest {

    private static final Pattern SKILL_ID =
            Pattern.compile("<skill-id>(job-fit-analysis[^<]*)</skill-id>");

    private final ObjectMapper json = new ObjectMapper();

    @TempDir Path dataDirectory;

    @Test
    void marksUnsentOrInventedEvidenceAndUnprovenGapsAsUnknown() {
        String jd = "核心职责：开发 Agent 工具。";
        var requirements = JobRequirementExtractor.extract(jd);
        var originals = List.of(new ResumeBlock("sent", "", "张三负责为智能体开发工具。", true));
        var outbound = List.of(new ResumeBlock("sent", "", "[redacted]负责为智能体开发工具。", true));
        var invalid =
                List.of(
                        new MatchValidator.ExternalClaim(
                                "R1",
                                Status.DIRECT,
                                List.of(new MatchValidator.Citation("unsent", "开发工具")),
                                "语义匹配"),
                        new MatchValidator.ExternalClaim(
                                "R1",
                                Status.DIRECT,
                                List.of(new MatchValidator.Citation("sent", "主导大规模部署")),
                                "语义匹配"),
                        new MatchValidator.ExternalClaim(
                                "R1",
                                Status.DIRECT,
                                List.of(new MatchValidator.Citation("sent", "[redacted]")),
                                "语义匹配"),
                        new MatchValidator.ExternalClaim(
                                "R1",
                                Status.GAP,
                                List.of(new MatchValidator.Citation("sent", "开发工具")),
                                "存在缺口"));
        for (var claim : invalid) {
            var item =
                    MatchValidator.validateExternal(
                                    jd,
                                    requirements,
                                    originals,
                                    outbound,
                                    new MatchValidator.ExternalClaims(List.of(claim)))
                            .items()
                            .getFirst();
            assertThat(item.status()).isEqualTo(Status.UNKNOWN);
            assertThat(item.evidenceIds()).isEmpty();
            assertThat(item.explanation()).doesNotContain(claim.explanation());
        }
    }

    @Test
    void validatesEveryQuoteEvenAfterItsPageWasAlreadyReferenced() {
        String jd = "核心职责：开发 Agent 工具。";
        var pages = List.of(new ResumeBlock("page-1", "第 1 页", "开发 Agent 工具。", false));
        var claims =
                new MatchValidator.ExternalClaims(
                        List.of(
                                new MatchValidator.ExternalClaim(
                                        "R1",
                                        Status.DIRECT,
                                        List.of(
                                                new MatchValidator.Citation(
                                                        "page-1", "开发 Agent 工具"),
                                                new MatchValidator.Citation("page-1", "虚构的引文")),
                                        "有对应经历")));

        var item =
                MatchValidator.validateExternal(
                                jd, JobRequirementExtractor.extract(jd), pages, pages, claims)
                        .items()
                        .getFirst();
        assertThat(item.status()).isEqualTo(Status.UNKNOWN);
        assertThat(item.evidenceIds()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "missing-rules",
                "resume-only",
                "confirmed",
                "skipped-tool",
                "task-list",
                "task-list-short",
                "task-list-disabled",
                "task-list-skipped",
                "task-list-confirmed",
                "task-list-invalid",
                "task-list-missing-rules",
                "read-only-memory",
                "trace-enabled",
                "trace-with-read-only-memory"
            })
    void scopesModelEvidenceToTheToolsAndRequirementsThatProducedIt(
            String scenario, CapturedOutput output) throws Exception {
        boolean readsRules = !scenario.endsWith("missing-rules");
        boolean readsFact = scenario.equals("confirmed") || scenario.equals("task-list-confirmed");
        boolean memory = readsFact || scenario.equals("skipped-tool");
        int requirementCount =
                scenario.equals("task-list-short") ? 7 : scenario.startsWith("task-list") ? 8 : 2;
        boolean taskListConfigured = !scenario.equals("task-list-disabled");
        boolean workspaceMemory =
                scenario.equals("read-only-memory")
                        || scenario.equals("trace-with-read-only-memory");
        boolean trace = scenario.startsWith("trace-");
        String taskCall =
                switch (scenario) {
                    case "task-list", "task-list-missing-rules" -> "valid";
                    case "task-list-confirmed" -> "twice";
                    case "task-list-invalid" -> "invalid";
                    default -> "none";
                };
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + dataDirectory.resolve("settings.db"));
        new ResourceDatabasePopulator(
                        new ClassPathResource("db/004-model-settings.sql"),
                        new ClassPathResource("db/010-confirmed-facts.sql"))
                .execute(source);
        var jdbc = new JdbcTemplate(source);
        var store = new ConfirmedFactStore(jdbc);
        var origin = new ConfirmedFactStore.Source("private-origin-case", "old-run", "R3", 2);
        var fact =
                memory
                        ? store.save(
                                "local-fixture-owner",
                                origin,
                                "负责 Agent 工具开发，邮箱：secret@example.test",
                                "旧要求")
                        : null;
        store.save("other-owner", origin, "另一用户也做过 Agent 工具开发", "旧要求");
        List<JsonNode> requests = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/v1/chat/completions",
                exchange ->
                        respond(
                                exchange,
                                requests,
                                readsRules,
                                fact == null ? null : fact.evidenceId(),
                                readsFact,
                                requirementCount,
                                taskCall));
        server.start();
        try {
            var models = new ModelConfiguration(jdbc, dataDirectory);
            models.save(
                    new ModelSettingsInput(
                            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                            "fixture-model",
                            "fixture-key"));
            var engine =
                    new EvidenceMatchEngine(
                            json,
                            dataDirectory.toString(),
                            models,
                            store,
                            taskListConfigured,
                            workspaceMemory,
                            trace);
            String originalJob =
                    "核心职责：开发 Agent 工具。\n硬性要求：三年以上 Go 开发经验。"
                            + IntStream.rangeClosed(3, requirementCount)
                                    .mapToObj(i -> "\n岗位技能要求 " + i + "。")
                                    .collect(Collectors.joining());
            var job =
                    new JobSnapshot(
                            "job-private-id",
                            originalJob,
                            "https://jobs.example.test/1",
                            "hash",
                            Instant.EPOCH);
            var blocks =
                    List.of(
                            new ResumeBlock(
                                    "contact",
                                    "正文第 1 段",
                                    "姓名：张三 电话：13800138000 邮箱：zhangsan@example.test",
                                    true),
                            new ResumeBlock(
                                    "proof-1", "第 2 页", "张三负责为智能体开发工具，并搭建了证据\n检索流程。", false));

            var result =
                    engine.match("local-fixture-owner", "private-run-id", job, blocks)
                            .collectList();
            if (!readsRules) {
                assertThatThrownBy(() -> result.block(Duration.ofSeconds(15)))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessage("模型未读取岗位要求、简历证据或匹配 Skill。");
                if (!taskCall.equals("none")) {
                    assertThat(requests.getLast().path("messages").toString())
                            .contains("todo_write");
                }
                return;
            }
            if (scenario.equals("skipped-tool")) {
                assertThatThrownBy(() -> result.block(Duration.ofSeconds(15)))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("长期事实工具");
                return;
            }
            var events = result.block(Duration.ofSeconds(15));
            String traceEntry = "[resume-agent-evidence-match] PRE_CALL";
            if (trace) {
                assertThat(output.getOut()).contains(traceEntry);
            } else {
                assertThat(output.getOut()).doesNotContain(traceEntry);
            }
            assertThat(events)
                    .contains(
                            new MatchEngineEvent.ToolCompleted("list_job_requirements"),
                            new MatchEngineEvent.ToolCompleted("read_resume_blocks"));
            List<String> advertised = new ArrayList<>();
            requests.getFirst()
                    .path("tools")
                    .forEach(tool -> advertised.add(tool.path("function").path("name").asText()));
            List<String> expectedTools =
                    new ArrayList<>(
                            List.of(
                                    "load_skill_through_path",
                                    "list_job_requirements",
                                    "read_resume_blocks"));
            if (memory) expectedTools.add("find_confirmed_facts");
            if (taskListConfigured && requirementCount >= 8) expectedTools.add("todo_write");
            if (workspaceMemory) expectedTools.addAll(List.of("memory_search", "memory_get"));
            assertThat(advertised).containsExactlyInAnyOrderElementsOf(expectedTools);
            if (taskCall.equals("valid") || taskCall.equals("twice")) {
                assertThat(
                                events.stream()
                                        .filter(
                                                new MatchEngineEvent.ToolCompleted("todo_write")
                                                        ::equals))
                        .hasSize(taskCallCount(taskCall));
                assertThat(requests.getLast().path("messages").toString()).contains("核对岗位证据");
            } else {
                assertThat(events).doesNotContain(new MatchEngineEvent.ToolCompleted("todo_write"));
            }
            var report = ((MatchEngineEvent.Finished) events.getLast()).report();
            assertThat(report.items()).hasSize(requirementCount);
            assertThat(report.items().subList(0, 2))
                    .extracting(item -> item.status())
                    .containsExactly(Status.DIRECT, Status.UNKNOWN);
            assertThat(report.items().subList(2, requirementCount))
                    .allMatch(item -> item.status() == Status.UNKNOWN);
            assertThat(report.items().getFirst().evidenceIds())
                    .containsExactly(memory ? fact.evidenceId() : "proof-1");
            assertThat(report.items().get(1).evidenceIds()).isEmpty();
            assertThat(report.items().get(1).explanation()).contains("请确认是否有相关经历");
            assertThat(report.items().getFirst().requirement().text())
                    .isEqualTo("核心职责：开发 Agent 工具。");
            assertThat(requests).hasSize((memory ? 6 : 5) + taskCallCount(taskCall));
            String received = json.writeValueAsString(requests);
            if (memory) {
                assertThat(events)
                        .contains(new MatchEngineEvent.ToolCompleted("find_confirmed_facts"));
                assertThat(received)
                        .contains("负责 Agent 工具开发")
                        .doesNotContain("secret@example.test", "private-origin-case", "另一用户");
            }
            assertThat(received)
                    .contains("为智能体开发工具", "开发 Agent 工具")
                    .doesNotContain(
                            "张三",
                            "13800138000",
                            "zhangsan@example.test",
                            "https://jobs.example.test/1",
                            "local-fixture-owner",
                            "private-run-id",
                            "job-private-id",
                            "第 2 页");
            assertThat(requests.getFirst().path("messages").toString())
                    .doesNotContain("为智能体开发工具", "开发 Agent 工具");
        } finally {
            server.stop(0);
        }
    }

    private void respond(
            HttpExchange exchange,
            List<JsonNode> requests,
            boolean readsRules,
            String factId,
            boolean readsFact,
            int requirementCount,
            String taskCall)
            throws IOException {
        try (exchange) {
            JsonNode request = json.readTree(exchange.getRequestBody());
            requests.add(request);
            int step = requests.size();
            int toolSteps = (readsFact ? 5 : 4) + taskCallCount(taskCall);
            Map<String, Object> message;
            if (step <= toolSteps) {
                String name;
                Map<String, ?> args;
                if (step <= 2) {
                    var skill = SKILL_ID.matcher(messagesText(request));
                    if (!skill.find()) {
                        exchange.sendResponseHeaders(400, -1);
                        return;
                    }
                    name = "load_skill_through_path";
                    args =
                            Map.of(
                                    "skillId",
                                    skill.group(1),
                                    "path",
                                    step == 1 || !readsRules
                                            ? "SKILL.md"
                                            : "references/evidence-rules.md");
                } else {
                    name =
                            switch (step) {
                                case 3 -> "list_job_requirements";
                                case 4 -> "read_resume_blocks";
                                default ->
                                        readsFact && step == 5
                                                ? "find_confirmed_facts"
                                                : "todo_write";
                            };
                    args =
                            "todo_write".equals(name)
                                    ? Map.of(
                                            "todos",
                                            taskCall.equals("invalid")
                                                    ? "bad list"
                                                    : List.of(
                                                            Map.of(
                                                                    "content",
                                                                    "核对岗位证据",
                                                                    "status",
                                                                    "in_progress")))
                                    : Map.of();
                }
                message =
                        Map.of(
                                "role",
                                "assistant",
                                "tool_calls",
                                List.of(
                                        Map.of(
                                                "id",
                                                "call-" + step,
                                                "type",
                                                "function",
                                                "function",
                                                Map.of(
                                                        "name",
                                                        name,
                                                        "arguments",
                                                        json.writeValueAsString(args)))));
            } else {
                String answer =
                        """
                        {"items":[
                          {"requirementId":"R1","status":"DIRECT","evidence":[{"blockId":"proof-1","quote":"为智能体开发工具"},{"blockId":"proof-1","quote":"搭建了证据检索流程"}],"explanation":"候选人的经历对应岗位所需能力。"},
                          {"requirementId":"R2","status":"DIRECT","evidence":[{"blockId":"proof-1","quote":"三年以上 Go 开发经验"}],"explanation":"有三年以上 Go 开发经验。"}
                        ]}""";
                if (factId != null) {
                    answer =
                            """
                            {"items":[
                              {"requirementId":"R1","status":"DIRECT","evidence":[{"blockId":"%s","quote":"负责 Agent 工具开发"}],"explanation":"过往由用户确认。"},
                              {"requirementId":"R2","status":"DIRECT","evidence":[{"blockId":"%s","quote":"负责 Agent 工具开发"}],"explanation":"不应把同一条事实跨要求使用。"}
                            ]}"""
                                    .formatted(factId, factId);
                }
                if (requirementCount > 2) {
                    var tree = json.readTree(answer);
                    var items = (com.fasterxml.jackson.databind.node.ArrayNode) tree.path("items");
                    for (int i = 3; i <= requirementCount; i++) {
                        items.add(
                                json.valueToTree(
                                        Map.of(
                                                "requirementId",
                                                "R" + i,
                                                "status",
                                                "UNKNOWN",
                                                "evidence",
                                                List.of(),
                                                "explanation",
                                                "没有足够证据")));
                    }
                    answer = tree.toString();
                }
                message = Map.of("role", "assistant", "content", answer);
            }
            byte[] response =
                    json.writeValueAsString(
                                    Map.of(
                                            "id",
                                            "fixture-response",
                                            "object",
                                            "chat.completion",
                                            "created",
                                            1,
                                            "model",
                                            "fixture-model",
                                            "choices",
                                            List.of(
                                                    Map.of(
                                                            "index",
                                                            0,
                                                            "message",
                                                            message,
                                                            "finish_reason",
                                                            step <= toolSteps
                                                                    ? "tool_calls"
                                                                    : "stop"))))
                            .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
        }
    }

    private static String messagesText(JsonNode request) {
        var text = new StringBuilder();
        for (JsonNode message : request.path("messages")) {
            text.append(message.path("content").asText());
        }
        return text.toString();
    }

    private static int taskCallCount(String taskCall) {
        return switch (taskCall) {
            case "none" -> 0;
            case "twice" -> 2;
            default -> 1;
        };
    }
}

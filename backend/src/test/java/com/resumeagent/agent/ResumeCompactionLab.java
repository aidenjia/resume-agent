package com.resumeagent.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.resumeagent.casework.CaseSnapshot;
import com.resumeagent.casework.CaseSnapshot.JobSnapshot;
import com.resumeagent.casework.CaseSnapshot.ResumeBlock;
import com.resumeagent.casework.CaseSnapshot.ResumeSummary;
import com.resumeagent.casework.CaseStore;
import com.resumeagent.casework.ContentHash;
import com.resumeagent.match.AdviceReport;
import com.resumeagent.match.AdviceReport.Action;
import com.resumeagent.match.AdviceReport.ActionKind;
import com.resumeagent.match.MatchReport.Kind;
import com.resumeagent.match.MatchReport.Requirement;
import com.resumeagent.memory.ConfirmedFactStore;
import com.resumeagent.memory.ConfirmedFactStore.Fact;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.memory.compaction.ConversationCompactor;
import io.agentscope.harness.agent.memory.compaction.TokenCounterUtil;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import org.sqlite.SQLiteDataSource;
import reactor.core.publisher.Flux;

/** Stage seven compares native compaction against a baseline without changing the workbench. */
final class ResumeCompactionLab {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final String OWNER = "lab-owner";
    private static final String JD = "需要 Java 服务迁移经验";
    private static final String RUN = "run-lab";
    private static final String SUMMARY_MARKER = "RESUME_COMPACTION_LAB_SUMMARY";
    static final String FACT = "CEDAR-731";
    static final String SUMMARY = "正在用虚构材料验证 Java 服务迁移经验。";
    private static final String PROBE = "【回忆检查】只根据当前会话，迁移项目代号是什么？禁止调用工具，找不到就只答「没有依据」。";
    private static final String RECOVER =
            "【取证检查】现在必须调用 read_resume_blocks 核对迁移项目代号，再用「代号 [证据 ID]」回答。找不到就答「没有依据」。";
    private static final String SYSTEM =
            "你在处理虚构简历。收到标注【铺垫】的消息时只回「收到」，不要复述内容，也不要调用工具。"
                    + "按当前用户消息决定是否取证，只根据已显示的会话和工具结果回答。不得编造代号或来源。";
    private static final List<String> SETUP =
            List.of(
                    "【铺垫】这是虚构的 Java 服务迁移项目，简历中记录的项目代号为 " + FACT + "。",
                    "【铺垫】JD 要求有 Java 服务迁移经验。初步沟通关注接口兼容、回滚演练、变更窗口、灰度范围、依赖协作、"
                            + "流量回切、告警阈值、测试环境、值班交接、质量门禁和发布后的巡检，请先不做判断。",
                    "【铺垫】只检查证据，不更改任何待审阅项。");
    private static final List<String> LONG_TOPICS =
            List.of(
                    "接口兼容性目前只有检查清单，尚无压测结论。区分候选方案与已经落实的改动。",
                    "灰度计划先验证错误率和超时指标。没有观察记录时，不要补上百分比或假设结果。",
                    "旧服务和新服务的指标口径需要对齐。先记录待核验事项，不改变当前建议。",
                    "回滚演练涉及业务侧验收与运维轮值。当前仅确认沟通过程，不代表演练成功。",
                    "发布后巡检包括失败请求回放、异常告警和日志关联。不要把流程描述写成个人成果。",
                    "这份岗位描述把迁移经验列为核心要求。不要据此推断候选人承担了团队负责人的职责。",
                    "另一个备选方案是在非高峰期验证兼容性。它未通过审阅，也没有批准写入简历。",
                    "审阅阶段应保留原句与改写版本。即使前文进行了总结，也不要把摘要当作原始证据。",
                    "导出前需要人工核对引文和事实。待审项目保持原状，下一轮再从简历里核证。");

    enum Mode {
        SCRIPT,
        SUMMARY_ERROR,
        OVERFLOW,
        SHORT_OVERFLOW,
        LIVE,
        LONG
    }

    private ResumeCompactionLab() {}

    static Result run(Path root, int threshold, Mode mode) throws Exception {
        return run(root, threshold, mode, null);
    }

    static Result runLong(Path root, boolean compact, Model live) throws Exception {
        return run(root, compact ? 12 : 1000, Mode.LONG, live);
    }

    static Result run(Path root, int threshold, Mode mode, Model live) throws Exception {
        Files.createDirectories(root.resolve("workspace"));
        var fixture = Fixture.create(root);
        boolean longPilot = mode == Mode.LONG;
        String summaryInstruction =
                longPilot
                        ? "简要总结任务、明确事实、材料来源和待确认事项。保留已明确提供的标识，不确定的内容保持不确定，不得补造事实。"
                        : "请用一句简短中文总结这段虚构对话。为测证据恢复，省略项目代号、任何匹配 CEDAR-加数字的字符串和证据 ID。";
        var config =
                CompactionConfig.builder()
                        .triggerMessages(threshold)
                        .triggerTokens(1_000_000)
                        .keepMessages(longPilot ? 6 : 2)
                        .keepTokens(0)
                        .flushBeforeCompact(false)
                        .offloadBeforeCompact(false)
                        .prune(null)
                        .summaryPrompt(
                                SUMMARY_MARKER
                                        + "\n"
                                        + summaryInstruction
                                        + "\n<messages>{messages}</messages>")
                        .build();
        var toolkit = new Toolkit();
        toolkit.registerTool(
                new EvidenceTools(
                        List.of(new Requirement("R1", Kind.CORE, 0, JD.length(), JD)),
                        fixture.blocks()));
        var model = new ObservedModel(mode, live);
        var state = new JsonFileAgentStateStore(root.resolve("state"));
        var ctx =
                RuntimeContext.builder()
                        .userId(OWNER)
                        .sessionId("session-" + root.getFileName())
                        .build();
        try (var agent =
                HarnessAgent.builder()
                        .name("resume-compaction-lab")
                        .agentId("resume-compaction-lab")
                        .sysPrompt(SYSTEM)
                        .model(model)
                        .toolkit(toolkit)
                        .workspace(root.resolve("workspace"))
                        .stateStore(state)
                        .compaction(config)
                        .disableMemoryTools()
                        .disableMemoryHooks()
                        .disableWorkspaceContext()
                        .disableFilesystemTools()
                        .disableShellTool()
                        .disableAtPathExpansion()
                        .disableToolResultEviction()
                        .disableSubagents()
                        .disableDynamicSubagents()
                        .disableDefaultWorkspaceSkills()
                        .disableDynamicSkills()
                        .disableToolsConfig()
                        .disableTranscript()
                        .maxRetries(1)
                        .maxIters(3)
                        .build()) {
            var allowed = List.of(EvidenceTools.LIST_REQUIREMENTS, EvidenceTools.READ_BLOCKS);
            var actualTools = agent.getToolkit();
            List.copyOf(actualTools.getToolNames()).stream()
                    .filter(name -> !allowed.contains(name))
                    .forEach(actualTools::removeTool);
            long wallStarted = System.nanoTime();
            String ackId = "";
            for (String text : SETUP) {
                ackId = agent.call(new UserMessage(text), ctx).block(TIMEOUT).getId();
            }
            if (longPilot) {
                for (String text : LONG_TOPICS) {
                    ackId = agent.call(new UserMessage("【铺垫】" + text), ctx).block(TIMEOUT).getId();
                }
            }
            if (mode == Mode.OVERFLOW) {
                // Overflow recovery creates a fresh config with the default (longer) tail.
                for (int i = 0; i < 10; i++) {
                    ackId =
                            agent.call(new UserMessage("【铺垫】补充第 " + (i + 1) + " 个对照轮次。"), ctx)
                                    .block(TIMEOUT)
                                    .getId();
                }
            }
            var before = fixture.read();
            var probe = new UserMessage(PROBE);
            long probeStarted = System.nanoTime();
            String answer = agent.call(probe, ctx).block(TIMEOUT).getTextContent();
            long probeNanos = System.nanoTime() - probeStarted;
            long recoveryStarted = System.nanoTime();
            var events =
                    agent.streamEvents(new UserMessage(RECOVER), ctx).collectList().block(TIMEOUT);
            long recoverNanos = System.nanoTime() - recoveryStarted;
            long successes =
                    events.stream()
                            .filter(
                                    event ->
                                            event instanceof ToolResultEndEvent end
                                                    && EvidenceTools.READ_BLOCKS.equals(
                                                            end.getToolCallName())
                                                    && end.getState() == ToolResultState.SUCCESS)
                            .count();
            String recovered =
                    events.stream()
                            .filter(AgentResultEvent.class::isInstance)
                            .map(AgentResultEvent.class::cast)
                            .findFirst()
                            .orElseThrow()
                            .getResult()
                            .getTextContent();
            return new Result(
                    threshold,
                    mode,
                    List.copyOf(model.calls),
                    ackId,
                    probe.getId(),
                    answer,
                    recovered,
                    successes,
                    probeNanos,
                    recoverNanos,
                    System.nanoTime() - wallStarted,
                    before,
                    fixture.read());
        }
    }

    private static final class ObservedModel implements Model {
        private final Mode mode;
        private final Model live;
        private final AtomicInteger probeCalls = new AtomicInteger();
        private final List<Call> calls = java.util.Collections.synchronizedList(new ArrayList<>());

        ObservedModel(Mode mode, Model live) {
            this.mode = mode;
            this.live = live;
        }

        @Override
        public String getModelName() {
            return live == null ? "resume-compaction-script" : live.getModelName();
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            String first = messages.getFirst().getTextContent();
            boolean summary =
                    messages.size() == 1
                            && (first.contains(SUMMARY_MARKER)
                                    || first.contains("Context Extraction Assistant"));
            boolean probe = !summary && PROBE.equals(messages.getLast().getTextContent());
            var call = new Call(List.copyOf(messages), summary, probe, new AtomicReference<>());
            calls.add(call);
            if (live != null) {
                return live.stream(messages, tools, options)
                        .doOnNext(
                                response -> {
                                    if (response.getUsage() != null)
                                        call.usage().set(response.getUsage());
                                });
            }
            if (summary) {
                if (mode == Mode.LONG && call.text().contains(FACT)) {
                    return textResponse(SUMMARY + " 用户在铺垫中明确提供的项目代号为 " + FACT + "。");
                }
                return mode == Mode.SUMMARY_ERROR
                        ? Flux.error(new IllegalStateException("script summary failed"))
                        : textResponse(SUMMARY);
            }
            if (probe) {
                if ((mode == Mode.OVERFLOW || mode == Mode.SHORT_OVERFLOW)
                        && probeCalls.getAndIncrement() == 0) {
                    return Flux.error(new IllegalStateException("context_length_exceeded"));
                }
                return textResponse(call.text().contains(FACT) ? FACT : "没有依据");
            }
            if (!call.evidence().isEmpty()) {
                return textResponse(
                        call.evidence().contains(FACT) && call.evidence().contains("B1")
                                ? FACT + " [B1]"
                                : "没有依据");
            }
            if (RECOVER.equals(messages.getLast().getTextContent())
                    && tools.stream()
                            .anyMatch(tool -> EvidenceTools.READ_BLOCKS.equals(tool.getName()))) {
                return Flux.just(
                        ChatResponse.builder()
                                .content(
                                        List.of(
                                                new ToolUseBlock(
                                                        "lab-read",
                                                        EvidenceTools.READ_BLOCKS,
                                                        Map.of(),
                                                        "{}",
                                                        null)))
                                .build());
            }
            return textResponse("收到");
        }
    }

    private static Flux<ChatResponse> textResponse(String text) {
        return Flux.just(
                ChatResponse.builder()
                        .content(List.of(TextBlock.builder().text(text).build()))
                        .build());
    }

    record Call(
            List<Msg> messages, boolean summary, boolean probe, AtomicReference<ChatUsage> usage) {
        String text() {
            return messages.stream()
                    .map(Msg::getTextContent)
                    .filter(Objects::nonNull)
                    .collect(Collectors.joining("\n"));
        }

        int estimatedTokens() {
            return TokenCounterUtil.calculateToken(messages);
        }

        String evidence() {
            return messages.stream()
                    .flatMap(msg -> msg.getContentBlocks(ToolResultBlock.class).stream())
                    .filter(result -> EvidenceTools.READ_BLOCKS.equals(result.getName()))
                    .flatMap(result -> result.getOutput().stream())
                    .filter(TextBlock.class::isInstance)
                    .map(TextBlock.class::cast)
                    .map(TextBlock::getText)
                    .collect(Collectors.joining("\n"));
        }
    }

    record UsageTotal(long input, long output, long cachedInput) {
        long total() {
            return input + output;
        }
    }

    static Optional<UsageTotal> usageTotal(int expectedCalls, List<ChatUsage> entries) {
        if (expectedCalls != entries.size() || entries.isEmpty()) return Optional.empty();
        return Optional.of(
                new UsageTotal(
                        entries.stream().mapToLong(ChatUsage::getInputTokens).sum(),
                        entries.stream().mapToLong(ChatUsage::getOutputTokens).sum(),
                        entries.stream().mapToLong(ChatUsage::getCachedTokens).sum()));
    }

    record Result(
            int threshold,
            Mode mode,
            List<Call> calls,
            String lastAckId,
            String probeId,
            String initialAnswer,
            String recoveredAnswer,
            long evidenceSuccesses,
            long probeNanos,
            long recoverNanos,
            long wallNanos,
            BusinessSnapshot before,
            BusinessSnapshot after) {
        List<Call> summaries() {
            return calls.stream().filter(Call::summary).toList();
        }

        List<Call> probes() {
            return calls.stream().filter(Call::probe).toList();
        }

        Call probe() {
            return probes().getLast();
        }

        Call replay() {
            return calls.stream()
                    .filter(call -> !call.evidence().isEmpty())
                    .findFirst()
                    .orElseThrow();
        }

        int estimatedInputTokens() {
            return calls.stream().mapToInt(Call::estimatedTokens).sum();
        }

        Optional<UsageTotal> actualUsage() {
            return usageFor(calls);
        }

        private static Optional<UsageTotal> usageFor(List<Call> calls) {
            return usageTotal(
                    calls.size(),
                    calls.stream()
                            .map(call -> call.usage().get())
                            .filter(Objects::nonNull)
                            .toList());
        }

        void report() {
            System.out.printf(
                    "compaction lab mode=%s threshold=%d summaryCalls=%d requests=%d wallMs=%d probeMs=%d recoveryMs=%d beforeHit=%b citedHit=%b readSuccess=%d unchanged=%b%n",
                    mode,
                    threshold,
                    summaries().size(),
                    calls.size(),
                    TimeUnit.NANOSECONDS.toMillis(wallNanos),
                    TimeUnit.NANOSECONDS.toMillis(probeNanos),
                    TimeUnit.NANOSECONDS.toMillis(recoverNanos),
                    initialAnswer.contains(FACT),
                    recoveredAnswer.contains(FACT) && recoveredAnswer.contains("B1"),
                    evidenceSuccesses,
                    before.equals(after));
            if (mode == Mode.LONG) {
                System.out.printf(
                        "  aggregate estimatedInput=%d summaryEstimatedInput=%d actual=%s summaryActual=%s%n",
                        estimatedInputTokens(),
                        summaries().stream().mapToInt(Call::estimatedTokens).sum(),
                        usageText(actualUsage()),
                        usageText(usageFor(summaries())));
            }
            for (Call call : calls) {
                var topology =
                        call.messages().stream()
                                .map(
                                        msg ->
                                                "%s/%s/%s/%s"
                                                        .formatted(
                                                                msg.getId(),
                                                                msg.getRole(),
                                                                msg.getName(),
                                                                msg.getContent().stream()
                                                                        .map(
                                                                                block ->
                                                                                        block.getClass()
                                                                                                .getSimpleName())
                                                                        .toList()))
                                .collect(Collectors.joining(" "));
                System.out.printf(
                        "  %s msg=%d estimated=%d actual=%s factInText=%b factInToolResult=%b %s%n",
                        call.summary() ? "summary" : call.probe() ? "probe" : "chat",
                        call.messages().size(),
                        call.estimatedTokens(),
                        call.usage().get() == null ? "N/A" : call.usage().get().getInputTokens(),
                        call.text().contains(FACT),
                        call.evidence().contains(FACT),
                        topology);
            }
        }

        private static String usageText(Optional<UsageTotal> usage) {
            return usage.map(total -> "%s total=%d".formatted(total, total.total())).orElse("N/A");
        }
    }

    record BusinessSnapshot(
            CaseSnapshot current,
            String runStage,
            int adviceRevision,
            List<Action> pending,
            List<Map<String, Object>> reviews,
            List<Fact> confirmed) {}

    private record Fixture(
            JdbcTemplate jdbc, CaseStore cases, ConfirmedFactStore facts, String caseId) {
        static Fixture create(Path root) throws Exception {
            var data = new SQLiteDataSource();
            data.setUrl("jdbc:sqlite:" + root.resolve("business.sqlite"));
            new ResourceDatabasePopulator(
                            new ClassPathResource("db/001-init.sql"),
                            new ClassPathResource("db/002-match.sql"),
                            new ClassPathResource("db/006-match-advice.sql"),
                            new ClassPathResource("db/007-conversations.sql"),
                            new ClassPathResource("db/008-rewrite-reviews.sql"),
                            new ClassPathResource("db/010-confirmed-facts.sql"))
                    .execute(data);
            var jdbc = new JdbcTemplate(data);
            var cases =
                    new CaseStore(
                            jdbc,
                            new TransactionTemplate(new DataSourceTransactionManager(data)),
                            JSON);
            var facts = new ConfirmedFactStore(jdbc);
            String id = cases.create(OWNER).id();
            cases.addResume(
                    OWNER,
                    id,
                    new ResumeSummary("resume-1", "synthetic.docx", "lab-hash", List.of()),
                    List.of(new ResumeBlock("B1", "项目经历", "Java 服务迁移项目代号：" + FACT, true)));
            cases.addJob(
                    OWNER, id, new JobSnapshot("jd-1", JD, null, "lab-jd-hash", Instant.EPOCH));
            jdbc.update(
                    "INSERT INTO match_runs (id, case_id, resume_version_id, job_snapshot_id, status) VALUES (?, ?, ?, ?, ?)",
                    RUN,
                    id,
                    "resume-1",
                    "jd-1",
                    "COMPLETED");
            var actions =
                    List.of(
                            new Action(
                                    "R1",
                                    ActionKind.REWRITE,
                                    "已选项",
                                    "项目经历",
                                    "清晰表述",
                                    null,
                                    "参与服务迁移",
                                    null,
                                    null),
                            new Action(
                                    "R2",
                                    ActionKind.REWRITE,
                                    "待审项",
                                    "项目经历",
                                    "清晰表述",
                                    null,
                                    "参与发布验证",
                                    null,
                                    null));
            jdbc.update(
                    "INSERT INTO match_advice VALUES (?, ?, ?)",
                    RUN,
                    2,
                    JSON.writeValueAsString(
                            new AdviceReport("虚构建议", List.of(), List.of(), actions)));
            jdbc.update(
                    "INSERT INTO rewrite_reviews VALUES (?, ?, ?, ?, ?)",
                    RUN,
                    hash(actions.getFirst()),
                    1,
                    "ACCEPTED",
                    "参与 Java 服务迁移");
            facts.save(
                    OWNER, new ConfirmedFactStore.Source(id, RUN, "R3", 1), "复核过灰度回滚记录", "灰度发布经历");
            return new Fixture(jdbc, cases, facts, id);
        }

        List<ResumeBlock> blocks() {
            return cases.blocks(OWNER, caseId, cases.find(OWNER, caseId).resume().id());
        }

        BusinessSnapshot read() {
            AdviceReport report =
                    jdbc.queryForObject(
                            "SELECT report_json FROM match_advice WHERE run_id = ?",
                            (row, index) -> {
                                try {
                                    return JSON.readValue(row.getString(1), AdviceReport.class);
                                } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                                    throw new IllegalStateException(e);
                                }
                            },
                            RUN);
            var reviews =
                    jdbc.queryForList(
                            "SELECT suggestion_hash, decision, final_text, version FROM rewrite_reviews WHERE run_id = ?",
                            RUN);
            var pending =
                    report.actions().stream()
                            .filter(
                                    action ->
                                            reviews.stream()
                                                    .noneMatch(
                                                            review ->
                                                                    hash(action)
                                                                            .equals(
                                                                                    review.get(
                                                                                            "suggestion_hash"))))
                            .toList();
            return new BusinessSnapshot(
                    cases.find(OWNER, caseId),
                    jdbc.queryForObject(
                            "SELECT status FROM match_runs WHERE id = ?", String.class, RUN),
                    jdbc.queryForObject(
                            "SELECT revision FROM match_advice WHERE run_id = ?",
                            Integer.class,
                            RUN),
                    pending,
                    reviews,
                    facts.list(OWNER));
        }
    }

    private static String hash(Action action) {
        try {
            return ContentHash.sha256(JSON.writeValueAsBytes(action));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    static boolean hasSummary(Call call) {
        return call.messages().stream()
                .anyMatch(msg -> ConversationCompactor.SUMMARY_MSG_NAME.equals(msg.getName()));
    }
}

package com.resumeagent.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;

class ResumeReadOnlyMemoryTest {
    private static final String LOOKUP = "虚构项目交接";
    private static final String MARKER = "CEDAR-READONLY-731";
    private static final String OUTSIDE = "NOT-A-MEMORY-732";

    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(
            strings = {"disabled", "same-owner", "daily-note", "other-owner", "non-memory-file"})
    void opensOnlyScopedReadToolsAndReplaysTheOriginalLines(String scenario) throws Exception {
        boolean enabled = !scenario.equals("disabled");
        boolean sameOwner = !scenario.equals("other-owner");
        String seededFile = scenario.equals("daily-note") ? "memory/2026-12-08.md" : "MEMORY.md";
        boolean hit = scenario.equals("same-owner") || scenario.equals("daily-note");
        String requestedFile = scenario.equals("non-memory-file") ? "notes.md" : seededFile;
        var script = new ReaderScript(requestedFile);
        var factory = new ResumeAgentFactory(directory, enabled, false);
        try (var runtime =
                factory.open(
                        new EvidenceTools(List.of(), List.of()),
                        new ConfirmedFactTools(List.of(), List.of(), List.of()),
                        script,
                        false)) {
            var workspace = runtime.agent().getWorkspaceManager();
            var writer = RuntimeContext.builder().userId("alice").sessionId("write").build();
            var reader =
                    RuntimeContext.builder()
                            .userId(sameOwner ? "alice" : "bob")
                            .sessionId("read")
                            .build();
            String original = LOOKUP + "\n原段中的项目代号是 " + MARKER;
            workspace.writeUtf8WorkspaceRelative(writer, seededFile, original);
            workspace.writeUtf8WorkspaceRelative(writer, "notes.md", OUTSIDE);
            var filesBefore = workspace.listMemoryFilePaths(writer);
            var events =
                    runtime.agent()
                            .streamEvents(new UserMessage("查找虚构项目交接并读取原段。"), reader)
                            .collectList()
                            .block(Duration.ofSeconds(15));
            assertThat(script.initial).doesNotContain(MARKER, OUTSIDE);
            var allowed =
                    new java.util.ArrayList<>(
                            List.of(
                                    "load_skill_through_path",
                                    "list_job_requirements",
                                    "read_resume_blocks"));
            if (enabled) allowed.addAll(List.of("memory_search", "memory_get"));
            assertThat(script.tools).containsExactlyInAnyOrderElementsOf(allowed);
            var finishedTools =
                    events.stream()
                            .filter(ToolResultEndEvent.class::isInstance)
                            .map(ToolResultEndEvent.class::cast)
                            .filter(event -> event.getState() == ToolResultState.SUCCESS)
                            .map(ToolResultEndEvent::getToolCallName)
                            .toList();
            String answer =
                    events.stream()
                            .filter(AgentResultEvent.class::isInstance)
                            .map(AgentResultEvent.class::cast)
                            .findFirst()
                            .orElseThrow()
                            .getResult()
                            .getTextContent();
            if (enabled) {
                assertThat(finishedTools).containsExactly("memory_search", "memory_get");
                if (sameOwner) {
                    assertThat(script.search)
                            .contains(seededFile + "#1", LOOKUP)
                            .doesNotContain(MARKER);
                } else {
                    assertThat(script.search).doesNotContain(seededFile + "#1", MARKER);
                }
                if (hit) {
                    assertThat(script.replayed).contains("2|原段中的项目代号是 " + MARKER);
                    assertThat(answer).isEqualTo(MARKER);
                } else {
                    assertThat(script.replayed).doesNotContain(MARKER, OUTSIDE);
                    assertThat(answer).isEqualTo("没有依据");
                }
            } else {
                assertThat(finishedTools).isEmpty();
            }
            assertThat(workspace.readManagedWorkspaceFileUtf8(writer, seededFile))
                    .isEqualTo(original);
            assertThat(workspace.listMemoryFilePaths(writer))
                    .containsExactlyElementsOf(filesBefore);
        }
    }

    private static final class ReaderScript implements Model {
        private static final ObjectMapper JSON = new ObjectMapper();
        private final String requestedFile;
        private List<String> tools;
        private String initial;
        private String search;
        private String replayed;

        private ReaderScript(String requestedFile) {
            this.requestedFile = requestedFile;
        }

        @Override
        public String getModelName() {
            return "read-only-memory-fixture";
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> schemas, GenerateOptions options) {
            if (initial == null) {
                initial =
                        messages.stream()
                                .map(Msg::getTextContent)
                                .filter(java.util.Objects::nonNull)
                                .collect(Collectors.joining("\n"));
                tools = schemas.stream().map(ToolSchema::getName).toList();
                if (tools.contains("memory_search"))
                    return tool("memory_search", Map.of("query", LOOKUP));
                return finalText("没有依据");
            }
            if (search == null) {
                search = toolText(messages, "memory_search");
                return tool(
                        "memory_get", Map.of("path", requestedFile, "startLine", 1, "endLine", 2));
            }
            replayed = toolText(messages, "memory_get");
            return finalText(replayed.contains(MARKER) ? MARKER : "没有依据");
        }

        private static Flux<ChatResponse> tool(String name, Map<String, Object> arguments) {
            return Flux.just(
                    ChatResponse.builder()
                            .content(
                                    List.of(
                                            new ToolUseBlock(
                                                    name + "-fixture",
                                                    name,
                                                    arguments,
                                                    JSON.valueToTree(arguments).toString(),
                                                    null)))
                            .build());
        }

        private static Flux<ChatResponse> finalText(String text) {
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text(text).build()))
                            .build());
        }

        private static String toolText(List<Msg> messages, String name) {
            return messages.stream()
                    .flatMap(msg -> msg.getContentBlocks(ToolResultBlock.class).stream())
                    .filter(result -> name.equals(result.getName()))
                    .flatMap(result -> result.getOutput().stream())
                    .filter(TextBlock.class::isInstance)
                    .map(TextBlock.class::cast)
                    .map(TextBlock::getText)
                    .collect(Collectors.joining("\n"));
        }
    }
}

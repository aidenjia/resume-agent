package com.resumeagent.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.resumeagent.agent.AgentWorkflowLab.Scenario;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Explicit opt-in, with one synthetic case and one model for both paths. */
class AgentWorkflowLiveIT {
    @TempDir Path directory;

    @Test
    void compareEvidencePathsWithDeepSeek() throws Exception {
        String key = System.getenv("DEEPSEEK_API_KEY");
        assertThat(key != null && !key.isBlank()).as("DEEPSEEK_API_KEY is configured").isTrue();
        var endpoint = URI.create("https://api.deepseek.com");
        var options =
                GenerateOptions.builder()
                        .maxTokens(350)
                        .temperature(0.0)
                        .executionConfig(
                                ExecutionConfig.builder()
                                        .maxAttempts(1)
                                        .timeout(Duration.ofSeconds(40))
                                        .build());
        ModelConfiguration.providerOptions(endpoint).forEach(options::additionalBodyParam);
        var model =
                OpenAIChatModel.builder()
                        .modelName("deepseek-flash")
                        .baseUrl(endpoint.toString())
                        .endpointPath("/chat/completions")
                        .apiKey(key)
                        .stream(false)
                        .generateOptions(options.build())
                        .build();
        var single =
                AgentWorkflowLab.run(
                        directory.resolve("single"), Scenario.FULL_EVIDENCE, false, model);
        single.report();
        var pair =
                AgentWorkflowLab.run(
                        directory.resolve("pair"), Scenario.FULL_EVIDENCE, true, model);
        pair.report();
        for (var result : java.util.List.of(single, pair)) {
            assertThat(result.outcome()).isEqualTo("DIRECT");
            assertThat(result.providerTokens()).isPresent();
            assertThat(result.accepted().quote()).isEqualTo(AgentWorkflowLab.QUOTE);
            assertThat(result.accepted().blockId()).isEqualTo("B1");
        }
        assertThat(pair.resultsReplayed()).isEqualTo(2);
    }
}

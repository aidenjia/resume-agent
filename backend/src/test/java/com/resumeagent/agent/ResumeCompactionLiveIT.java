package com.resumeagent.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.resumeagent.agent.ResumeCompactionLab.Mode;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Opt in with -Dtest=ResumeCompactionLiveIT. Only synthetic fixture data is sent. */
class ResumeCompactionLiveIT {
    @TempDir Path directory;

    @Test
    void repeatTheCompactionAndEvidenceControlWithDeepSeek() throws Exception {
        var model = deepSeek();
        var baseline =
                ResumeCompactionLab.run(directory.resolve("baseline"), 1000, Mode.LIVE, model);
        baseline.report();
        var compacted =
                ResumeCompactionLab.run(directory.resolve("compacted"), 6, Mode.LIVE, model);
        compacted.report();

        assertThat(baseline.summaries()).isEmpty();
        assertThat(baseline.initialAnswer()).contains(ResumeCompactionLab.FACT);
        assertThat(compacted.summaries()).isNotEmpty();
        assertThat(compacted.summaries().getFirst().text()).contains(ResumeCompactionLab.FACT);
        assertThat(ResumeCompactionLab.hasSummary(compacted.probe())).isTrue();
        assertThat(compacted.probe().text()).doesNotContain(ResumeCompactionLab.FACT);
        assertThat(compacted.initialAnswer())
                .contains("没有依据")
                .doesNotContain(ResumeCompactionLab.FACT);
        for (var run : java.util.List.of(baseline, compacted)) {
            assertThat(run.probe().usage().get().getInputTokens()).isPositive();
            assertThat(run.evidenceSuccesses()).isEqualTo(1);
            assertThat(run.replay().evidence()).contains(ResumeCompactionLab.FACT, "B1");
            assertThat(run.recoveredAnswer()).contains(ResumeCompactionLab.FACT, "B1");
            assertThat(run.after()).isEqualTo(run.before());
        }
    }

    @Test
    void measureLongConversationWithDeepSeek() throws Exception {
        var model = deepSeek();
        var baseline =
                ResumeCompactionLab.runLong(directory.resolve("long-baseline"), false, model);
        baseline.report();
        var compacted =
                ResumeCompactionLab.runLong(directory.resolve("long-compacted"), true, model);
        compacted.report();

        assertThat(baseline.summaries()).isEmpty();
        assertThat(compacted.summaries()).isNotEmpty();
        assertThat(ResumeCompactionLab.hasSummary(compacted.probe())).isTrue();
        for (var run : java.util.List.of(baseline, compacted)) {
            assertThat(run.actualUsage()).as("all calls report provider usage").isPresent();
            assertThat(run.evidenceSuccesses()).isEqualTo(1);
            assertThat(run.replay().evidence()).contains(ResumeCompactionLab.FACT, "B1");
            assertThat(run.recoveredAnswer()).contains(ResumeCompactionLab.FACT, "B1");
            assertThat(run.after()).isEqualTo(run.before());
        }
    }

    private static OpenAIChatModel deepSeek() {
        String key = System.getenv("DEEPSEEK_API_KEY");
        assertThat(key != null && !key.isBlank()).as("DEEPSEEK_API_KEY is configured").isTrue();
        var endpoint = URI.create("https://api.deepseek.com");
        var options =
                GenerateOptions.builder()
                        .maxTokens(200)
                        .temperature(0.0)
                        .executionConfig(
                                ExecutionConfig.builder()
                                        .timeout(Duration.ofSeconds(45))
                                        .maxAttempts(1)
                                        .build());
        ModelConfiguration.providerOptions(endpoint).forEach(options::additionalBodyParam);
        return OpenAIChatModel.builder()
                .apiKey(key)
                .baseUrl(endpoint.toString())
                .endpointPath("/chat/completions")
                .modelName("deepseek-flash")
                .stream(false)
                .generateOptions(options.build())
                .build();
    }
}

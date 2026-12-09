package com.resumeagent.experiment;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Runs the native harness against synthetic data, without loading the application. */
class NativeMemoryExperimentTest {
    @TempDir Path workspace;

    @ParameterizedTest(name = "search={0}, reader={1}, query={2}, expectedHit={3}")
    @CsvSource({
        "false, alice, 项目代号, false",
        "true, alice, 项目代号, true",
        "true, alice, 项目编号, false",
        "true, bob, 项目代号, false"
    })
    void tracesSearchInANewSession(boolean search, String reader, String query, boolean hit)
            throws IOException {
        var run = NativeMemoryLab.search(workspace, search, reader, query);
        assertThat(run.seed()).contains(NativeMemoryLab.PROJECT_CODE);
        assertThat(run.initialInput()).doesNotContain(NativeMemoryLab.PROJECT_CODE);
        assertThat(run.advertisedTools())
                .containsExactlyElementsOf(
                        search ? java.util.List.of("memory_search") : java.util.List.of());
        assertThat(run.searchStarts()).isEqualTo(search ? 1 : 0);
        assertThat(run.searchSuccesses())
                .as("memory_search output: %s", run.toolOutput())
                .isEqualTo(search ? 1 : 0);
        if (hit) {
            assertThat(run.toolOutput()).contains(NativeMemoryLab.PROJECT_CODE);
            assertThat(run.replayedOutput()).contains(NativeMemoryLab.PROJECT_CODE);
            assertThat(run.answer()).isEqualTo(NativeMemoryLab.PROJECT_CODE);
        } else {
            assertThat(run.toolOutput()).doesNotContain(NativeMemoryLab.PROJECT_CODE);
            assertThat(run.replayedOutput()).doesNotContain(NativeMemoryLab.PROJECT_CODE);
            assertThat(run.answer()).isEqualTo("没有找到依据");
        }
        if (search) assertThat(run.replayedOutput()).isNotBlank();
        System.out.printf(
                "[search] reader=%s query=%s calls=%d result=%s answer=%s%n",
                reader, query, run.searchStarts(), run.toolOutput().strip(), run.answer());
    }

    @ParameterizedTest(name = "memoryHooks={0}")
    @ValueSource(booleans = {false, true})
    void separatesAutomaticExtractionFromWriteTools(boolean hooks) throws IOException {
        var run = NativeMemoryLab.flush(workspace, hooks);
        assertThat(run.advertisedTools()).isEmpty();
        assertThat(run.answer()).isEqualTo("收到");
        assertThat(run.flushCalls()).isEqualTo(hooks ? 1 : 0);
        assertThat(run.flushSawSource()).isEqualTo(hooks);
        if (hooks) assertThat(run.daily()).contains(NativeMemoryLab.CORRECTED_FACT);
        else assertThat(run.daily()).isBlank();
        System.out.printf(
                "[flush] hooks=%s calls=%d daily=%s%n",
                hooks, run.flushCalls(), run.daily().strip());
    }

    @ParameterizedTest(name = "erroneousSummary={0}")
    @ValueSource(booleans = {false, true})
    void showsThatConsolidationRewritesTheSummaryWithoutCheckingTheFact(boolean erroneous)
            throws IOException {
        var run = NativeMemoryLab.consolidate(workspace, erroneous);
        assertThat(run.before()).contains(NativeMemoryLab.OLD_FACT);
        assertThat(run.modelInput())
                .contains(NativeMemoryLab.OLD_FACT, NativeMemoryLab.CORRECTED_FACT);
        assertThat(run.modelCalls()).isEqualTo(1);
        assertThat(run.dailyAfter())
                .isEqualTo(run.dailyBefore())
                .contains(NativeMemoryLab.CORRECTED_FACT);
        assertThat(run.after()).doesNotContain(NativeMemoryLab.OLD_FACT);
        if (erroneous) {
            assertThat(run.after())
                    .contains(NativeMemoryLab.INVENTED_FACT)
                    .doesNotContain(NativeMemoryLab.CORRECTED_FACT);
            assertThat(run.modelInput()).doesNotContain(NativeMemoryLab.INVENTED_FACT);
        } else {
            assertThat(run.after())
                    .contains(NativeMemoryLab.CORRECTED_FACT)
                    .doesNotContain(NativeMemoryLab.INVENTED_FACT);
        }
        System.out.printf(
                "[merge] erroneous=%s before=%s after=%s dailyUnchanged=%s%n",
                erroneous,
                run.before().strip(),
                run.after().strip(),
                run.dailyAfter().equals(run.dailyBefore()));
    }
}

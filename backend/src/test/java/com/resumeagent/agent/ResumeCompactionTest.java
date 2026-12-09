package com.resumeagent.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.resumeagent.agent.ResumeCompactionLab.Mode;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.model.ChatUsage;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ResumeCompactionTest {
    @TempDir Path directory;

    @Test
    void longConversationReportsTheWholeRunAndPreservesCitedEvidence() throws Exception {
        var baseline = ResumeCompactionLab.runLong(directory.resolve("long-base"), false, null);
        var compacted = ResumeCompactionLab.runLong(directory.resolve("long-compact"), true, null);
        baseline.report();
        compacted.report();

        assertThat(baseline.summaries()).isEmpty();
        assertThat(compacted.summaries()).hasSizeGreaterThanOrEqualTo(2);
        assertThat(ResumeCompactionLab.hasSummary(compacted.probe())).isTrue();
        assertThat(compacted.probe().messages().size())
                .isLessThan(baseline.probe().messages().size());
        assertThat(compacted.estimatedInputTokens())
                .isGreaterThan(
                        compacted.calls().stream()
                                .filter(call -> !call.summary())
                                .mapToInt(ResumeCompactionLab.Call::estimatedTokens)
                                .sum());
        for (var run : List.of(baseline, compacted)) {
            assertThat(run.wallNanos())
                    .isGreaterThanOrEqualTo(run.probeNanos() + run.recoverNanos());
            assertThat(run.actualUsage()).isEmpty();
            assertThat(run.initialAnswer()).contains(ResumeCompactionLab.FACT);
            assertThat(run.evidenceSuccesses()).isEqualTo(1);
            assertThat(run.replay().evidence()).contains(ResumeCompactionLab.FACT, "B1");
            assertThat(run.recoveredAnswer()).isEqualTo(ResumeCompactionLab.FACT + " [B1]");
            assertThat(run.after()).isEqualTo(run.before());
        }
    }

    @Test
    void actualTokenTotalIncludesSummaryAndRejectsIncompleteAccounting() {
        var chat = new ChatUsage(100, 10, 30, 0);
        var summary = new ChatUsage(50, 5, 20, 0);
        var followUp = new ChatUsage(70, 7, 12, 0);
        var tally =
                ResumeCompactionLab.usageTotal(3, List.of(chat, summary, followUp)).orElseThrow();
        assertThat(tally.input()).isEqualTo(220);
        assertThat(tally.output()).isEqualTo(22);
        assertThat(tally.cachedInput()).isEqualTo(62);
        assertThat(tally.total()).isEqualTo(242);
        assertThat(ResumeCompactionLab.usageTotal(3, List.of(chat, followUp))).isEmpty();
    }

    @Test
    void onlyLowerThresholdDropsTheFactAndBothRunsCanReadCitedEvidence() throws Exception {
        var baseline = ResumeCompactionLab.run(directory.resolve("baseline"), 1000, Mode.SCRIPT);
        var compacted = ResumeCompactionLab.run(directory.resolve("compacted"), 6, Mode.SCRIPT);
        baseline.report();
        compacted.report();

        assertThat(baseline.summaries()).isEmpty();
        assertThat(baseline.probe().text()).contains(ResumeCompactionLab.FACT);
        assertThat(baseline.initialAnswer()).contains(ResumeCompactionLab.FACT);
        assertThat(compacted.summaries()).hasSize(2);
        assertThat(compacted.summaries().getFirst().text()).contains(ResumeCompactionLab.FACT);
        assertThat(ResumeCompactionLab.hasSummary(compacted.probe())).isTrue();
        assertThat(compacted.probe().text())
                .contains(ResumeCompactionLab.SUMMARY)
                .doesNotContain(ResumeCompactionLab.FACT);
        assertThat(compacted.initialAnswer()).isEqualTo("没有依据");
        assertThat(compacted.probe().estimatedTokens())
                .isLessThan(baseline.probe().estimatedTokens());

        var tail = compacted.probe().messages();
        assertThat(tail.subList(tail.size() - 2, tail.size()))
                .extracting(Msg::getId)
                .containsExactly(compacted.lastAckId(), compacted.probeId());
        for (var run : java.util.List.of(baseline, compacted)) {
            assertThat(run.evidenceSuccesses()).isEqualTo(1);
            assertThat(run.replay().messages())
                    .anySatisfy(
                            message ->
                                    assertThat(message.getContentBlocks(ToolResultBlock.class))
                                            .anySatisfy(
                                                    result ->
                                                            assertThat(result.getName())
                                                                    .isEqualTo(
                                                                            EvidenceTools
                                                                                    .READ_BLOCKS)));
            assertThat(run.replay().evidence()).contains(ResumeCompactionLab.FACT, "B1");
            assertThat(run.recoveredAnswer()).contains(ResumeCompactionLab.FACT, "B1");
            assertThat(run.before().pending())
                    .extracting(action -> action.requirementId())
                    .containsExactly("R2");
            assertThat(run.before().reviews())
                    .singleElement()
                    .satisfies(
                            review ->
                                    assertThat(review)
                                            .containsEntry("decision", "ACCEPTED")
                                            .containsEntry("final_text", "参与 Java 服务迁移"));
            assertThat(run.before().runStage()).isEqualTo("COMPLETED");
            assertThat(run.before().current().job().id()).isEqualTo("jd-1");
            assertThat(run.before().confirmed()).hasSize(1);
            assertThat(run.after()).isEqualTo(run.before());
        }
    }

    @Test
    void summaryFailureDoesNotBecomeEvidenceOrApproveChanges() throws Exception {
        var run =
                ResumeCompactionLab.run(directory.resolve("failed-summary"), 6, Mode.SUMMARY_ERROR);
        run.report();
        assertThat(run.summaries()).hasSize(2);
        assertThat(run.probe().text())
                .contains("Summarization failed: script summary failed")
                .doesNotContain(ResumeCompactionLab.FACT);
        assertThat(run.initialAnswer()).isEqualTo("没有依据");
        assertThat(run.evidenceSuccesses()).isEqualTo(1);
        assertThat(run.recoveredAnswer()).contains(ResumeCompactionLab.FACT, "B1");
        assertThat(run.after()).isEqualTo(run.before());
    }

    @Test
    void overflowCreatesSummaryButRetryCanStillSeeTheOldContext() throws Exception {
        var run = ResumeCompactionLab.run(directory.resolve("overflow"), 1000, Mode.OVERFLOW);
        run.report();
        assertThat(run.probes()).hasSize(2);
        assertThat(run.probes().getFirst().text()).contains(ResumeCompactionLab.FACT);
        assertThat(run.summaries()).hasSize(1);
        assertThat(run.summaries().getFirst().text()).contains(ResumeCompactionLab.FACT);
        // In 2.0.3 with this state store, the generated emergency summary does not reach the retry.
        assertThat(ResumeCompactionLab.hasSummary(run.probe())).isFalse();
        assertThat(run.probe().text()).contains(ResumeCompactionLab.FACT);
        assertThat(run.probe().messages())
                .hasSizeGreaterThanOrEqualTo(run.probes().getFirst().messages().size());
        assertThat(run.initialAnswer()).isEqualTo(ResumeCompactionLab.FACT);
        assertThat(run.recoveredAnswer()).contains(ResumeCompactionLab.FACT, "B1");
        assertThat(run.after()).isEqualTo(run.before());
    }

    @Test
    void overflowInAShortConversationCanFailWithoutACompactablePrefix() {
        assertThatThrownBy(
                        () ->
                                ResumeCompactionLab.run(
                                        directory.resolve("short-overflow"),
                                        1000,
                                        Mode.SHORT_OVERFLOW))
                .hasMessageContaining("emergency compaction yielded no result");
    }
}

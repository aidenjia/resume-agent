package com.resumeagent.match;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.resumeagent.casework.CaseSnapshot.ResumeBlock;
import com.resumeagent.match.AdviceReport.Action;
import com.resumeagent.match.AdviceReport.ActionKind;
import com.resumeagent.match.AdviceReport.Focus;
import com.resumeagent.match.AdviceReport.Source;
import com.resumeagent.match.AdviceReport.Strength;
import com.resumeagent.match.MatchReport.Item;
import com.resumeagent.match.MatchReport.Kind;
import com.resumeagent.match.MatchReport.Requirement;
import com.resumeagent.match.MatchReport.Status;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AdviceValidatorTest {
    @Test
    void retainsGroundedAdviceWhenOtherEntriesUseInvalidReferences() {
        var first =
                new Item(
                        new Requirement("R1", Kind.CORE, 0, 4, "开发工具"),
                        Status.DIRECT,
                        List.of("page"),
                        "有相关依据");
        var second =
                new Item(
                        new Requirement("R2", Kind.HARD, 5, 9, "需要上线"),
                        Status.UNKNOWN,
                        List.of(),
                        "尚未确认");
        var valid =
                new Action(
                        "R1",
                        ActionKind.REWRITE,
                        "突出工具开发",
                        "项目经历",
                        "移到句首。",
                        new Source("page", "参与开发 Agent 工具"),
                        "参与 Agent 工具开发。",
                        null,
                        null);
        var broken =
                new Action(
                        "R1",
                        ActionKind.REWRITE,
                        "误引",
                        "项目经历",
                        "引用其他页。",
                        new Source("other", "参与开发 Agent 工具"),
                        "参与 Agent 工具开发。",
                        null,
                        null);
        var falseGap =
                new Action(
                        "R2",
                        ActionKind.GAP,
                        "上线有缺口",
                        "项目经历",
                        "硬条件。",
                        new Source("page", "参与开发 Agent 工具"),
                        null,
                        null,
                        null);
        var report =
                new AdviceReport(
                        "突出工具开发。",
                        List.of(new Focus("unknown", "无法定位。"), new Focus("R1", "需要工具开发经验。")),
                        List.of(
                                new Strength(
                                        "R1",
                                        "误引",
                                        "引用不存在。",
                                        "项目开头",
                                        new Source("page", "原文没有这句"))),
                        List.of(broken, valid, falseGap));

        var checked =
                AdviceValidator.validate(
                        report,
                        Map.of("R1", first, "R2", second),
                        List.of(new ResumeBlock("page", "第 1 页", "参与开发 Agent 工具。", false)));

        assertThat(checked.focus()).extracting(Focus::requirementId).containsExactly("R1");
        assertThat(checked.strengths()).isEmpty();
        assertThat(checked.actions()).containsExactly(valid);
    }

    @Test
    void keepsAnActionButDropsACopyableDraftThatAddsAnUnsupportedNumberOrResponsibility() {
        String evidence = "参与 RAG 项目，评估了 130% 的目标负载。";
        assertThat(AdviceValidator.groundedDraft("参与 RAG 项目，评估了 130% 的目标负载。", evidence))
                .isEqualTo(evidence);
        assertThat(AdviceValidator.groundedDraft("主导 RAG 项目。", evidence)).isNull();
        assertThat(AdviceValidator.groundedDraft("参与 RAG 项目，评估了 30% 的目标负载。", evidence)).isNull();
    }

    @Test
    void leavesTheActionAvailableWithoutOfferingItsOriginalQuoteAsARewrite() {
        var item =
                new Item(
                        new Requirement("R1", Kind.CORE, 0, 5, "开发工具"),
                        Status.DIRECT,
                        List.of("page"),
                        "有相关依据");
        var report =
                new AdviceReport(
                        "突出开发经历。",
                        List.of(new Focus("R1", "需要开发经验。")),
                        List.of(),
                        List.of(
                                new Action(
                                        "R1",
                                        ActionKind.REWRITE,
                                        "突出开发经历",
                                        "项目经历",
                                        "原句适合前置。",
                                        new Source("page", "开发 Agent 工具"),
                                        "开发 Agent 工具。",
                                        null,
                                        null)));
        var validated =
                AdviceValidator.validate(
                        report,
                        Map.of("R1", item),
                        List.of(new ResumeBlock("page", "第 1 页", "开发 Agent\n工具。", false)));
        assertThat(validated.actions().getFirst().draft()).isNull();
        assertThat(validated.actions().getFirst().source().quote()).isEqualTo("开发 Agent\n工具");
        assertThat(validated.actions().getFirst().reason()).isEqualTo("原句适合前置。");
    }

    @Test
    void doesNotTreatMissingEvidenceAsASubstantiatedGap() {
        var item =
                new Item(
                        new Requirement("R1", Kind.HARD, 0, 5, "需要上线经验"),
                        Status.UNKNOWN,
                        List.of(),
                        "尚未确认");
        var invented =
                new AdviceReport(
                        "需要进一步判断。",
                        List.of(new Focus("R1", "需要上线经历。")),
                        List.of(),
                        List.of(
                                new Action(
                                        "R1",
                                        ActionKind.GAP,
                                        "上线有缺口",
                                        "项目经历",
                                        "硬条件。",
                                        new Source("page", "参与开发"),
                                        null,
                                        null,
                                        null)));
        assertThatThrownBy(
                        () ->
                                AdviceValidator.validate(
                                        invented,
                                        Map.of("R1", item),
                                        List.of(new ResumeBlock("page", "第 1 页", "参与开发", false))))
                .isInstanceOf(MatchOutputException.class);
    }
}

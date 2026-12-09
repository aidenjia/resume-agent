package com.resumeagent.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.resumeagent.casework.CaseSnapshot.ResumeBlock;
import com.resumeagent.match.MatchReport.Kind;
import com.resumeagent.match.MatchReport.Requirement;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ExternalEvidenceTest {

    @ParameterizedTest
    @ValueSource(strings = {"姓名：张三", "张三", "张三 | 电话：13800138000", "个人简历\n张三"})
    void masksChineseResumeHeadersAndTheirRepeatedNamesAcrossInputs(String header) {
        var requirement =
                new Requirement(
                        "R1",
                        Kind.CORE,
                        2,
                        60,
                        "张三负责智能体工具和证据检索，参考 https://jobs.example.test/internal");
        var input =
                ExternalEvidence.prepare(
                        List.of(requirement),
                        List.of(
                                block("header", header),
                                block("phone", "电话：13800138000"),
                                block("mail", "邮箱：zhangsan@example.test"),
                                block("work", "张三负责为智能体开发工具，并搭建了证据检索流程。")));

        var masked = input.requirements().getFirst();
        assertThat(masked.id()).isEqualTo(requirement.id());
        assertThat(masked.kind()).isEqualTo(requirement.kind());
        assertThat(masked.start()).isEqualTo(requirement.start());
        assertThat(masked.end()).isEqualTo(requirement.end());
        assertThat(masked.text()).contains("证据检索").doesNotContain("张三", "jobs.example.test");
        assertThat(input.blocks())
                .extracting(ResumeBlock::id)
                .containsExactly("header", "phone", "mail", "work");
        assertThat(input.blocks())
                .extracting(ResumeBlock::text)
                .allSatisfy(
                        text ->
                                assertThat(text)
                                        .doesNotContain(
                                                "张三", "13800138000", "zhangsan@example.test"));
        assertThat(input.blocks().getLast().text())
                .contains("智能体开发工具", "证据检索流程")
                .doesNotContain("张三");
    }

    @Test
    void masksEnglishNamesUrlsAndFormattedNumbersInsideNarratives() {
        var input =
                ExternalEvidence.prepare(
                        List.of(
                                new Requirement(
                                        "R1",
                                        Kind.CORE,
                                        0,
                                        10,
                                        "Jane Doe builds with Java and Redis")),
                        List.of(
                                block("header", "Name: Jane Doe | +44 (0)20 7946 0958"),
                                block(
                                        "work",
                                        "JANE DOE built Java and Redis pipelines. jane@example.test | "
                                                + "www.example.test/portfolio | +1 (202) 555-0100 | 138 0013 8000 | 021-5555-0100")));

        assertThat(input.requirements().getFirst().text()).doesNotContain("Jane Doe");
        assertThat(input.blocks()).extracting(ResumeBlock::id).containsExactly("header", "work");
        assertThat(input.blocks().getFirst().text()).doesNotContain("Jane Doe", "7946");
        assertThat(input.blocks().getLast().text())
                .contains("Java and Redis pipelines")
                .doesNotContain(
                        "JANE DOE",
                        "jane@example.test",
                        "example.test",
                        "7946",
                        "555-0100",
                        "0013",
                        "5555");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "Jane Doe jane@example.test",
                "Jane Doe | jane@example.test",
                "Name: Jane Doe jane@example.test"
            })
    void masksAnEnglishNameWhenTheEmailSharesItsLine(String header) {
        var input =
                ExternalEvidence.prepare(
                        List.of(new Requirement("R1", Kind.CORE, 0, 10, "Java pipelines")),
                        List.of(
                                block("cover", "Resume"),
                                block("header", header),
                                block("work", "Jane Doe built Java pipelines for reporting.")));

        assertThat(input.blocks())
                .extracting(ResumeBlock::id)
                .containsExactly("cover", "header", "work");
        assertThat(input.blocks().get(1).text()).doesNotContain("Jane Doe", "jane@example.test");
        assertThat(input.blocks().getLast().text())
                .contains("Java pipelines")
                .doesNotContain("Jane Doe");
    }

    @Test
    void masksExplicitNamesAdjacentToChineseContactLabelsAndRetainsShortTechnicalLines() {
        var input =
                ExternalEvidence.prepare(
                        List.of(new Requirement("R1", Kind.CORE, 0, 10, "智能体工具")),
                        List.of(
                                block("cover", "个人简历"),
                                block("header", "姓名：张三电话13800138000"),
                                block("work", "张三开发智能体工具")));

        assertThat(input.blocks())
                .extracting(ResumeBlock::id)
                .containsExactly("cover", "header", "work");
        assertThat(input.blocks().get(1).text()).doesNotContain("张三", "13800138000");
        assertThat(input.blocks().getLast().text()).contains("开发智能体工具").doesNotContain("张三");
    }

    @Test
    void preservesAllPagesInOrderWithoutTruncatingTheirText() {
        var blocks = new ArrayList<ResumeBlock>();
        for (int i = 0; i < 25; i++) {
            blocks.add(block("unrelated-" + i, "Prepared quarterly finance reports."));
        }
        blocks.add(
                block(
                        "late-match",
                        "😀".repeat(700) + " Built a Kubernetes deployment." + "😀".repeat(700)));
        var input =
                ExternalEvidence.prepare(
                        List.of(new Requirement("R1", Kind.CORE, 0, 10, "Kubernetes deployment")),
                        blocks);

        assertThat(input.blocks())
                .extracting(ResumeBlock::id)
                .containsExactlyElementsOf(blocks.stream().map(ResumeBlock::id).toList());
        assertThat(input.blocks().getLast().text()).isEqualTo(blocks.getLast().text());
        assertThat(input.blocks().getLast().location()).isEmpty();
    }

    @Test
    void masksOcrSpacedEmailBeforeSendingThePage() {
        var blocks = new ArrayList<ResumeBlock>();
        blocks.add(block("page", "Email: jane@example. test\nPrepared quarterly finance reports."));
        var input =
                ExternalEvidence.prepare(
                        List.of(new Requirement("R1", Kind.CORE, 0, 10, "Kubernetes deployment")),
                        blocks);

        assertThat(input.blocks().getFirst().text())
                .contains("Prepared quarterly finance reports.")
                .doesNotContain("jane@example", ". test");
    }

    private ResumeBlock block(String id, String text) {
        return new ResumeBlock(id, "original-location", text, true);
    }
}

package com.resumeagent.match;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.resumeagent.match.MatchReport.Kind;
import org.junit.jupiter.api.Test;

class JobRequirementExtractorTest {

    @Test
    void preservesUtf16OffsetsAndInheritsMultilineHeadings() {
        String jd = "核心职责：\r\n  - 开发 🧪 工具\r\n\r\n加分项：\n  1. 使用 Rust";
        var requirements = JobRequirementExtractor.extract(jd);

        assertThat(requirements)
                .extracting(requirement -> requirement.kind())
                .containsExactly(Kind.CORE, Kind.BONUS);
        assertThat(requirements)
                .allSatisfy(
                        requirement ->
                                assertThat(jd.substring(requirement.start(), requirement.end()))
                                        .isEqualTo(requirement.text()));
    }

    @Test
    void separatesChineseSentencesWithoutSplittingTechnologyNames() {
        String jd = "核心职责：开发 .NET 8.0 工具。 硬性要求：三年以上 Go 开发经验；加分项：使用 Rust。";
        var requirements = JobRequirementExtractor.extract(jd);
        assertThat(requirements)
                .extracting(requirement -> requirement.kind())
                .containsExactly(Kind.CORE, Kind.HARD, Kind.BONUS);
        assertThat(requirements)
                .extracting(requirement -> requirement.text())
                .containsExactly("核心职责：开发 .NET 8.0 工具。", "硬性要求：三年以上 Go 开发经验；", "加分项：使用 Rust。");
        assertThat(requirements)
                .allSatisfy(
                        requirement ->
                                assertThat(jd.substring(requirement.start(), requirement.end()))
                                        .isEqualTo(requirement.text()));
    }

    @Test
    void rejectsAnOverlongRequirementListInsteadOfProducingAnIncompleteReport() {
        assertThatThrownBy(() -> JobRequirementExtractor.extract("开发 Agent 工具。\n".repeat(101)))
                .isInstanceOf(MatchInputException.class)
                .hasMessageContaining("100");
    }
}

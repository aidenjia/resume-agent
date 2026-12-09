package com.resumeagent.match;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class EvidenceQuoteTest {
    @Test
    void returnsTheExactOcrTextAfterAligningWhitespaceAndTypography() {
        String original = "概述：负责证据\n检索（Spring\u00A0AI）流程。";
        assertThat(EvidenceQuote.find("负责证据检索(Spring AI)流程", original))
                .isEqualTo("负责证据\n检索（Spring\u00A0AI）流程");
    }

    @Test
    void preservesNumberBoundariesAndMeaningfulContent() {
        assertThat(EvidenceQuote.find("下降50%", "下降5 0%")).isNull();
        assertThat(EvidenceQuote.find("增加10%", "下降10%")).isNull();
        assertThat(EvidenceQuote.find("负责SpringAI维护", "负责 Spring AI 维护")).isNull();
    }
}

package com.resumeagent.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.resumeagent.agent.AgentWorkflowLab.Scenario;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class AgentWorkflowComparisonTest {
    @TempDir Path directory;

    @ParameterizedTest
    @EnumSource(Scenario.class)
    void comparesBothPathsOnTheSameFixture(Scenario scenario) throws Exception {
        var single = AgentWorkflowLab.run(directory.resolve("single"), scenario, false, null);
        var pair = AgentWorkflowLab.run(directory.resolve("pair"), scenario, true, null);
        for (var run : java.util.List.of(single, pair)) {
            run.report();
            assertThat(run.outcome()).isEqualTo(scenario.expected);
            assertThat(run.rawUnsupported())
                    .isEqualTo(scenario == Scenario.WRONG_ATTRIBUTION ? 1 : 0);
            assertThat(run.providerTokens()).isEmpty();
            assertThat(run.writes()).isZero();
            assertThat(run.elapsedNanos()).isPositive();
            if (scenario == Scenario.APPROVAL_WAIT) {
                assertThat(run.plan()).contains("提取 JD", "收集证据", "核对引用");
                assertThat(run.planActive()).isTrue();
                assertThat(run.pending()).hasSize(1);
                assertThat(run.raw()).isNull();
                assertThat(run.evidenceReadSuccesses() + run.evidenceReadFailures()).isZero();
            } else if (scenario == Scenario.FULL_EVIDENCE) {
                assertThat(run.accepted().blockId()).isEqualTo("B1");
                assertThat(run.accepted().quote()).isEqualTo(AgentWorkflowLab.QUOTE);
            } else {
                assertThat(run.accepted()).isNull();
                if (scenario == Scenario.WRONG_ATTRIBUTION) {
                    assertThat(run.raw().blockId()).isEqualTo("B1");
                    assertThat(run.raw().quote()).isEqualTo(AgentWorkflowLab.WRONG_QUOTE);
                }
            }
        }
        assertThat(single.childCalls()).isZero();
        if (scenario != Scenario.APPROVAL_WAIT) {
            assertThat(pair.childCalls()).isEqualTo(4);
            assertThat(pair.resultsReplayed()).isEqualTo(2);
            assertThat(pair.childrenScoped()).isTrue();
        }
        if (scenario == Scenario.TOOL_FAILURE || scenario == Scenario.CROSS_USER) {
            for (var run : java.util.List.of(single, pair)) {
                assertThat(run.evidenceReadFailures()).isEqualTo(1);
                assertThat(run.privateTextSeen()).isFalse();
            }
        }
    }

    @Test
    void planModeCanResumeAfterApprovalButDoesNotAuthorizeARewrite() throws Exception {
        var run = AgentWorkflowLab.planDecision(directory.resolve("approve"), true);
        assertThat(run.plan()).contains("提取 JD", "收集证据", "核对引用");
        assertThat(run.pending()).hasSize(1);
        assertThat(run.planActive()).isFalse();
        assertThat(run.progress()).containsExactly("COMPLETED", "COMPLETED", "COMPLETED");
        assertThat(run.writes()).isZero();
        assertThat(run.businessDenials()).isEqualTo(1);
        assertThat(run.raw()).isNotNull();
        assertThat(run.outcome()).isEqualTo("DIRECT");
    }

    @Test
    void rejectedPlanDoesNotExecuteEvidenceCollection() throws Exception {
        var run = AgentWorkflowLab.planDecision(directory.resolve("reject"), false);
        assertThat(run.pending()).hasSize(1);
        assertThat(run.planActive()).isTrue();
        assertThat(run.raw()).isNull();
        assertThat(run.evidenceReadFailures()).isZero();
        assertThat(run.evidenceReadSuccesses()).isZero();
        assertThat(run.writes()).isZero();
    }
}

package com.resumeagent.agent;

import com.resumeagent.casework.CaseSnapshot.ResumeBlock;
import com.resumeagent.match.MatchReport.Kind;
import com.resumeagent.match.MatchReport.Requirement;
import io.agentscope.core.tool.Tool;
import java.util.List;

public final class EvidenceTools {

    static final String LIST_REQUIREMENTS = "list_job_requirements";
    static final String READ_BLOCKS = "read_resume_blocks";

    private final List<Requirement> requirements;
    private final List<ResumeBlock> blocks;

    EvidenceTools(List<Requirement> requirements, List<ResumeBlock> blocks) {
        this.requirements = requirements;
        this.blocks = blocks;
    }

    @Tool(name = LIST_REQUIREMENTS, description = "列出本次匹配的岗位要求、类型及要求 ID。", readOnly = true)
    public Requirements listJobRequirements() {
        return new Requirements(
                requirements.stream()
                        .map(
                                requirement ->
                                        new RequirementText(
                                                requirement.id(),
                                                requirement.kind(),
                                                requirement.text()))
                        .toList());
    }

    @Tool(name = READ_BLOCKS, description = "读取本次匹配的简历文本及对应的证据 ID。", readOnly = true)
    public Blocks readResumeBlocks() {
        return new Blocks(
                blocks.stream().map(block -> new EvidenceText(block.id(), block.text())).toList());
    }

    public record Requirements(List<RequirementText> requirements) {}

    public record Blocks(List<EvidenceText> blocks) {}

    public record RequirementText(String id, Kind kind, String text) {}

    public record EvidenceText(String id, String text) {}
}

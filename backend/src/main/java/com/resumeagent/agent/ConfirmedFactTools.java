package com.resumeagent.agent;

import com.resumeagent.casework.CaseSnapshot.ResumeBlock;
import com.resumeagent.match.MatchReport.Requirement;
import com.resumeagent.memory.ConfirmedFactStore;
import com.resumeagent.memory.ConfirmedFactStore.Fact;
import io.agentscope.core.tool.Tool;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class ConfirmedFactTools {
    static final String NAME = "find_confirmed_facts";
    private static final int MAX_FACTS = 12;

    private final Map<String, ResumeBlock> original = new LinkedHashMap<>();
    private final Map<String, ResumeBlock> outbound = new LinkedHashMap<>();
    private final Map<String, List<String>> scoped = new LinkedHashMap<>();

    ConfirmedFactTools(
            List<Fact> active, List<Requirement> requirements, List<ResumeBlock> resume) {
        var redactionSources = new ArrayList<>(resume);
        active.stream().map(Fact::toEvidence).forEach(redactionSources::add);
        var redact = ExternalEvidence.redactor(requirements, redactionSources);
        for (var requirement : requirements) {
            var ids = new ArrayList<String>();
            for (var fact : ConfirmedFactStore.relevant(active, requirement.text())) {
                var block = fact.toEvidence();
                if (!original.containsKey(block.id()) && original.size() >= MAX_FACTS) continue;
                String safe = redact.apply(block.text());
                if (safe.replace("[redacted]", "")
                                .codePoints()
                                .filter(Character::isLetterOrDigit)
                                .count()
                        < 2) continue;
                original.putIfAbsent(block.id(), block);
                outbound.putIfAbsent(block.id(), new ResumeBlock(block.id(), "", safe, false));
                ids.add(block.id());
            }
            if (!ids.isEmpty()) scoped.put(requirement.id(), List.copyOf(ids));
        }
    }

    boolean available() {
        return !outbound.isEmpty();
    }

    List<ResumeBlock> original() {
        return List.copyOf(original.values());
    }

    List<ResumeBlock> outbound() {
        return List.copyOf(outbound.values());
    }

    boolean allows(String requirementId, String id) {
        return scoped.getOrDefault(requirementId, List.of()).contains(id);
    }

    @Tool(
            name = NAME,
            description = "读取本工作台用户明确保存的相关事实。只可按 byRequirement 返回的 ID 关联对应要求，不是当前简历原文。",
            readOnly = true)
    public Result findConfirmedFacts() {
        return new Result(
                Map.copyOf(scoped),
                outbound.values().stream()
                        .map(block -> new EvidenceTools.EvidenceText(block.id(), block.text()))
                        .toList());
    }

    public record Result(
            Map<String, List<String>> byRequirement, List<EvidenceTools.EvidenceText> facts) {}
}

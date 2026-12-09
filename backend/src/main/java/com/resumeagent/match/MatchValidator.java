package com.resumeagent.match;

import com.resumeagent.casework.CaseSnapshot.ResumeBlock;
import com.resumeagent.match.MatchReport.Item;
import com.resumeagent.match.MatchReport.Requirement;
import com.resumeagent.match.MatchReport.Status;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public final class MatchValidator {

    private static final Pattern EXPLICIT_GAP =
            Pattern.compile(
                    "未曾|从未|没有|不具备|不会|未使用|未做过|未上线|只做过|仅完成|缺乏|不满足|(?i:\\b(?:never|no|lack)\\b)");
    private static final String UNVERIFIED_EVIDENCE = "本项引文未能与简历原文核对，请确认是否有相关经历。";

    private MatchValidator() {}

    public record ExternalClaims(List<ExternalClaim> items) {}

    public record ExternalClaim(
            String requirementId, Status status, List<Citation> evidence, String explanation) {}

    public record Citation(String blockId, String quote) {}

    public static MatchReport validateExternal(
            String jobText,
            List<Requirement> originalRequirements,
            List<ResumeBlock> originalBlocks,
            List<ResumeBlock> outboundBlocks,
            ExternalClaims response) {
        return validateExternal(
                jobText,
                originalRequirements,
                originalBlocks,
                outboundBlocks,
                response,
                (requirement, id) -> true);
    }

    public static MatchReport validateExternal(
            String jobText,
            List<Requirement> originalRequirements,
            List<ResumeBlock> originalBlocks,
            List<ResumeBlock> outboundBlocks,
            ExternalClaims response,
            BiPredicate<String, String> scope) {
        if (response == null
                || response.items() == null
                || response.items().size() != originalRequirements.size()) {
            throw new MatchOutputException("模型报告没有为每条岗位要求提供一项结论。");
        }
        var blocksById = new HashMap<String, String>();
        for (ResumeBlock block : outboundBlocks) {
            if (blocksById.putIfAbsent(block.id(), block.text()) != null) {
                throw new IllegalStateException("Duplicate outbound resume evidence ID");
            }
        }
        var originals =
                originalBlocks.stream()
                        .collect(Collectors.toMap(ResumeBlock::id, ResumeBlock::text));
        var claimsById = new HashMap<String, ExternalClaim>();
        for (ExternalClaim claim : response.items()) {
            if (claim == null
                    || claim.requirementId() == null
                    || claimsById.putIfAbsent(claim.requirementId(), claim) != null) {
                throw new MatchOutputException("模型报告中的岗位要求 ID 缺失或重复。");
            }
        }

        var items = new ArrayList<Item>();
        for (Requirement requirement : originalRequirements) {
            ExternalClaim claim = claimsById.remove(requirement.id());
            if (claim == null) {
                throw new MatchOutputException("模型报告没有使用正确的岗位要求 ID。");
            }
            if (!matchesOriginal(jobText, requirement)) {
                throw new IllegalStateException(
                        "Stored job requirement does not match the job text");
            }
            if (claim.status() == null
                    || claim.evidence() == null
                    || claim.explanation() == null
                    || claim.explanation().isBlank()
                    || claim.explanation().length() > 400) {
                throw new MatchOutputException("模型报告缺少有效的匹配状态、证据列表或说明。");
            }
            if (claim.evidence().size() > 3
                    || (claim.status() != Status.UNKNOWN && claim.evidence().isEmpty())) {
                throw new MatchOutputException("模型报告的结论缺少简历证据，或引用超过三条。");
            }
            if (!claim.evidence().stream()
                    .allMatch(
                            citation ->
                                    grounded(citation, claim.status(), blocksById, originals)
                                            && scope.test(requirement.id(), citation.blockId()))) {
                items.add(new Item(requirement, Status.UNKNOWN, List.of(), UNVERIFIED_EVIDENCE));
                continue;
            }
            var evidenceIds = claim.evidence().stream().map(Citation::blockId).distinct().toList();
            items.add(
                    new Item(
                            requirement, claim.status(), evidenceIds, claim.explanation().strip()));
        }
        return new MatchReport(items);
    }

    static boolean hasExplicitGap(String quote) {
        return EXPLICIT_GAP.matcher(EvidenceQuote.comparable(quote)).find();
    }

    private static boolean grounded(
            Citation citation,
            Status status,
            Map<String, String> outbound,
            Map<String, String> originals) {
        if (citation == null
                || citation.blockId() == null
                || citation.quote() == null
                || EvidenceQuote.comparable(citation.quote()).contains("[redacted]")
                || citation.quote().codePoints().filter(Character::isLetterOrDigit).count() < 2) {
            return false;
        }
        String original = EvidenceQuote.find(citation.quote(), originals.get(citation.blockId()));
        return original != null
                && EvidenceQuote.find(citation.quote(), outbound.get(citation.blockId())) != null
                && (status != Status.GAP || hasExplicitGap(original));
    }

    private static boolean matchesOriginal(String jobText, Requirement requirement) {
        return requirement.start() >= 0
                && requirement.start() < requirement.end()
                && requirement.end() <= jobText.length()
                && jobText.substring(requirement.start(), requirement.end())
                        .equals(requirement.text());
    }
}

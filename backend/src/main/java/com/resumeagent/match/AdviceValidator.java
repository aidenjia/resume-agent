package com.resumeagent.match;

import com.resumeagent.casework.CaseSnapshot.ResumeBlock;
import com.resumeagent.match.AdviceReport.Action;
import com.resumeagent.match.AdviceReport.Focus;
import com.resumeagent.match.AdviceReport.Source;
import com.resumeagent.match.AdviceReport.Strength;
import com.resumeagent.match.MatchReport.Item;
import com.resumeagent.match.MatchReport.Status;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

final class AdviceValidator {
    static final int MAX_ACTIONS = 3;
    private static final Pattern FACT_TERMS =
            Pattern.compile(
                    "[0-9]+(?:[.,][0-9]+)*%?|[零〇一二两三四五六七八九十百千万]+(?=年|个月|倍|人)"
                            + "|(?<![a-zA-Z])[A-Z]{2,}[a-zA-Z0-9+#]*"
                            + "|(?i:Java|Python|Spring|Kubernetes|Docker|Redis|PostgreSQL|Rerank|MySQL|Kafka|Elasticsearch)"
                            + "|主导|牵头|独立负责|全权负责|负责|生产上线|正式上线|上线|生产环境|线上运行|性能提升|成本降低");
    private static final Pattern NEGATION =
            Pattern.compile("未上线|未使用|未参与|未负责|不能|从未|没有|只做过|仅完成|(?i:\\bnever\\b)");
    private static final Pattern FORMATTING = Pattern.compile("[\\p{P}\\s]+");

    private AdviceValidator() {}

    static AdviceReport validate(
            AdviceReport report, Map<String, Item> items, List<ResumeBlock> evidence) {
        if (report == null) throw invalid();
        String summary = text(report.summary(), 400);
        var blocks =
                evidence.stream().collect(Collectors.toMap(ResumeBlock::id, ResumeBlock::text));
        var focus =
                validatedEntries(
                        report.focus(),
                        5,
                        Focus::requirementId,
                        entry ->
                                new Focus(
                                        item(items, entry.requirementId()).requirement().id(),
                                        text(entry.insight(), 240)));
        if (focus.isEmpty()) throw invalid();
        var strengths =
                validatedEntries(
                        report.strengths(),
                        3,
                        Strength::requirementId,
                        strength -> checkedStrength(strength, items, blocks));
        var actions =
                validatedEntries(
                                report.actions(),
                                MAX_ACTIONS,
                                action -> action.requirementId() + ":" + action.kind(),
                                action -> checkedAction(action, items, blocks))
                        .stream()
                        .sorted(
                                Comparator.comparing(
                                        action ->
                                                item(items, action.requirementId())
                                                        .requirement()
                                                        .kind()))
                        .toList();
        if (strengths.isEmpty()
                && actions.isEmpty()
                && (hasEntries(report.strengths()) || hasEntries(report.actions()))) {
            throw invalid();
        }
        return new AdviceReport(summary, focus, strengths, actions);
    }

    private static Strength checkedStrength(
            Strength strength, Map<String, Item> items, Map<String, String> blocks) {
        var item = item(items, strength.requirementId());
        if (!supported(item.status())) throw invalid();
        return new Strength(
                strength.requirementId(),
                text(strength.title(), 80),
                text(strength.detail(), 260),
                text(strength.placement(), 100),
                verifiedSource(strength.source(), item, blocks));
    }

    private static Action checkedAction(
            Action action, Map<String, Item> items, Map<String, String> blocks) {
        if (action.kind() == null) throw invalid();
        var item = item(items, action.requirementId());
        var source = action.source() == null ? null : verifiedSource(action.source(), item, blocks);
        String draft = null;
        String question = null;
        switch (action.kind()) {
            case REWRITE -> {
                if (!supported(item.status()) || source == null) throw invalid();
                draft = rewrittenDraft(action.draft(), source.quote());
            }
            case CONFIRM -> {
                if (item.status() == Status.GAP) throw invalid();
                question = text(action.question(), 240);
            }
            case GAP -> {
                if (item.status() != Status.GAP
                        || source == null
                        || !MatchValidator.hasExplicitGap(source.quote())) {
                    throw invalid();
                }
            }
        }
        return new Action(
                action.requirementId(),
                action.kind(),
                text(action.title(), 100),
                text(action.target(), 120),
                text(action.reason(), 350),
                source,
                draft,
                question,
                null);
    }

    private static <T> List<T> validatedEntries(
            List<T> raw, int limit, Function<T, String> key, UnaryOperator<T> check) {
        if (raw == null) return List.of();
        var valid = new ArrayList<T>();
        var seen = new HashSet<String>();
        for (T entry : raw) {
            if (entry == null) continue;
            try {
                T checked = check.apply(entry);
                if (seen.add(key.apply(checked))) {
                    valid.add(checked);
                    if (valid.size() == limit) break;
                }
            } catch (MatchOutputException ignored) {
                // An invalid entry must not discard other evidence-backed advice.
            }
        }
        return List.copyOf(valid);
    }

    static String groundedDraft(String value, String evidence) {
        if (value == null || value.isBlank()) return null;
        String draft = text(value, 600);
        Set<String> terms = factTerms(evidence);
        if (draft.contains("[redacted]")
                || !terms.containsAll(factTerms(draft))
                || !NEGATION.matcher(evidence)
                        .results()
                        .allMatch(match -> draft.contains(match.group()))) {
            return null;
        }
        return draft;
    }

    static String rewrittenDraft(String value, String quote) {
        String draft = groundedDraft(value, quote);
        if (draft == null
                || FORMATTING
                        .matcher(draft)
                        .replaceAll("")
                        .equals(FORMATTING.matcher(quote).replaceAll(""))) {
            return null;
        }
        return draft;
    }

    private static Set<String> factTerms(String text) {
        return FACT_TERMS
                .matcher(Normalizer.normalize(text, Normalizer.Form.NFKC))
                .results()
                .map(match -> match.group().toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());
    }

    static String text(String value, int max) {
        if (value == null || value.isBlank() || value.strip().length() > max) throw invalid();
        return value.strip();
    }

    private static boolean supported(Status status) {
        return status == Status.DIRECT || status == Status.TRANSFERABLE;
    }

    private static boolean hasEntries(List<?> entries) {
        return entries != null && !entries.isEmpty();
    }

    private static Item item(Map<String, Item> items, String id) {
        if (id == null) throw invalid();
        Item item = items.get(id);
        if (item == null) throw invalid();
        return item;
    }

    private static Source verifiedSource(Source source, Item item, Map<String, String> blocks) {
        if (source == null
                || source.blockId() == null
                || !item.evidenceIds().contains(source.blockId())) throw invalid();
        String quote = text(source.quote(), 600);
        String original = EvidenceQuote.find(quote, blocks.get(source.blockId()));
        if (original == null
                || original.contains("[redacted]")
                || quote.codePoints().filter(Character::isLetterOrDigit).count() < 2) {
            throw invalid();
        }
        return new Source(source.blockId(), original);
    }

    private static MatchOutputException invalid() {
        return new MatchOutputException("模型返回的建议缺少有效内容或可核对的依据，请重新生成建议。");
    }
}

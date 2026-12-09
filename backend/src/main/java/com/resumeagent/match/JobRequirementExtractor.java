package com.resumeagent.match;

import com.resumeagent.match.MatchReport.Kind;
import com.resumeagent.match.MatchReport.Requirement;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

public final class JobRequirementExtractor {

    private static final int MAX_JOB_CHARACTERS = 30_000;
    private static final int MAX_REQUIREMENTS = 100;
    private static final Pattern REQUIREMENT_SPAN =
            Pattern.compile("[^\\r\\n\\p{Zl}\\p{Zp}。；]+[。；]?");
    private static final Pattern BULLET = Pattern.compile("^\\h*(?:[-*•·]|\\d+[.、)])\\h*");
    private static final Pattern HEADING =
            Pattern.compile(
                    "^(硬性要求|任职要求|必备条件|岗位要求|核心职责|岗位职责|职责|加分项|优先条件|优先考虑)" + "\\h*(?:[：:]\\h*|$)");

    private JobRequirementExtractor() {}

    public static List<Requirement> extract(String jobText) {
        if (jobText.length() > MAX_JOB_CHARACTERS) {
            throw new MatchInputException("岗位描述超过 %d 个字符，请精简后再次分析。".formatted(MAX_JOB_CHARACTERS));
        }
        var spans = REQUIREMENT_SPAN.matcher(jobText);
        var requirements = new ArrayList<Requirement>();
        Kind section = Kind.CORE;
        while (spans.find()) {
            String quote = spans.group().strip();
            String body = content(quote);
            var heading = HEADING.matcher(body);
            if (heading.find()) {
                section =
                        switch (heading.group(1)) {
                            case "硬性要求", "任职要求", "必备条件", "岗位要求" -> Kind.HARD;
                            case "加分项", "优先条件", "优先考虑" -> Kind.BONUS;
                            default -> Kind.CORE;
                        };
            }
            if (normalizedRequirement(quote).isEmpty()) {
                continue;
            }
            if (requirements.size() == MAX_REQUIREMENTS) {
                throw new MatchInputException(
                        "岗位描述超过 %d 条要求，请精简后再次分析。".formatted(MAX_REQUIREMENTS));
            }
            int start = spans.start() + spans.group().indexOf(quote);
            requirements.add(
                    new Requirement(
                            "R" + (requirements.size() + 1),
                            section,
                            start,
                            start + quote.length(),
                            quote));
        }
        if (requirements.isEmpty()) {
            throw new MatchInputException("岗位描述没有可匹配的要求。");
        }
        return List.copyOf(requirements);
    }

    private static String normalizedRequirement(String quote) {
        return normalizeClause(HEADING.matcher(content(quote)).replaceFirst(""));
    }

    private static String normalizeClause(String clause) {
        return content(clause).replaceAll("[。；;.!！？?]+$", "").strip().replaceAll("\\h+", " ");
    }

    private static String content(String line) {
        return BULLET.matcher(line.strip()).replaceFirst("");
    }
}

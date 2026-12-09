package com.resumeagent.agent;

import com.resumeagent.casework.CaseSnapshot.ResumeBlock;
import com.resumeagent.match.MatchReport.Requirement;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/** Redacts the evidence sent to the matching model while retaining its original scope and IDs. */
final class ExternalEvidence {
    private static final int HEADER_LINES = 4;
    private static final Pattern RESUME_TITLE =
            Pattern.compile("(?iu)^(?:个人简历|求职简历|简历|r[eé]sum[eé]|cv|curriculum vitae)$");
    private static final String MASK = "[redacted]";
    private static final String HAN_NAME = "[\\p{IsHan}·]{2,6}?";
    private static final String LATIN_NAME_PART = "[\\p{IsLatin}][\\p{IsLatin}'’.-]*";
    private static final String LATIN_NAME =
            LATIN_NAME_PART + "(?:[ \\t]+" + LATIN_NAME_PART + "){0,3}";
    private static final Pattern NAME_LABEL =
            Pattern.compile(
                    "(?im)(?:^|[|｜;；])\\h*(?:姓名|名字|(?:full\\h+)?name)\\h*[:：]\\h*"
                            + "("
                            + HAN_NAME
                            + "|"
                            + LATIN_NAME
                            + ")"
                            + "(?=\\h*(?:$|[|｜;；,，(/／]|电话|手机|邮箱|(?:tel|phone|mobile|email)\\b|\\[redacted]))");
    private static final Pattern EMAIL =
            Pattern.compile(
                    "(?i)[\\p{L}0-9.!#$%&'*+/=?^_`{|}~-]+\\h*[@＠]\\h*[\\p{L}0-9-]+(?:\\h*[.．]\\h*[\\p{L}0-9-]+)+");
    private static final Pattern URL =
            Pattern.compile(
                    "(?i)(?:[a-z][a-z0-9+.-]*://|mailto:|www\\.|(?<![a-z0-9_.-])"
                            + "(?:[a-z0-9][a-z0-9-]*\\.)+(?:com|cn|net|org|edu|gov|io|dev|me|test|co)\\b)"
                            + "[^\\s<>{}\\[\\]\\\"|｜，。；、！？）】]*");
    private static final Pattern PHONE =
            Pattern.compile(
                    "(?<![a-zA-Z\\p{N}])(?:[+＋]\\h*)?[(（]?[0-9０-９]"
                            + "(?:[\\h()（）.．·－–—-]{0,3}[0-9０-９]){9,14}(?![0-9０-９])");
    private static final Pattern HEADER_SEPARATOR =
            Pattern.compile("[|｜;；,，]|\\h*(?=\\[redacted])|\\h+(?=电话|手机|邮箱|(?i:phone|tel|email))");
    private static final Pattern HAN_HEADER =
            Pattern.compile("[\\p{IsHan}]{2,4}(?:·[\\p{IsHan}]{1,3})?");
    private static final Pattern LATIN_HEADER =
            Pattern.compile(
                    "[\\p{Lu}][\\p{IsLatin}'’.-]*(?:[ \\t]+[\\p{Lu}][\\p{IsLatin}'’.-]*){1,3}");
    private static final Pattern ROLE_HEADING =
            Pattern.compile(
                    "(?i)\\b(?:resume|cv|engineer|developer|manager|consultant|analyst|designer|lead|architect|"
                            + "director|specialist|summary|experience|education|projects|skills|java|spring|python|"
                            + "redis|docker|kubernetes|javascript|typescript|react|agent|tools)\\b");
    private static final Set<String> HAN_HEADINGS =
            Set.of(
                    "简历", "个人简历", "求职简历", "个人介绍", "个人信息", "工作经历", "教育背景", "项目经历", "技能栈", "技术栈",
                    "专业技能", "自我评价");

    private ExternalEvidence() {}

    static String redact(String text, List<Requirement> requirements, List<ResumeBlock> blocks) {
        return mask(text, namePatterns(requirements, blocks));
    }

    static UnaryOperator<String> redactor(
            List<Requirement> requirements, List<ResumeBlock> blocks) {
        var names = namePatterns(requirements, blocks);
        return text -> mask(text, names);
    }

    static Input prepare(List<Requirement> requirements, List<ResumeBlock> blocks) {
        var names = namePatterns(requirements, blocks);
        var maskedRequirements =
                requirements.stream()
                        .map(
                                requirement ->
                                        new Requirement(
                                                requirement.id(),
                                                requirement.kind(),
                                                requirement.start(),
                                                requirement.end(),
                                                mask(requirement.text(), names)))
                        .toList();
        var maskedBlocks =
                blocks.stream()
                        .map(
                                block ->
                                        new ResumeBlock(
                                                block.id(),
                                                "",
                                                mask(block.text(), names),
                                                block.editable()))
                        .toList();
        return new Input(maskedRequirements, maskedBlocks);
    }

    private static List<Pattern> namePatterns(
            List<Requirement> requirements, List<ResumeBlock> blocks) {
        var names = new LinkedHashSet<String>();
        requirements.forEach(requirement -> collectLabeledNames(requirement.text(), names));
        int lineIndex = 0;
        boolean firstHeader = true;
        for (ResumeBlock block : blocks) {
            collectLabeledNames(block.text(), names);
            if (lineIndex >= HEADER_LINES) {
                continue;
            }
            for (String line : block.text().split("\\R", HEADER_LINES + 1)) {
                if (line.isBlank()) {
                    continue;
                }
                if (++lineIndex > HEADER_LINES) {
                    break;
                }
                String header = maskContacts(line).strip();
                boolean containsContact = header.contains(MASK);
                if (containsContact) {
                    header = HEADER_SEPARATOR.split(header, 2)[0].strip();
                }
                if (firstHeader && RESUME_TITLE.matcher(header).matches()) {
                    continue;
                }
                if ((firstHeader || containsContact) && isNameHeader(header)) {
                    names.add(header);
                }
                firstHeader = false;
            }
        }
        return names.stream()
                .sorted(Comparator.comparingInt(String::length).reversed())
                .map(ExternalEvidence::compileName)
                .toList();
    }

    private static void collectLabeledNames(String text, Set<String> names) {
        var matcher = NAME_LABEL.matcher(maskContacts(text));
        while (matcher.find()) {
            names.add(matcher.group(1));
        }
    }

    private static boolean isNameHeader(String header) {
        return HAN_HEADER.matcher(header).matches() && !HAN_HEADINGS.contains(header)
                || LATIN_HEADER.matcher(header).matches() && !ROLE_HEADING.matcher(header).find();
    }

    private static Pattern compileName(String name) {
        if (name.codePoints()
                .anyMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN)) {
            return Pattern.compile(Pattern.quote(name));
        }
        var words = List.of(name.split("\\h+")).stream().map(Pattern::quote).toList();
        return Pattern.compile(
                "(?iu)(?<![\\p{IsLatin}\\p{N}])"
                        + String.join("\\h+", words)
                        + "(?![\\p{IsLatin}\\p{N}])");
    }

    private static String mask(String text, List<Pattern> names) {
        String masked = maskContacts(text);
        for (Pattern name : names) {
            masked = name.matcher(masked).replaceAll(MASK);
        }
        return masked.strip();
    }

    private static String maskContacts(String text) {
        String masked = EMAIL.matcher(text).replaceAll(MASK);
        masked = URL.matcher(masked).replaceAll(MASK);
        return PHONE.matcher(masked).replaceAll(MASK);
    }

    record Input(List<Requirement> requirements, List<ResumeBlock> blocks) {}
}

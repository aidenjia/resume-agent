package com.resumeagent.match;

/** Aligns OCR layout and typographic variants while returning the source's exact text. */
final class EvidenceQuote {
    private EvidenceQuote() {}

    static String find(String quote, String source) {
        if (quote == null || source == null || quote.isBlank()) return null;
        String trimmed = quote.strip();
        if (source.contains(trimmed)) return trimmed;

        String needle = comparable(trimmed);
        if (needle.isEmpty()) return null;
        var original = normalize(source);
        int start = original.text().indexOf(needle);
        if (start < 0) return null;
        int from = original.offsets()[start];
        int last = original.offsets()[start + needle.length() - 1];
        return source.substring(from, last + Character.charCount(source.codePointAt(last)));
    }

    static String comparable(String text) {
        return normalize(text).text();
    }

    private static Normalized normalize(String value) {
        var text = new StringBuilder();
        int[] offsets = new int[value.length()];
        int previous = -1;
        int whitespace = -1;
        for (int index = 0; index < value.length(); ) {
            int origin = index;
            int point = value.codePointAt(index);
            index += Character.charCount(point);
            if (point == 0x200B || point == 0xFEFF) continue;
            if (Character.isWhitespace(point) || Character.isSpaceChar(point)) {
                if (whitespace == -1) whitespace = origin;
                continue;
            }
            point = typographicEquivalent(point);
            if (whitespace != -1 && previous != -1 && !han(previous) && !han(point)) {
                offsets[text.length()] = whitespace;
                text.append(' ');
            }
            whitespace = -1;
            int out = text.length();
            text.appendCodePoint(point);
            for (int offset = out; offset < text.length(); offset++) offsets[offset] = origin;
            previous = point;
        }
        return new Normalized(text.toString(), offsets);
    }

    private static boolean han(int point) {
        return Character.UnicodeScript.of(point) == Character.UnicodeScript.HAN;
    }

    private static int typographicEquivalent(int point) {
        if (point >= 0xFF01 && point <= 0xFF5E) return point - 0xFEE0;
        return switch (point) {
            case 0x2018, 0x2019 -> '\'';
            case 0x201C, 0x201D -> '"';
            default -> point;
        };
    }

    private record Normalized(String text, int[] offsets) {}
}

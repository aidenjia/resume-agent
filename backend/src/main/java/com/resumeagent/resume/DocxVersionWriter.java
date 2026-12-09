package com.resumeagent.resume;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import javax.xml.namespace.QName;
import org.apache.poi.xwpf.usermodel.IBody;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.xmlbeans.XmlObject;

public final class DocxVersionWriter {
    private static final String WORD_NS =
            "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    private static final QName PARAGRAPH_PROPERTIES = new QName(WORD_NS, "pPr");
    private static final QName RUN = new QName(WORD_NS, "r");
    private static final QName RUN_PROPERTIES = new QName(WORD_NS, "rPr");
    private static final QName TEXT = new QName(WORD_NS, "t");

    private DocxVersionWriter() {}

    public static byte[] write(byte[] original, List<Edit> edits) throws IOException {
        if (edits.isEmpty()) {
            throw new UnwritableEdit("请至少选择一条改写。");
        }
        try (var document = new XWPFDocument(new ByteArrayInputStream(original));
                var output = new ByteArrayOutputStream()) {
            var paragraphs = new ArrayList<XWPFParagraph>();
            collectParagraphs(document, paragraphs);
            var editedParagraphs = new HashSet<XWPFParagraph>();
            var replacements = new ArrayList<Replacement>();
            for (Edit edit : edits) {
                Location location = locate(paragraphs, edit.sourceQuote());
                if (!editedParagraphs.add(location.paragraph())) {
                    throw new UnwritableEdit("同一段落只能选择一条改写。");
                }
                replacements.add(prepare(location, edit));
            }
            for (Replacement replacement : replacements) {
                replacement.apply();
            }
            document.write(output);
            return output.toByteArray();
        }
    }

    private static void collectParagraphs(IBody body, List<XWPFParagraph> paragraphs) {
        for (var element : body.getBodyElements()) {
            if (element instanceof XWPFParagraph paragraph) {
                paragraphs.add(paragraph);
            } else if (element instanceof XWPFTable table) {
                for (var row : table.getRows()) {
                    for (var cell : row.getTableCells()) {
                        collectParagraphs(cell, paragraphs);
                    }
                }
            }
        }
    }

    private static Location locate(List<XWPFParagraph> paragraphs, String quote) {
        Location location = null;
        for (XWPFParagraph paragraph : paragraphs) {
            String text = paragraph.getText();
            int start = text.indexOf(quote);
            if (start < 0) {
                continue;
            }
            if (location != null || text.indexOf(quote, start + 1) >= 0) {
                throw new UnwritableEdit("原句在 Word 中无法唯一定位，请手动复制改写。");
            }
            location = new Location(paragraph, start);
        }
        if (location == null) {
            throw new UnwritableEdit("在 Word 中找不到完全一致的原句，请手动复制改写。");
        }
        return location;
    }

    private static Replacement prepare(Location location, Edit edit) {
        XWPFParagraph paragraph = location.paragraph();
        if (!containsOnly(paragraph.getCTP(), PARAGRAPH_PROPERTIES, RUN)) {
            throw complexFormatting();
        }
        int end = location.start() + edit.sourceQuote().length();
        var parts = new ArrayList<RunPart>();
        String matchedStyle = null;
        int offset = 0;
        for (XWPFRun run : paragraph.getRuns()) {
            var xml = run.getCTR();
            if (!containsOnly(xml, RUN_PROPERTIES, TEXT) || xml.sizeOfTArray() > 1) {
                throw complexFormatting();
            }
            String text = xml.sizeOfTArray() == 0 ? "" : run.getText(0);
            int from = Math.max(0, location.start() - offset);
            int to = Math.min(text.length(), end - offset);
            offset += text.length();
            if (from >= to) {
                continue;
            }
            String style = xml.isSetRPr() ? xml.getRPr().xmlText() : "";
            if (matchedStyle != null && !matchedStyle.equals(style)) {
                throw complexFormatting();
            }
            matchedStyle = style;
            parts.add(new RunPart(run, text.substring(0, from), text.substring(to)));
        }
        if (parts.isEmpty() || offset != paragraph.getText().length()) {
            throw complexFormatting();
        }
        return new Replacement(parts, edit.finalText());
    }

    private static boolean containsOnly(XmlObject element, QName properties, QName content) {
        try (var cursor = element.newCursor()) {
            if (!cursor.toFirstChild()) {
                return true;
            }
            do {
                QName name = cursor.getName();
                if (!properties.equals(name) && !content.equals(name)) {
                    return false;
                }
            } while (cursor.toNextSibling());
            return true;
        }
    }

    private static UnwritableEdit complexFormatting() {
        return new UnwritableEdit("原句所在段落包含暂不支持的格式，请手动复制改写。");
    }

    private static void setText(XWPFRun run, String text) {
        String[] lines = text.split("\\n", -1);
        for (int line = 0; line < lines.length; line++) {
            String[] fields = lines[line].split("\\t", -1);
            if (line == 0) {
                run.setText(fields[0], 0);
            } else {
                run.addBreak();
                run.setText(fields[0]);
            }
            for (int field = 1; field < fields.length; field++) {
                run.addTab();
                run.setText(fields[field]);
            }
        }
    }

    public record Edit(String sourceQuote, String finalText) {
        public Edit {
            if (sourceQuote == null
                    || sourceQuote.isBlank()
                    || finalText == null
                    || finalText.isBlank()) {
                throw new UnwritableEdit("写回需要原句和已采纳的最终稿。");
            }
            finalText = finalText.replace("\r\n", "\n").replace('\r', '\n');
            if (finalText
                    .codePoints()
                    .anyMatch(
                            point ->
                                    point != '\n'
                                            && point != '\t'
                                            && (Character.isISOControl(point)
                                                    || point >= 0xD800 && point <= 0xDFFF
                                                    || point == 0xFFFE
                                                    || point == 0xFFFF))) {
                throw new UnwritableEdit("最终稿包含 Word 无法写入的字符。");
            }
        }
    }

    public static final class UnwritableEdit extends IllegalArgumentException {
        private UnwritableEdit(String message) {
            super(message);
        }
    }

    private record Location(XWPFParagraph paragraph, int start) {}

    private record RunPart(XWPFRun run, String before, String after) {}

    private record Replacement(List<RunPart> parts, String text) {
        private void apply() {
            for (int i = 0; i < parts.size(); i++) {
                RunPart part = parts.get(i);
                setText(part.run(), part.before() + (i == 0 ? text : "") + part.after());
            }
        }
    }
}

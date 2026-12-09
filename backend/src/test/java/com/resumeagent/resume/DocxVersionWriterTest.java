package com.resumeagent.resume;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.function.Consumer;
import org.apache.poi.xwpf.usermodel.ParagraphAlignment;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;

class DocxVersionWriterTest {
    @Test
    void replacesOnlyTheSelectedQuoteInACopyAndKeepsFormatting() throws IOException {
        byte[] original =
                document(
                        doc -> {
                            doc.createParagraph().createRun().setText("项目概述");
                            var paragraph = doc.createParagraph();
                            paragraph.setAlignment(ParagraphAlignment.CENTER);
                            var first = paragraph.createRun();
                            first.setBold(true);
                            first.setText("职责：基于向量");
                            var second = paragraph.createRun();
                            second.setBold(true);
                            second.setText("检索生成理由。保留尾句。");
                            doc.createParagraph().createRun().setText("保留这一整段。");
                        });
        byte[] before = original.clone();

        byte[] copy =
                DocxVersionWriter.write(
                        original,
                        List.of(
                                new DocxVersionWriter.Edit(
                                        "基于向量检索生成理由。", "使用 pgvector 检索候选简历。\n根据证据生成匹配理由。")));

        assertThat(original).isEqualTo(before);
        try (var actual = new XWPFDocument(new ByteArrayInputStream(copy))) {
            assertThat(actual.getParagraphs()).hasSize(3);
            assertThat(actual.getParagraphs().getFirst().getText()).isEqualTo("项目概述");
            assertThat(actual.getParagraphs().getLast().getText()).isEqualTo("保留这一整段。");
            var updated = actual.getParagraphs().get(1);
            assertThat(updated.getText()).isEqualTo("职责：使用 pgvector 检索候选简历。\n根据证据生成匹配理由。保留尾句。");
            assertThat(updated.getAlignment()).isEqualTo(ParagraphAlignment.CENTER);
            assertThat(updated.getRuns()).allSatisfy(run -> assertThat(run.isBold()).isTrue());
        }
    }

    @Test
    void rejectsAnAmbiguousQuoteEvenWhenTheDuplicateIsInsideATable() throws IOException {
        byte[] original =
                document(
                        doc -> {
                            doc.createParagraph().createRun().setText("重复原句。");
                            doc.createTable(1, 1).getRow(0).getCell(0).setText("重复原句。");
                        });

        assertThatThrownBy(
                        () ->
                                DocxVersionWriter.write(
                                        original,
                                        List.of(new DocxVersionWriter.Edit("重复原句。", "修改后。"))))
                .isInstanceOf(DocxVersionWriter.UnwritableEdit.class)
                .hasMessageContaining("唯一");
    }

    @Test
    void rejectsAQuoteCrossingDifferentRunStyles() throws IOException {
        byte[] original =
                document(
                        doc -> {
                            var paragraph = doc.createParagraph();
                            paragraph.createRun().setText("普通");
                            var bold = paragraph.createRun();
                            bold.setBold(true);
                            bold.setText("加粗");
                        });

        assertThatThrownBy(
                        () ->
                                DocxVersionWriter.write(
                                        original,
                                        List.of(new DocxVersionWriter.Edit("普通加粗", "改写"))))
                .isInstanceOf(DocxVersionWriter.UnwritableEdit.class)
                .hasMessageContaining("格式");
    }

    @Test
    void rejectsMultipleEditsInTheSameParagraph() throws IOException {
        byte[] original = document(doc -> doc.createParagraph().createRun().setText("第一句。第二句。"));

        assertThatThrownBy(
                        () ->
                                DocxVersionWriter.write(
                                        original,
                                        List.of(
                                                new DocxVersionWriter.Edit("第一句。", "修改第一句。"),
                                                new DocxVersionWriter.Edit("第二句。", "修改第二句。"))))
                .isInstanceOf(DocxVersionWriter.UnwritableEdit.class)
                .hasMessageContaining("同一段");
    }

    @Test
    void rejectsAQuoteThatWouldOnlyExistAfterAnotherEdit() throws IOException {
        byte[] original = document(doc -> doc.createParagraph().createRun().setText("原来的句子。"));

        assertThatThrownBy(
                        () ->
                                DocxVersionWriter.write(
                                        original,
                                        List.of(
                                                new DocxVersionWriter.Edit("原来的句子。", "新句子。"),
                                                new DocxVersionWriter.Edit("新句子。", "另一条。"))))
                .isInstanceOf(DocxVersionWriter.UnwritableEdit.class)
                .hasMessageContaining("找不到");
    }

    @Test
    void replacesSelectedQuotesInSeparateParagraphsIncludingATableCell() throws IOException {
        byte[] original =
                document(
                        doc -> {
                            doc.createParagraph().createRun().setText("第一句。");
                            doc.createTable(1, 1).getRow(0).getCell(0).setText("表格正文。");
                            doc.createParagraph().createRun().setText("最后一句。");
                        });

        byte[] copy =
                DocxVersionWriter.write(
                        original,
                        List.of(
                                new DocxVersionWriter.Edit("第一句。", "改写第一句。"),
                                new DocxVersionWriter.Edit("表格正文。", "改写表格。")));

        try (var actual = new XWPFDocument(new ByteArrayInputStream(copy))) {
            assertThat(actual.getParagraphs())
                    .extracting(p -> p.getText())
                    .containsExactly("改写第一句。", "最后一句。");
            assertThat(actual.getTables().getFirst().getRow(0).getCell(0).getText())
                    .isEqualTo("改写表格。");
        }
    }

    private static byte[] document(Consumer<XWPFDocument> populate) throws IOException {
        try (var doc = new XWPFDocument();
                var output = new ByteArrayOutputStream()) {
            populate.accept(doc);
            doc.write(output);
            return output.toByteArray();
        }
    }
}

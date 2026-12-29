package io.groundedrag.ingestion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

class DocumentParserTest {

    private final DocumentParser parser = new DocumentParser(Set.of("md", "pdf", "html", "txt", "csv"));

    @Test
    void markdownIsSplitByHeadingWithTheHeadingAsSection() {
        List<ParsedSection> s = parser.parse("a.md", """
                Intro line.
                # Refunds
                Thirty days.
                ## Fees
                None.
                """.getBytes(StandardCharsets.UTF_8));
        assertThat(s).extracting(ParsedSection::section).containsExactly(null, "Refunds", "Fees");
        assertThat(s.get(1).text()).isEqualTo("Thirty days.");
    }

    @Test
    void pdfPagesKeepTheirPageNumbers() throws Exception {
        byte[] pdf = pdf("First page about leave.", "Second page about expenses.");
        List<ParsedSection> s = parser.parse("policy.pdf", pdf);
        assertThat(s).hasSize(2);
        assertThat(s.get(1).page()).isEqualTo(2);
        assertThat(s.get(1).text()).contains("expenses");
    }

    @Test
    void htmlGoesThroughTika() {
        List<ParsedSection> s = parser.parse("page.html",
                "<html><body><h1>Title</h1><p>Body text here.</p><script>evil()</script></body></html>"
                        .getBytes(StandardCharsets.UTF_8));
        assertThat(s.get(0).text()).contains("Body text here").doesNotContain("evil");
    }

    @Test
    void rejectsUnknownTypesAndEmptyDocuments() {
        assertThatThrownBy(() -> parser.parse("x.exe", new byte[] {1})).isInstanceOf(UnsupportedDocumentException.class);
        assertThatThrownBy(() -> parser.parse("empty.txt", "  \n ".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(UnsupportedDocumentException.class);
    }

    @Test
    void markdownTableRowsCarryTheirColumnNames() {
        List<ParsedSection> s = parser.parse("a.md", """
                # Limits
                Per night.
                | City | Limit (USD) | Note |
                |------|:-----------:|------|
                | Tokyo | 350 | a \\| b |
                | Berlin | 240 | |
                After the table.
                """.getBytes(StandardCharsets.UTF_8));
        assertThat(s.get(0).text()).contains("City: Tokyo; Limit (USD): 350; Note: a | b.")
                .contains("City: Berlin; Limit (USD): 240.").contains("Per night.").contains("After the table.")
                .doesNotContain("---");
    }

    @Test
    void aPipeInProseIsNotATable() {
        String text = "Use a | b to pipe.\n---\nNext.";
        assertThat(DocumentParser.expandMarkdownTables(text).strip()).isEqualTo(text);
    }

    @Test
    void csvRowsCarryTheirColumnNames() {
        List<ParsedSection> s = parser.parse("a.csv", "sku;name;price\r\nA1;\"Desk; oak\";1,250\r\nB2;\"The \"\"big\"\" one\";99"
                .getBytes(StandardCharsets.UTF_8));
        assertThat(s.get(0).text()).isEqualTo("sku: A1; name: Desk;\u00A0oak; price: 1,250.\n\nsku: B2; name: The \"big\" one; price: 99.");
    }

    private static byte[] pdf(String... pages) throws Exception {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (String text : pages) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    cs.beginText();
                    cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    cs.newLineAtOffset(72, 700);
                    cs.showText(text);
                    cs.endText();
                }
            }
            doc.save(out);
            return out.toByteArray();
        }
    }

    @Test
    void codeBlocksAreLeftAsWritten() {
        String md = """
                # Format
                ```text
                # not a heading
                | A | B |
                |---|---|
                | 1 | 2 |
                ```
                | C | D |
                |---|---|
                | 3 | 4 |
                """;
        var sections = DocumentParser.parseMarkdown(md);
        assertThat(sections).singleElement().satisfies(s -> {
            assertThat(s.section()).isEqualTo("Format");
            assertThat(s.text()).contains("# not a heading\n| A | B |\n|---|---|\n| 1 | 2 |\n```").contains("C: 3; D: 4.");
        });
    }

    @Test
    void anExcelByteOrderMarkIsNotPartOfTheFirstCell() {
        var rows = TableText.parseCsv("\uFEFF\"Plan, monthly\",Price\nTeam,99\n");
        assertThat(rows).containsExactly(java.util.List.of("Plan, monthly", "Price"), java.util.List.of("Team", "99"));
        assertThat(DocumentParser.parseMarkdown(DocumentParser.text("\uFEFF# Title\nBody.".getBytes(java.nio.charset.StandardCharsets.UTF_8))))
                .singleElement().satisfies(s -> assertThat(s.section()).isEqualTo("Title"));
    }

    @Test
    void theDelimiterIsCountedOutsideQuotes() {
        assertThat(TableText.parseCsv("\"Label; first;\nsecond \"\"x;y\"\"\",Value\nA,1\n"))
                .containsExactly(java.util.List.of("Label; first;\nsecond \"x;y\"", "Value"), java.util.List.of("A", "1"));
    }

    @Test
    void aCsvWithoutAHeaderKeepsItsRecords() {
        var parser = new DocumentParser(java.util.Set.of("csv"), null);
        assertThat(parser.parse("a.csv", "Tokyo,350\nBerlin,240\n".getBytes()).get(0).text()).isEqualTo("Tokyo; 350.\n\nBerlin; 240.");
        assertThat(parser.parse("a.csv", "Region,2024,2025\nEU,10,20\n".getBytes()).get(0).text())
                .isEqualTo("Region: EU; 2024: 10; 2025: 20.");
    }

    @Test
    void indentedCodeIsLeftAsWrittenButATableInAListIsRead() {
        String code = "Example:\n\n    | A | B |\n    |---|---|\n    | 1 | 2 |\n";
        assertThat(DocumentParser.expandMarkdownTables(code)).isEqualTo(code);
        assertThat(DocumentParser.expandMarkdownTables("1. Limits\n\n    | A | B |\n    |---|---|\n    | 1 | 2 |\n"))
                .contains("A: 1; B: 2.");
    }

    @Test
    void aTableWithoutRowsKeepsItsColumnNames() {
        assertThat(DocumentParser.parseMarkdown("| Region | Hotel limit |\n|---|---|\n")).singleElement()
                .satisfies(s -> assertThat(s.text()).isEqualTo("Region; Hotel limit."));
    }
}

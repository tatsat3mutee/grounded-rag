package io.groundedrag.ingestion;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import io.groundedrag.Fixtures;
import org.junit.jupiter.api.Test;

class ParentChildChunkerTest {

    private final ParentChildChunker chunker = new ParentChildChunker(Fixtures.TOKENS, 120, 40, 12);

    private static String sentences(String prefix, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append(prefix).append(" sentence number ").append(i).append(" talks about refunds and billing. ");
        }
        return sb.toString();
    }

    @Test
    void childrenRespectTheTokenLimitAndParentsContainTheirChildren() {
        var pieces = chunker.chunk(List.of(new ParsedSection(sentences("Alpha", 40), 3, "Refunds")));
        assertThat(pieces).hasSizeGreaterThan(1);
        for (var p : pieces) {
            assertThat(Fixtures.TOKENS.estimate(p.parentText())).isLessThanOrEqualTo(120);
            assertThat(p.page()).isEqualTo(3);
            assertThat(p.section()).isEqualTo("Refunds");
            for (String child : p.children()) {
                assertThat(Fixtures.TOKENS.estimate(child)).isLessThanOrEqualTo(40);
                assertThat(p.parentText()).contains(child);
            }
        }
    }

    @Test
    void adjacentChildrenOverlapBySentence() {
        var piece = chunker.chunk(List.of(new ParsedSection(sentences("Beta", 8), null, null))).get(0);
        List<String> children = piece.children();
        assertThat(children).hasSizeGreaterThan(1);
        String lastSentenceOfFirst = children.get(0).substring(children.get(0).lastIndexOf("Beta"));
        assertThat(children.get(1)).startsWith(lastSentenceOfFirst);
    }

    @Test
    void parentsNeverSpanTwoSectionsSoCitationsKeepCorrectPages() {
        var pieces = chunker.chunk(List.of(new ParsedSection("Page one text.", 1, null),
                new ParsedSection("Page two text.", 2, null)));
        assertThat(pieces).extracting(ParentChildChunker.Piece::page).containsExactly(1, 2);
    }

    @Test
    void splitsASingleOverlongSentenceOnWords() {
        String longSentence = "word ".repeat(200);
        var pieces = chunker.chunk(List.of(new ParsedSection(longSentence, null, null)));
        pieces.forEach(p -> p.children().forEach(c -> assertThat(Fixtures.TOKENS.estimate(c)).isLessThanOrEqualTo(40)));
    }

    @Test
    void aTableRowIsNeverCutInsideACell() {
        var chunker = new ParentChildChunker(io.groundedrag.Fixtures.TOKENS, 100, 30, 5);
        String rows = TableText.rows(java.util.List.of("City", "Hotel limit"),
                java.util.List.of(java.util.List.of("St. Louis", "240"), java.util.List.of("Ft. Worth", "180")));
        assertThat(chunker.sentences(rows)).containsExactly("City: St.\u00A0Louis; Hotel limit: 240.", "City: Ft.\u00A0Worth; Hotel limit: 180.");
    }

    @Test
    void aRowLongerThanAChildRepeatsItsFirstCell() {
        var chunker = new ParentChildChunker(io.groundedrag.Fixtures.TOKENS, 100, 20, 5);
        var parts = chunker.sentences("City: Tokyo; Hotel limit: 350 USD; Meal limit: 95 USD; Taxi limit: 40 USD; Laundry limit: 15 USD.");
        assertThat(parts).hasSizeGreaterThan(1).allMatch(p -> p.startsWith("City: Tokyo; "));
        assertThat(String.join(" ", parts)).contains("Hotel limit: 350 USD", "Laundry limit: 15 USD");
    }

    private static java.util.List<String> split(java.util.List<String> header, String... row) {
        return new ParentChildChunker(io.groundedrag.Fixtures.TOKENS, 100, 30, 5)
                .sentences(TableText.rows(header, java.util.List.of(java.util.List.of(row))));
    }

    @Test
    void everyPartOfAWideRowCarriesItsWholeKey() {
        var parts = split(java.util.List.of("Region", "Tier", "Hotel limit", "Meal limit", "Taxi limit", "Laundry limit"),
                "Tokyo", "Gold", "350 USD per night", "95 USD per day", "40 USD per day", "15 USD per week");
        assertThat(parts).hasSizeGreaterThan(1).allMatch(p -> p.startsWith("Region: Tokyo; Tier: Gold; "));
        assertThat(String.join(" ", parts)).contains("Hotel limit: 350", "Laundry limit: 15");
    }

    @Test
    void aSemicolonInsideACellDoesNotEndIt() {
        var parts = split(java.util.List.of("SKU", "Name", "Price", "Stock", "Weight"),
                "A1", "Desk; oak; with 2 drawers", "1250 EUR without tax", "14 pieces in Berlin", "38 kg with packaging");
        assertThat(parts).hasSizeGreaterThan(1).allMatch(p -> p.startsWith("SKU: A1; "));
        assertThat(String.join(" ", parts)).contains("Name: Desk;\u00A0oak;\u00A0with 2 drawers", "Weight: 38 kg");
    }

    @Test
    void everyPartOfALongCellCarriesTheRowKeyAndTheColumn() {
        var parts = split(java.util.List.of("SKU", "Description"), "A1", "word ".repeat(80) + "end");
        assertThat(parts).hasSizeGreaterThan(2).allMatch(p -> p.startsWith("SKU: A1; Description: word"))
                .allMatch(p -> io.groundedrag.Fixtures.TOKENS.estimate(p) <= 30);
        assertThat(String.join(" ", parts).split("word", -1)).hasSize(81);
    }

    @Test
    void aLongCellFullOfSentencesStillFitsTheLimit() {
        var parts = split(java.util.List.of(), "Warning. ".repeat(100));
        assertThat(parts).hasSizeGreaterThan(2).allMatch(p -> io.groundedrag.Fixtures.TOKENS.estimate(p) <= 30);
    }
}

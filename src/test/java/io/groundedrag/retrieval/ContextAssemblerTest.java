package io.groundedrag.retrieval;

import static org.assertj.core.api.Assertions.assertThat;

import io.groundedrag.Fixtures;
import org.junit.jupiter.api.Test;

class ContextAssemblerTest {

    @Test
    void expandsToParentOnceAndRespectsBudget() {
        Fixtures f = new Fixtures();
        StringBuilder doc = new StringBuilder("# Billing\n");
        for (int i = 0; i < 30; i++) {
            doc.append("Invoice rule ").append(i).append(" says overage is billed monthly on the next invoice. ");
        }
        f.ingest("p", "billing.md", doc.toString());
        String q = "overage billed next invoice";
        var r = f.retriever.retrieve(q, f.embedder.embed(q), Fixtures.spaces("p"));

        var generous = new ContextAssembler(f.store, Fixtures.TOKENS, 5000, true).assemble(r.chunks());
        assertThat(generous).allMatch(ContextSource::expandedToParent);
        assertThat(generous.stream().map(s -> s.chunk().parentId()).distinct().count()).isEqualTo(generous.size());

        var tight = new ContextAssembler(f.store, Fixtures.TOKENS, 200, true).assemble(r.chunks());
        int used = tight.stream().mapToInt(s -> Fixtures.TOKENS.estimate(s.text())).sum();
        assertThat(used).isLessThanOrEqualTo(200);
        assertThat(tight).isNotEmpty().noneMatch(ContextSource::expandedToParent);
        assertThat(tight).extracting(ContextSource::number).startsWith(1);
    }

    @Test
    void theHeadingIsPartOfTheEvidence() {
        Fixtures f = new Fixtures();
        f.ingest("p", "policy.md", "# Refund window\nIt is 30 days.\n# Shipping\nParcels leave on Mondays.");
        String q = "What is the refund window?";
        var r = f.retriever.retrieve(q, f.embedder.embed(q), Fixtures.spaces("p"));
        var sources = new ContextAssembler(f.store, Fixtures.TOKENS, 3000, true).assemble(r.chunks());
        assertThat(sources.get(0).text()).isEqualTo("Refund window:\nIt is 30 days.");
        assertThat(new io.groundedrag.generation.ExtractiveAnswerGenerator().generate(q, java.util.List.of(), sources))
                .isEqualTo("Refund window: It is 30 days [1].");
    }

    @Test
    void hyphenatedNamesCountAsEvidenceForTheirParts() {
        assertThat(NoopReranker.evidenceCoverage("parental leave", java.util.List.of("parental-leave\nIt is 26 weeks."))).isEqualTo(1);
        assertThat(NoopReranker.evidenceCoverage("4291", java.util.List.of("NW-4291 means wait."))).isEqualTo(1);
        assertThat(NoopReranker.evidenceCoverage("NW-4291", java.util.List.of("NW-4500 means wait."))).isZero();
    }

    @Test
    void anIdentifierIsCoveredByItsPartsOnlyWhenTheyStandTogether() {
        assertThat(NoopReranker.evidenceCoverage("NW-4291", java.util.List.of("Error NW 4291 means wait."))).isEqualTo(1);
        assertThat(NoopReranker.evidenceCoverage("NW-4291", java.util.List.of("NW 4500, see page 4291"))).isZero();
    }

    @Test
    void aTopicThatIsOnlyInTheFileNameIsAnswered() {
        Fixtures f = new Fixtures();
        f.ingest("p", "parental-leave.md", "It is 26 weeks.");
        String q = "How long is parental leave?";
        var r = f.retriever.retrieve(q, f.embedder.embed(q), Fixtures.spaces("p"));
        var sources = new ContextAssembler(f.store, Fixtures.TOKENS, 3000, true).assemble(r.chunks());
        assertThat(new io.groundedrag.generation.ExtractiveAnswerGenerator().generate(q, java.util.List.of(), sources))
                .isEqualTo("It is 26 weeks [1].");
    }

    @Test
    void aSimilarCodeIsNoEvidence() {
        assertThat(NoopReranker.evidenceCoverage("NW-1", java.util.List.of("NW-2 means wait."))).isZero();
        assertThat(NoopReranker.evidenceCoverage("NW-1", java.util.List.of("NW 1 means wait."))).isEqualTo(1);
        assertThat(NoopReranker.evidenceCoverage("IN-4291", java.util.List.of("NW-4291 means wait."))).isZero();
        assertThat(NoopReranker.evidenceCoverage("IN-4291", java.util.List.of("IN 4291 means wait."))).isEqualTo(1);
    }

    @Test
    void aCodeThatIsOnlyInTheFileNameIsAnswered() {
        for (String name : java.util.List.of("NW-4291.md", "NW 4291.md")) {
            Fixtures f = new Fixtures();
            f.ingest("p", name, "Wait five seconds.");
            String q = "What does NW-4291 mean?";
            var r = f.retriever.retrieve(q, f.embedder.embed(q), Fixtures.spaces("p"));
            var sources = new ContextAssembler(f.store, Fixtures.TOKENS, 3000, true).assemble(r.chunks());
            assertThat(new io.groundedrag.generation.ExtractiveAnswerGenerator().generate(q, java.util.List.of(), sources))
                    .isEqualTo("Wait five seconds [1].");
        }
    }

    @Test
    void anAbsentRegionCodeIsNoEvidence() {
        assertThat(NoopReranker.evidenceCoverage("nw-in-9", java.util.List.of("Region code: nw-eu-1; Surcharge: 0."))).isZero();
    }

    @Test
    void theNumberOfACodeAloneFindsItsSentence() {
        Fixtures f = new Fixtures();
        f.ingest("p", "errors.md", "NW-4291 means wait.");
        String q = "What is 4291?";
        var r = f.retriever.retrieve(q, f.embedder.embed(q), Fixtures.spaces("p"));
        var sources = new ContextAssembler(f.store, Fixtures.TOKENS, 3000, true).assemble(r.chunks());
        assertThat(new io.groundedrag.generation.ExtractiveAnswerGenerator().generate(q, java.util.List.of(), sources))
                .isEqualTo("NW-4291 means wait [1].");
    }
}

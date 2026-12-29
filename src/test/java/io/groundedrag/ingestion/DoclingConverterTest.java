package io.groundedrag.ingestion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Against a stub of Docling Serve that replays responses recorded from the real v1.43.0 (src/test/resources/docling). */
class DoclingConverterTest {

    private HttpServer server;
    private final AtomicReference<String> upload = new AtomicReference<>();
    private final AtomicInteger polls = new AtomicInteger();

    private DoclingConverter converter(String result, int pollsUntilDone, Duration timeout) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/convert/file/async", ex -> {
            upload.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1));
            reply(ex, "{\"task_id\":\"t1\",\"task_status\":\"pending\"}");
        });
        server.createContext("/v1/status/poll/t1", ex -> reply(ex, "{\"task_id\":\"t1\",\"task_status\":\""
                + (polls.incrementAndGet() >= pollsUntilDone ? "success" : "started") + "\"}"));
        server.createContext("/v1/result/t1", ex -> reply(ex, result));
        server.start();
        return new DoclingConverter("http://127.0.0.1:" + server.getAddress().getPort(), timeout, true);
    }

    private static void reply(HttpExchange ex, String json) throws IOException {
        byte[] out = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(200, out.length);
        ex.getResponseBody().write(out);
        ex.close();
    }

    private static String recorded(String name) throws IOException {
        try (var in = DoclingConverterTest.class.getResourceAsStream("/docling/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void readsHeadingsPagesAndTableRows() throws Exception {
        var sections = converter(recorded("travel.json"), 2, Duration.ofSeconds(10)).convert("travel.pdf", new byte[] {1});

        ParsedSection limits = sections.stream().filter(s -> "2. Expense limits".equals(s.section())).findFirst().orElseThrow();
        assertThat(limits.page()).isEqualTo(2);
        assertThat(limits.text()).startsWith("The nightly limits below apply to every employee.")
                .contains("Region: Tokyo; Tier: Gold; Hotel limit (USD): 350; Meal limit (USD): 95.")
                .endsWith("Claims above the limit need director approval.");
        assertThat(sections.get(0).page()).isEqualTo(1);
        assertThat(upload.get()).contains("filename=\"travel.pdf\"").contains("name=\"do_ocr\"").contains("json");
        assertThat(polls.get()).isEqualTo(2);
    }

    @Test
    void nestedHeadingsBecomeAPathAndListsAreRead() throws Exception {
        var sections = converter(recorded("onboarding.json"), 1, Duration.ofSeconds(10)).convert("o.docx", new byte[] {1});
        assertThat(sections).extracting(ParsedSection::section)
                .containsExactly("Onboarding", "Onboarding > First week", "Leaving");
        assertThat(sections.get(1).text()).contains("Enable two-factor authentication.")
                .contains("Role: Engineer; Mentor: Priya; Access level: L3.");
    }

    @Test
    void stackedHeadersCombineAndFurnitureIsSkipped() throws Exception {
        String doc = """
                {"status":"success","document":{"json_content":{
                 "body":{"children":[{"$ref":"#/texts/0"},{"$ref":"#/tables/0"}]},
                 "texts":[{"label":"page_header","content_layer":"furniture","text":"CONFIDENTIAL"},
                          {"label":"caption","content_layer":"body","text":"Table 1. Revenue"}],
                 "tables":[{"label":"table","content_layer":"body","prov":[{"page_no":7}],
                  "captions":[{"$ref":"#/texts/1"}],"children":[{"$ref":"#/texts/1"}],
                  "data":{"grid":[
                   [{"text":"Year","column_header":true},{"text":"Revenue","column_header":true},{"text":"Revenue","column_header":true}],
                   [{"text":"Year","column_header":true},{"text":"EU","column_header":true},{"text":"US","column_header":true}],
                   [{"text":"2025"},{"text":"10"},{"text":"20"}]]}}]}}}""";
        var sections = converter(doc, 1, Duration.ofSeconds(10)).convert("r.pdf", new byte[] {1});
        assertThat(sections).singleElement().isEqualTo(new ParsedSection(
                "Table 1. Revenue\n\nYear: 2025; Revenue EU: 10; Revenue US: 20.", 7, null));
    }

    @Test
    void aFailedConversionIsAnErrorEvenThoughTheTaskSucceeded() throws Exception {
        var c = converter("{\"status\":\"failure\",\"document\":{\"json_content\":null},"
                + "\"errors\":[{\"error_message\":\"damaged file\"}]}", 1, Duration.ofSeconds(10));
        assertThatThrownBy(() -> c.convert("bad.pdf", new byte[] {1}))
                .isInstanceOf(UnsupportedDocumentException.class).hasMessageContaining("damaged file");
    }

    @Test
    void givesUpAfterTheTimeout() throws Exception {
        var c = converter("{}", Integer.MAX_VALUE, Duration.ofMillis(300));
        assertThatThrownBy(() -> c.convert("slow.pdf", new byte[] {1})).hasMessageContaining("did not finish");
    }

    @Test
    void anUnreachableServerIsReportedAsSuch() {
        var c = new DoclingConverter("http://127.0.0.1:1", Duration.ofSeconds(2), true);
        assertThatThrownBy(() -> c.convert("a.pdf", new byte[] {1})).hasMessageContaining("Docling is unavailable");
    }

    @Test
    void theParserSendsOnlySupportedFormatsToDocling() throws Exception {
        var parser = new DocumentParser(Set.of("pdf", "md"), converter(recorded("scanned.json"), 1, Duration.ofSeconds(10)));
        assertThat(parser.parse("a.md", "# T\nBody.".getBytes())).extracting(ParsedSection::text).isEqualTo(List.of("Body."));
        assertThat(upload.get()).isNull();
        assertThat(parser.parse("scanned.pdf", new byte[] {1}).get(0).text()).contains("27 months");
    }

    /** Recorded from a paragraph with a bold and an italic run, and a table whose corner cell is empty. */
    @Test
    void formattedRunsStayOneParagraph() throws Exception {
        var sections = converter(recorded("inline.json"), 1, Duration.ofSeconds(10)).convert("i.docx", new byte[] {1});
        assertThat(sections.get(0).text()).startsWith("The limit is 350 USD per night.\n\n")
                .contains("Gold; Berlin: 240; Tokyo: 350.");
    }

    @Test
    void aBlankCornerThatIsNotMarkedAsHeaderDoesNotHideTheHeaderRow() throws Exception {
        String doc = recorded("inline.json");
        String unmarked = doc.replaceAll("(\"text\": \"\", \"column_header\": )true", "$1false");
        assertThat(unmarked).isNotEqualTo(doc);
        var sections = converter(unmarked, 1, Duration.ofSeconds(10)).convert("i.docx", new byte[] {1});
        assertThat(sections.get(0).text()).contains("Gold; Berlin: 240; Tokyo: 350.");
    }

    @Test
    void aPartialConversionIsRejectedSoTheOldVersionKeepsServing() throws Exception {
        var c = converter(recorded("travel.json").replaceFirst("\"status\":\\s*\"success\"", "\"status\":\"partial_success\""),
                1, Duration.ofSeconds(10));
        assertThatThrownBy(() -> c.convert("half.pdf", new byte[] {1}))
                .isInstanceOf(UnsupportedDocumentException.class).hasMessageContaining("only part of half.pdf");
    }

    @Test
    void aStalledRequestCannotOutliveTheTimeout() throws Exception {
        var c = converter("{}", 1, Duration.ofSeconds(1));
        server.removeContext("/v1/status/poll/t1");
        server.createContext("/v1/status/poll/t1", ex -> {
            try {
                Thread.sleep(6_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        long start = System.nanoTime();
        assertThatThrownBy(() -> c.convert("slow.pdf", new byte[] {1})).hasMessageContaining("did not finish");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));
    }

    @Test
    void aResponseThatKeepsTricklingCannotOutliveTheTimeout() throws Exception {
        var c = converter("{}", 1, Duration.ofSeconds(1));
        server.removeContext("/v1/result/t1");
        server.createContext("/v1/result/t1", ex -> {
            ex.sendResponseHeaders(200, 0);
            try {
                for (int i = 0; i < 30; i++) {
                    ex.getResponseBody().write(' ');
                    ex.getResponseBody().flush();
                    Thread.sleep(200);
                }
                ex.getResponseBody().write("{}".getBytes());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ex.close();
        });
        long start = System.nanoTime();
        assertThatThrownBy(() -> c.convert("slow.pdf", new byte[] {1})).hasMessageContaining("did not finish");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));
    }

    @Test
    void headingsWithNothingUnderThemAreKept() throws Exception {
        String doc = """
                {"status":"success","document":{"json_content":{
                 "body":{"children":[{"$ref":"#/texts/0"},{"$ref":"#/texts/1"},{"$ref":"#/texts/2"},{"$ref":"#/texts/3"},{"$ref":"#/texts/4"}]},
                 "texts":[{"label":"title","text":"Safety poster","prov":[{"page_no":1}]},
                          {"label":"section_header","level":1,"text":"Wear a helmet","prov":[{"page_no":1}]},
                          {"label":"section_header","level":1,"text":"Exit","prov":[{"page_no":2}]},
                          {"label":"text","text":"Use the north door.","prov":[{"page_no":2}]},
                          {"label":"section_header","level":1,"text":"Call 112","prov":[{"page_no":3}]}]}}}""";
        assertThat(converter(doc, 1, Duration.ofSeconds(10)).convert("p.png", new byte[] {1})).containsExactly(
                new ParsedSection("Wear a helmet", 1, "Safety poster"),
                new ParsedSection("Use the north door.", 2, "Safety poster > Exit"),
                new ParsedSection("Call 112", 3, "Safety poster"));
    }

    @Test
    void aPartlyMarkedHeaderRowStillNamesItsMarkedColumns() throws Exception {
        String doc = """
                {"status":"success","document":{"json_content":{"body":{"children":[{"$ref":"#/tables/0"}]},
                 "tables":[{"label":"table","data":{"grid":[
                   [{"text":"Region"},{"text":"Hotel limit","column_header":true}],
                   [{"text":"Tokyo"},{"text":"350"}]]}}]}}}""";
        assertThat(converter(doc, 1, Duration.ofSeconds(10)).convert("t.pdf", new byte[] {1})).singleElement()
                .satisfies(s -> assertThat(s.text()).isEqualTo("Region.\n\nTokyo; Hotel limit: 350."));
    }

    @Test
    void aSecondHeaderRowCountsAfterAPartlyMarkedOne() throws Exception {
        String doc = """
                {"status":"success","document":{"json_content":{"body":{"children":[{"$ref":"#/tables/0"}]},
                 "tables":[{"label":"table","data":{"grid":[
                   [{"text":"Year"},{"text":"Revenue","column_header":true},{"text":"Revenue","column_header":true}],
                   [{"text":""},{"text":"EU","column_header":true},{"text":"US","column_header":true}],
                   [{"text":"2025"},{"text":"10"},{"text":"20"}]]}}]}}}""";
        assertThat(converter(doc, 1, Duration.ofSeconds(10)).convert("t.pdf", new byte[] {1})).singleElement()
                .satisfies(s -> assertThat(s.text()).endsWith("2025; Revenue EU: 10; Revenue US: 20."));
    }

    @Test
    void aRejectedFileIsNotReportedAsAnOutage() throws Exception {
        for (int code : new int[] {413, 422, 429, 503}) {
            var c = converter("{}", 1, Duration.ofSeconds(5));
            server.removeContext("/v1/convert/file/async");
            server.createContext("/v1/convert/file/async", ex -> {
                ex.getRequestBody().readAllBytes();
                byte[] body = "{\"detail\":\"too many pages\"}".getBytes();
                ex.sendResponseHeaders(code, body.length);
                ex.getResponseBody().write(body);
                ex.close();
            });
            var thrown = assertThatThrownBy(() -> c.convert("big.pdf", new byte[] {1}));
            if (code == 413 || code == 422) {
                thrown.isInstanceOf(UnsupportedDocumentException.class).hasMessageContaining("HTTP " + code)
                        .hasMessageContaining("too many pages");
            } else {
                thrown.isInstanceOf(IllegalStateException.class).hasMessageContaining("upload again later");
            }
            server.stop(0);
        }
    }
}

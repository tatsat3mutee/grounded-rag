package io.groundedrag.ingestion;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;

/**
 * Document understanding through <a href="https://github.com/docling-project/docling-serve">Docling
 * Serve</a>: layout analysis (reading order, headings, page headers and footers dropped), table
 * structure and OCR for scans and images.
 *
 * <p>Uses the lossless {@code DoclingDocument} JSON rather than Docling's Markdown export, because
 * only the JSON says which page each element is on, and citations need that. Conversions run as
 * asynchronous tasks: a long scan takes minutes, more than the synchronous endpoint waits for.
 *
 * <p>A failure fails the ingestion, and the previous version keeps serving. Falling back to plain
 * text extraction would index a worse version of the document that nobody notices, and the
 * duplicate check would then refuse to re-index the same file.
 */
public class DoclingConverter implements DocumentConverter {

    private static final Set<String> EXTENSIONS = Set.of("pdf", "docx", "pptx", "xlsx", "html", "htm",
            "png", "jpg", "jpeg", "tif", "tiff", "webp");
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(60);
    private static final long MAX_POLL_MILLIS = 2_000;

    // Unlike a socket timeout, this client's request timeout covers the whole exchange, body included.
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(CONNECT_TIMEOUT).build();
    private final String baseUrl;
    private final Duration timeout;
    private final boolean ocr;

    /** @param timeout for the whole conversion of one document, queueing in Docling included */
    public DoclingConverter(String baseUrl, Duration timeout, boolean ocr) {
        this.baseUrl = baseUrl;
        this.timeout = timeout;
        this.ocr = ocr;
    }

    @Override
    public boolean supports(String extension) {
        return EXTENSIONS.contains(extension);
    }

    @Override
    public List<ParsedSection> convert(String filename, byte[] bytes) {
        Deadline deadline = new Deadline(filename, timeout);
        JsonNode result;
        try {
            result = await(submit(filename, bytes, deadline), filename, deadline);
        } catch (RestClientResponseException e) {
            int code = e.getStatusCode().value();
            // 404 is a task lost in a restart; 408 and 429 pass. Any other 4xx will be the same next time.
            if (e.getStatusCode().is4xxClientError() && code != 404 && code != 408 && code != 429) {
                String details = e.getResponseBodyAsString().strip();
                throw new UnsupportedDocumentException("Docling rejected " + filename + " (HTTP " + code + "): "
                        + details.substring(0, Math.min(details.length(), 300)));
            }
            throw unavailable(e);
        } catch (RestClientException e) {
            deadline.remaining(); // a request cut off by the deadline is a timeout, not an outage
            throw unavailable(e);
        }
        // The task "succeeds" even when the document could not be read; the result has the real status.
        String status = result.path("status").asString("");
        JsonNode document = result.path("document").path("json_content");
        if (!document.isObject() || !(status.equals("success") || status.equals("partial_success"))) {
            throw new UnsupportedDocumentException("Docling could not read " + filename + ": " + firstError(result));
        }
        if (status.equals("partial_success")) {
            // Activating it would retire a complete older version, and the duplicate check would block a retry.
            throw new UnsupportedDocumentException("Docling could read only part of " + filename + ": " + firstError(result));
        }
        return new Reader(document).sections();
    }

    private static IllegalStateException unavailable(RestClientException e) {
        return new IllegalStateException("Docling is unavailable, upload again later: " + e.getMessage(), e);
    }

    /** One time budget for the whole conversion: every request and pause gets at most what is left of it. */
    private record Deadline(String filename, Duration timeout, long end) {

        Deadline(String filename, Duration timeout) {
            this(filename, timeout, System.nanoTime() + timeout.toNanos());
        }

        Duration remaining() {
            long left = end - System.nanoTime();
            if (left < 1_000_000) {
                throw new IllegalStateException("Docling did not finish " + filename + " within " + timeout
                        + " (rag.parsing.timeout)");
            }
            return Duration.ofNanos(left);
        }
    }

    private RestClient http(Deadline deadline) {
        Duration left = deadline.remaining();
        JdkClientHttpRequestFactory rf = new JdkClientHttpRequestFactory(client);
        rf.setReadTimeout(left.compareTo(HTTP_TIMEOUT) < 0 ? left : HTTP_TIMEOUT);
        return RestClient.builder().baseUrl(baseUrl).requestFactory(rf).build();
    }

    private String submit(String filename, byte[] bytes, Deadline deadline) {
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("files", new ByteArrayResource(bytes) {
            @Override
            public String getFilename() {
                return filename;
            }
        });
        form.add("to_formats", "json");
        form.add("image_export_mode", "placeholder");
        form.add("table_mode", "accurate");
        form.add("do_ocr", String.valueOf(ocr));
        JsonNode task = http(deadline).post().uri("/v1/convert/file/async").contentType(MediaType.MULTIPART_FORM_DATA)
                .body(form).retrieve().body(JsonNode.class);
        return task.path("task_id").asString();
    }

    private JsonNode await(String taskId, String filename, Deadline deadline) {
        // The server may ignore ?wait= and answer at once, so the pause between polls is ours.
        for (long pause = 200; ; pause = Math.min(pause * 2, MAX_POLL_MILLIS)) {
            JsonNode task = http(deadline).get().uri("/v1/status/poll/{id}", taskId).retrieve().body(JsonNode.class);
            switch (task.path("task_status").asString("")) {
                case "success" -> {
                    return http(deadline).get().uri("/v1/result/{id}", taskId).retrieve().body(JsonNode.class);
                }
                case "failure" -> throw new UnsupportedDocumentException("Docling could not convert " + filename
                        + ": " + task.path("error_message").asString("unknown error"));
                default -> sleep(Math.min(pause, deadline.remaining().toMillis()));
            }
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for Docling", e);
        }
    }

    private static String firstError(JsonNode result) {
        return result.path("errors").path(0).path("error_message").asString("no details given");
    }

    /** Walks a DoclingDocument in reading order and cuts it at every heading and page. */
    private static final class Reader {

        private final JsonNode doc;
        private final List<ParsedSection> out = new ArrayList<>();
        private final TreeMap<Integer, String> headings = new TreeMap<>();
        private final StringBuilder text = new StringBuilder();
        private Integer page;
        /** The last heading, until text or a deeper heading follows it. */
        private Integer bareHeading;
        private Integer bareHeadingPage;

        Reader(JsonNode doc) {
            this.doc = doc;
        }

        List<ParsedSection> sections() {
            visitAll(doc.path("body").path("children"));
            flush();
            keepBareHeading();
            return out;
        }

        private void visitAll(JsonNode refs) {
            for (JsonNode ref : refs) {
                visit(resolve(ref));
            }
        }

        /** References are JSON pointers in a URI fragment: {@code #/texts/3}. */
        private JsonNode resolve(JsonNode ref) {
            return doc.at(ref.path("$ref").asString("").replaceFirst("^#", ""));
        }

        private void visit(JsonNode node) {
            if (!"body".equals(node.path("content_layer").asString("body"))) {
                return; // page headers, footers and other furniture
            }
            switch (node.path("label").asString("")) {
                case "title" -> heading(node, 0);
                case "section_header" -> heading(node, node.path("level").asInt(1));
                case "table", "document_index" -> {
                    node.path("captions").forEach(c -> add(node, resolve(c).path("text").asString("")));
                    add(node, table(node.path("data").path("grid")));
                    return; // its children are the captions and cells already written
                }
                case "inline" -> { // one paragraph cut into runs by its formatting; the runs carry their own spaces
                    add(resolve(node.path("children").path(0)), runs(node));
                    return;
                }
                default -> add(node, node.path("text").asString(""));
            }
            visitAll(node.path("children"));
        }

        private String runs(JsonNode node) {
            StringBuilder sb = new StringBuilder(node.path("text").asString(""));
            node.path("children").forEach(c -> sb.append(runs(resolve(c))));
            return sb.toString();
        }

        private void heading(JsonNode node, int level) {
            flush();
            if (bareHeading != null && level <= bareHeading) {
                keepBareHeading();
            }
            headings.tailMap(level, true).clear();
            headings.put(level, node.path("text").asString("").strip());
            bareHeading = level;
            bareHeadingPage = pageOf(node);
        }

        /** A heading with nothing under it is content too: a title slide, or a poster read by OCR. */
        private void keepBareHeading() {
            if (bareHeading != null && !headings.get(bareHeading).isEmpty()) {
                var above = headings.headMap(bareHeading).values();
                out.add(new ParsedSection(headings.get(bareHeading), bareHeadingPage,
                        above.isEmpty() ? null : String.join(" > ", above)));
            }
            bareHeading = null;
        }

        private static Integer pageOf(JsonNode node) {
            JsonNode number = node.path("prov").path(0).path("page_no");
            return number.isNumber() ? number.asInt() : null;
        }

        private void add(JsonNode node, String s) {
            if (s.isBlank()) {
                return;
            }
            bareHeading = null;
            Integer at = pageOf(node);
            if (at != null && !at.equals(page)) {
                flush();
                page = at;
            }
            text.append(text.isEmpty() ? "" : "\n\n").append(s.strip());
        }

        private void flush() {
            if (!text.isEmpty()) {
                String section = headings.isEmpty() ? null : String.join(" > ", headings.values());
                out.add(new ParsedSection(text.toString(), page, section));
                text.setLength(0);
            }
        }

        /**
         * Merged cells are repeated in the grid, so stacked header rows combine per column. A blank cell,
         * such as an empty corner, says nothing about whether its row is a header. When only some cells of a
         * leading row are marked, those name their columns and the others stay data.
         */
        private static String table(JsonNode grid) {
            Map<Integer, Set<String>> names = new TreeMap<>();
            List<List<String>> rows = new ArrayList<>();
            boolean inHeader = true;
            for (JsonNode row : grid) {
                List<String> cells = new ArrayList<>();
                List<String> marked = new ArrayList<>();
                for (JsonNode cell : row) {
                    boolean name = inHeader && cell.path("column_header").asBoolean(false);
                    String value = cell.path("text").asString("").strip();
                    marked.add(name ? value : "");
                    cells.add(name ? "" : value);
                }
                if (marked.stream().allMatch(String::isEmpty)) {
                    // A blank first row does not end the header.
                    inHeader &= cells.stream().allMatch(String::isEmpty);
                    rows.add(cells);
                    continue;
                }
                for (int i = 0; i < marked.size(); i++) {
                    names.computeIfAbsent(i, k -> new LinkedHashSet<>()).add(marked.get(i));
                }
                if (cells.stream().anyMatch(c -> !c.isEmpty())) {
                    rows.add(cells);
                }
            }
            return TableText.rows(names.values().stream().map(n -> String.join(" ", n)).toList(), rows);
        }
    }
}

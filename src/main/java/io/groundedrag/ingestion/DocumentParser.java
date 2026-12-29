package io.groundedrag.ingestion;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.ai.document.Document;
import org.springframework.ai.reader.pdf.PagePdfDocumentReader;
import org.springframework.ai.reader.tika.TikaDocumentReader;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;

/**
 * Turns bytes into sections with citation metadata.
 * Markdown: one section per heading. CSV and Markdown tables: one sentence per row ({@link TableText}).
 * PDF, Office, HTML and images go to the {@link DocumentConverter} (Docling) when one is configured.
 * Without it, PDF is read as plain text, one section per page, and the rest goes through Apache Tika:
 * enough for simple documents, but table structure is lost and scans have no text.
 */
public class DocumentParser {

    private static final Pattern MD_HEADING = Pattern.compile("(?m)^(#{1,6})\\s+(.+?)\\s*#*\\s*$");

    /** A fenced code block, up to its closing fence or the end of the text. */
    private static final Pattern MD_FENCE = Pattern.compile(
            "(?ms)^ {0,3}(`{3,}|~{3,})[^`\\n]*\\n.*?(?:^ {0,3}\\1[`~]*[ \\t]*$|\\z)");
    private static final Pattern MD_TABLE_RULE = Pattern.compile("\\|?\\s*:?-+:?\\s*(\\|\\s*:?-+:?\\s*)*\\|?");

    private static final Pattern MD_LIST_ITEM = Pattern.compile(" {0,3}([-*+]|\\d{1,9}[.)])\\s");

    private final Set<String> allowedExtensions;
    private final DocumentConverter converter;

    public DocumentParser(Set<String> allowedExtensions) {
        this(allowedExtensions, null);
    }

    /** @param converter may be null: every format is then read by the built-in readers */
    public DocumentParser(Set<String> allowedExtensions, DocumentConverter converter) {
        this.allowedExtensions = allowedExtensions;
        this.converter = converter;
    }

    public static String extension(String filename) {
        int dot = filename == null ? -1 : filename.lastIndexOf('.');
        return dot < 0 ? "" : filename.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    public void validate(String filename) {
        String ext = extension(filename);
        if (!allowedExtensions.contains(ext)) {
            throw new UnsupportedDocumentException(
                    "Unsupported file type '." + ext + "'. Allowed: " + allowedExtensions);
        }
    }

    public List<ParsedSection> parse(String filename, byte[] bytes) {
        validate(filename);
        String ext = extension(filename);
        boolean converted = converter != null && converter.supports(ext);
        List<ParsedSection> sections = converted ? converter.convert(filename, bytes) : switch (ext) {
            case "pdf" -> parsePdf(filename, bytes);
            case "md", "markdown" -> parseMarkdown(text(bytes));
            case "csv" -> parseCsv(text(bytes));
            case "txt" -> List.of(new ParsedSection(text(bytes), null, null));
            default -> parseWithTika(filename, bytes);
        };
        List<ParsedSection> nonEmpty = sections.stream().filter(s -> s.text() != null && !s.text().isBlank()).toList();
        if (nonEmpty.isEmpty()) {
            throw new UnsupportedDocumentException("No extractable text in " + filename
                    + (converted ? "" : " (scans and images need OCR: enable the docling profile)"));
        }
        return nonEmpty;
    }

    /** UTF-8 without the byte-order mark that Windows tools put in front. */
    static String text(byte[] bytes) {
        String s = new String(bytes, StandardCharsets.UTF_8);
        return s.startsWith("\uFEFF") ? s.substring(1) : s;
    }

    private static Resource resource(String filename, byte[] bytes) {
        return new ByteArrayResource(bytes) {
            @Override
            public String getFilename() {
                return filename;
            }
        };
    }

    private List<ParsedSection> parsePdf(String filename, byte[] bytes) {
        List<ParsedSection> out = new ArrayList<>();
        for (Document page : new PagePdfDocumentReader(resource(filename, bytes)).get()) {
            Object p = page.getMetadata().get(PagePdfDocumentReader.METADATA_START_PAGE_NUMBER);
            out.add(new ParsedSection(page.getText(), p instanceof Number n ? n.intValue() : null, null));
        }
        return out;
    }

    private List<ParsedSection> parseWithTika(String filename, byte[] bytes) {
        List<ParsedSection> out = new ArrayList<>();
        for (Document d : new TikaDocumentReader(resource(filename, bytes)).get()) {
            out.add(new ParsedSection(d.getText(), null, null));
        }
        return out;
    }

    private static List<ParsedSection> parseCsv(String text) {
        List<List<String>> rows = TableText.parseCsv(text);
        if (rows.size() < 2) {
            return List.of(new ParsedSection(text, null, null));
        }
        boolean header = TableText.looksLikeHeader(rows.get(0));
        return List.of(new ParsedSection(TableText.rows(header ? rows.get(0) : List.of(),
                header ? rows.subList(1, rows.size()) : rows), null, null));
    }

    /** Replaces pipe tables (a header line followed by a |---| line) with one sentence per row, outside code blocks. */
    static String expandMarkdownTables(String text) {
        StringBuilder out = new StringBuilder();
        Matcher fence = MD_FENCE.matcher(text);
        int start = 0;
        while (fence.find()) {
            out.append(expandTables(text.substring(start, fence.start()))).append(fence.group());
            start = fence.end();
        }
        return out.append(expandTables(text.substring(start))).toString();
    }

    private static String expandTables(String text) {
        List<String> lines = text.lines().toList();
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            boolean table = lines.get(i).contains("|") && i + 1 < lines.size() && lines.get(i + 1).contains("|")
                    && MD_TABLE_RULE.matcher(lines.get(i + 1).strip()).matches()
                    && !isIndentedCode(lines, i);
            if (!table) {
                out.append(lines.get(i)).append('\n');
                continue;
            }
            List<String> header = markdownCells(lines.get(i));
            List<List<String>> rows = new ArrayList<>();
            for (i += 2; i < lines.size() && lines.get(i).contains("|"); i++) {
                rows.add(markdownCells(lines.get(i)));
            }
            i--;
            out.append('\n').append(TableText.rows(header, rows)).append("\n\n");
        }
        return out.toString();
    }

    /** Four spaces or a tab make a code block, except below a list item, whose content is indented as well. */
    private static boolean isIndentedCode(List<String> lines, int at) {
        int i = at;
        while (i >= 0 && (lines.get(i).isBlank() || lines.get(i).startsWith("    ") || lines.get(i).startsWith("\t"))) {
            i--;
        }
        return i < at && (i < 0 || !MD_LIST_ITEM.matcher(lines.get(i)).lookingAt());
    }

    private static List<String> markdownCells(String line) {
        String inner = line.strip().replaceFirst("^\\|", "").replaceFirst("(?<!\\\\)\\|$", "");
        return Pattern.compile("(?<!\\\\)\\|").splitAsStream(inner).map(c -> c.strip().replace("\\|", "|")).toList();
    }

    static List<ParsedSection> parseMarkdown(String text) {
        List<ParsedSection> out = new ArrayList<>();
        List<MatchResult> code = MD_FENCE.matcher(text).results().toList();
        Matcher m = MD_HEADING.matcher(text);
        int start = 0;
        String heading = null;
        while (m.find()) {
            int at = m.start();
            if (code.stream().anyMatch(c -> c.start() <= at && at < c.end())) {
                continue; // a comment in a code sample
            }
            addIfText(out, text.substring(start, m.start()), heading);
            heading = m.group(2).trim();
            start = m.end();
        }
        addIfText(out, text.substring(start), heading);
        return out;
    }

    private static void addIfText(List<ParsedSection> out, String body, String heading) {
        if (!body.isBlank()) {
            out.add(new ParsedSection(expandMarkdownTables(body).strip(), null, heading));
        }
    }
}

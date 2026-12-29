package io.groundedrag.ingestion;

import java.util.ArrayList;
import java.util.List;

/**
 * Writes a table as one self-contained sentence per row:
 * {@code Region: Tokyo; Tier: Gold; Hotel limit (USD): 350.}
 *
 * <p>Chunking cuts a table between rows, and a row without its header ("Tokyo Gold 350 95") can
 * neither be found nor understood. Repeating the column names in every row costs some tokens and
 * makes each one searchable, quotable and safe to cut anywhere.
 */
final class TableText {

    private TableText() {
    }

    /** Rows are separated by blank lines, which the chunker treats as sentence boundaries. */
    static String rows(List<String> header, List<List<String>> rows) {
        List<String> out = new ArrayList<>();
        for (List<String> row : rows) {
            List<String> cells = new ArrayList<>();
            for (int i = 0; i < row.size(); i++) {
                String value = clean(row.get(i));
                String name = i < header.size() ? clean(header.get(i)) : "";
                if (!value.isEmpty()) {
                    cells.add(name.isEmpty() ? value : name + ": " + value);
                }
            }
            if (!cells.isEmpty()) {
                String line = String.join("; ", cells);
                out.add(line.matches(".*[.!?]") ? line : line + ".");
            }
        }
        if (out.isEmpty()) { // only column names: still content, and possibly all the document has
            List<String> names = header.stream().map(TableText::clean).filter(n -> !n.isEmpty()).toList();
            return names.isEmpty() ? "" : String.join("; ", names) + ".";
        }
        return String.join("\n\n", out);
    }

    /**
     * One line, and no sentence break inside a cell: a no-break space after "St." keeps "St. Louis" and
     * the rest of its row together wherever text is cut into sentences. The same after a semicolon, so
     * that "; " always separates two cells.
     */
    private static String clean(String cell) {
        return cell == null ? "" : cell.replaceAll("\\s+", " ").strip().replaceAll("(?<=[.!?;]) ", "\u00A0");
    }

    /**
     * CSV has no marker for a header. A figure in the first record means it is data ("Tokyo,350"), except
     * for a year, which is a common column name. A headerless file with only words can't be recognised.
     */
    static boolean looksLikeHeader(List<String> first) {
        return first.stream().map(String::strip)
                .noneMatch(c -> c.matches("[-+]?[\\p{Sc}]?\\d[\\d.,]*\\s?[%\\p{Sc}]?") && !c.matches("(19|20)\\d\\d"));
    }

    /** RFC 4180 CSV; the delimiter is whichever of comma, semicolon and tab the first record uses most. */
    static List<List<String>> parseCsv(String csv) {
        String text = csv.startsWith("\uFEFF") ? csv.substring(1) : csv;
        char delimiter = ',';
        for (char c : new char[] {';', '\t'}) {
            if (countInFirstRecord(text, c) > countInFirstRecord(text, delimiter)) {
                delimiter = c;
            }
        }
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quoted) {
                if (c != '"') {
                    cell.append(c);
                } else if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                    cell.append('"');
                    i++;
                } else {
                    quoted = false;
                }
            } else if (c == '"' && cell.isEmpty()) {
                quoted = true;
            } else if (c == delimiter) {
                row.add(cell.toString());
                cell.setLength(0);
            } else if (c == '\n') {
                row.add(cell.toString());
                cell.setLength(0);
                rows.add(row);
                row = new ArrayList<>();
            } else if (c != '\r') {
                cell.append(c);
            }
        }
        if (!cell.isEmpty() || !row.isEmpty()) {
            row.add(cell.toString());
            rows.add(row);
        }
        return rows;
    }

    /** Quoted cells may contain delimiters and line breaks; neither counts. */
    private static int countInFirstRecord(String s, char delimiter) {
        int count = 0;
        boolean quoted = false;
        for (int i = 0; i < s.length() && (quoted || s.charAt(i) != '\n'); i++) {
            char c = s.charAt(i);
            if (c == '"') {
                quoted = !quoted;
            } else if (c == delimiter && !quoted) {
                count++;
            }
        }
        return count;
    }
}

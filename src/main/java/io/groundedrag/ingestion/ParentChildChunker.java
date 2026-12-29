package io.groundedrag.ingestion;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

import org.springframework.ai.tokenizer.TokenCountEstimator;

/**
 * Small-to-big chunking. Children (~180 tokens) are embedded because small passages give sharp
 * similarity scores; parents (~700 tokens) are what the LLM reads, because small passages lose the
 * surrounding context needed to answer.
 *
 * <p>Boundaries follow sentences, parents never cross a page or section (so a citation's page
 * number is always right), and adjacent children overlap by a few sentences.
 */
public class ParentChildChunker {

    private static final Pattern SENTENCE_BREAK = Pattern.compile("(?<=[.!?])\\s+(?=[\\p{Lu}\\d\"'(\\[])|\\n\\s*\\n");

    public record Piece(String parentText, List<String> children, Integer page, String section) {
    }

    private final TokenCountEstimator tokens;
    private final int parentTokens;
    private final int childTokens;
    private final int overlapTokens;

    public ParentChildChunker(TokenCountEstimator tokens, int parentTokens, int childTokens, int overlapTokens) {
        if (childTokens > parentTokens || overlapTokens >= childTokens) {
            throw new IllegalArgumentException("Need overlap < child <= parent tokens");
        }
        this.tokens = tokens;
        this.parentTokens = parentTokens;
        this.childTokens = childTokens;
        this.overlapTokens = overlapTokens;
    }

    public List<Piece> chunk(List<ParsedSection> sections) {
        List<Piece> out = new ArrayList<>();
        for (ParsedSection section : sections) {
            for (List<String> parent : pack(sentences(section.text()), parentTokens, 0)) {
                List<String> children = pack(parent, childTokens, overlapTokens).stream()
                        .map(s -> String.join(" ", s)).toList();
                out.add(new Piece(String.join(" ", parent), children, section.page(), section.section()));
            }
        }
        return out;
    }

    /** Sentences, with any single sentence longer than a child split on word boundaries. */
    List<String> sentences(String text) {
        List<String> out = new ArrayList<>();
        for (String raw : SENTENCE_BREAK.split(text.strip())) {
            String s = raw.replaceAll("\\s+", " ").strip();
            if (s.isEmpty()) {
                continue;
            }
            if (tokens.estimate(s) <= childTokens) {
                out.add(s);
                continue;
            }
            String[] cells = s.split("; ");
            if (isTableRow(cells)) {
                splitRow(cells, out);
            } else {
                splitWords(s, out);
            }
        }
        return out;
    }

    /** "Name: value; Name: value", as TableText writes a row. The first cell may have no name. */
    private static boolean isTableRow(String[] cells) {
        return cells.length > 1 && Arrays.stream(cells).skip(1).allMatch(c -> c.contains(": "));
    }

    /**
     * A row too long for one child is cut between cells, and every part starts with the cells that name
     * the row. Nothing marks those, so they are taken to be the first cell and the short text cells after it,
     * up to the first figure: "Region: Tokyo; Tier: Gold" in front of "Hotel limit: 350".
     */
    private void splitRow(String[] cells, List<String> out) {
        String key = cells[0];
        int next = 1;
        while (next < cells.length && cells[next].chars().noneMatch(Character::isDigit)
                && tokens.estimate(key + "; " + cells[next]) <= childTokens / 3) {
            key += "; " + cells[next++];
        }
        if (tokens.estimate(key) > childTokens / 2) {
            splitWords(String.join("; ", cells), out);
            return;
        }
        String part = key;
        for (; next < cells.length; next++) {
            String cell = cells[next];
            if (tokens.estimate(part + "; " + cell) <= childTokens) {
                part += "; " + cell;
                continue;
            }
            if (!part.equals(key)) {
                out.add(part + ".");
            }
            part = key + "; " + cell;
            if (tokens.estimate(part) > childTokens) {
                part = splitCell(key, cell, out);
            }
        }
        if (!part.equals(key)) {
            out.add(part);
        }
    }

    /** Cuts one long value into parts that each repeat the row's key and the column's name; returns the last. */
    private String splitCell(String key, String cell, List<String> out) {
        int value = cell.indexOf(": ") + 2;
        String start = key + "; " + cell.substring(0, value);
        StringBuilder buf = new StringBuilder(start);
        for (String word : cell.substring(value).split("[ \u00A0]")) {
            if (buf.length() > start.length() && tokens.estimate(buf + " " + word) > childTokens) {
                out.add(buf.toString());
                buf = new StringBuilder(start);
            }
            buf.append(buf.length() == start.length() ? "" : " ").append(word);
        }
        return buf.toString();
    }

    private void splitWords(String s, List<String> out) {
        StringBuilder buf = new StringBuilder();
        for (String word : s.split("[ \u00A0]")) {
            if (buf.length() > 0 && tokens.estimate(buf + " " + word) > childTokens) {
                out.add(buf.toString());
                buf.setLength(0);
            }
            buf.append(buf.length() == 0 ? "" : " ").append(word);
        }
        if (buf.length() > 0) {
            out.add(buf.toString());
        }
    }

    /** Greedy packing of sentences into groups of at most {@code limit} tokens, with sentence overlap. */
    private List<List<String>> pack(List<String> sentences, int limit, int overlap) {
        List<List<String>> groups = new ArrayList<>();
        List<String> current = new ArrayList<>();
        int currentTokens = 0;
        for (String s : sentences) {
            int t = tokens.estimate(s);
            if (!current.isEmpty() && currentTokens + t > limit) {
                groups.add(current);
                List<String> carry = new ArrayList<>();
                int carryTokens = 0;
                for (int i = current.size() - 1; i >= 0 && overlap > 0; i--) {
                    int ct = tokens.estimate(current.get(i));
                    if (carryTokens + ct > overlap || carryTokens + ct + t > limit) {
                        break;
                    }
                    carry.add(0, current.get(i));
                    carryTokens += ct;
                }
                current = carry;
                currentTokens = carryTokens;
            }
            current.add(s);
            currentTokens += t;
        }
        if (!current.isEmpty()) {
            groups.add(current);
        }
        return groups;
    }
}

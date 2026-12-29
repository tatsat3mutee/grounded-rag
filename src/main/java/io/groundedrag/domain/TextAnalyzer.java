package io.groundedrag.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The single tokenizer shared by the in-memory BM25, the hashing embedder, evidence coverage and the
 * extractive generator. (Postgres has its own in V3, search_vector, because it stems in the database.)
 */
public final class TextAnalyzer {

    private static final Pattern TOKEN = Pattern.compile("[\\p{L}\\p{N}][\\p{L}\\p{N}_'-]*");

    public static final Set<String> STOPWORDS = Set.of(
            "a", "an", "and", "are", "as", "at", "be", "but", "by", "can", "do", "does", "for", "from",
            "has", "have", "how", "i", "if", "in", "into", "is", "it", "its", "me", "my", "no", "not", "of",
            "on", "or", "our", "so", "that", "the", "their", "them", "then", "there", "these", "they",
            "this", "to", "was", "we", "were", "what", "when", "where", "which", "who", "why", "will",
            "with", "you", "your", "should", "would", "could", "about", "tell", "please", "any", "all",
            // Question fillers: they carry no topic, so they must not count as unmatched evidence.
            "much", "many", "long", "often", "get", "got", "need", "want", "did", "also", "someone", "anyone",
            "like", "able");

    private TextAnalyzer() {
    }

    /** Lower-cased content terms with stopwords removed and a light plural strip. */
    public static List<String> terms(String text) {
        return terms(text, false);
    }

    private static List<String> terms(String text, boolean keepDigits) {
        List<String> out = new ArrayList<>();
        if (text == null) {
            return out;
        }
        Matcher m = TOKEN.matcher(text.toLowerCase(Locale.ROOT));
        while (m.find()) {
            String t = m.group().replaceAll("'s$", "").replace("'", "");
            if (t.length() < 2 && !(keepDigits && Character.isDigit(t.charAt(0))) || STOPWORDS.contains(t)) {
                continue;
            }
            out.add(stem(t));
        }
        return out;
    }

    /** Terms for the keyword index: hyphenated words are split, so "4291" and "NW 4291" find "NW-4291". Single digits stay: they tell NW-1 from NW-2. */
    public static List<String> searchTerms(String text) {
        return terms(text == null ? null : text.replace('-', ' ').replace('/', ' '), true);
    }

    /**
     * True if the parts of a hyphenated term stand next to each other in the text, so "NW 4291" mentions
     * "nw-4291". Every part counts, also stopwords and single characters: IN-4291 is not NW-4291.
     */
    public static boolean mentions(String text, String hyphenated) {
        return hyphenated.indexOf('-') > 0 && parts(text).contains(parts(hyphenated));
    }

    private static String parts(String text) {
        StringBuilder sb = new StringBuilder(" ");
        Matcher m = TOKEN.matcher(text.toLowerCase(Locale.ROOT).replace('-', ' ').replace('/', ' '));
        while (m.find()) {
            sb.append(stem(m.group().replaceAll("'s$", "").replace("'", ""))).append(' ');
        }
        return sb.toString();
    }

    /** Deliberately tiny stemmer: enough to match "refunds" with "refund" without a dependency. */
    static String stem(String t) {
        if (t.length() > 4 && t.endsWith("ies")) {
            return t.substring(0, t.length() - 3) + "y";
        }
        if (t.length() > 3 && t.endsWith("s") && !t.endsWith("ss") && !t.endsWith("us")) {
            return t.substring(0, t.length() - 1);
        }
        return t;
    }

    public static double jaccard(Set<String> a, Set<String> b) {
        if (a.isEmpty() && b.isEmpty()) {
            return 1.0;
        }
        int inter = 0;
        for (String s : a) {
            if (b.contains(s)) {
                inter++;
            }
        }
        return (double) inter / (a.size() + b.size() - inter);
    }

    public static double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) {
            return 0.0;
        }
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        if (na == 0 || nb == 0) {
            return 0.0;
        }
        return dot / (Math.sqrt(na) * Math.sqrt(nb));
    }
}

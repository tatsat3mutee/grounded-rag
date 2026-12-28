package io.groundedrag.domain;

/**
 * Where a passage comes from, as text: {@code leave-policy.md > Parental leave}. A child chunk like
 * "It is 30 days." says nothing about its topic, so everything that judges relevance (embedding,
 * keyword index, cross-encoder, evidence coverage) sees this header in front of the passage. The
 * stored text stays clean, and so do citations.
 */
public final class ContextualHeader {

    private ContextualHeader() {
    }

    public static String prepend(String sourceName, String section, String text) {
        return sourceName + (section == null ? "" : " > " + section) + "\n" + text;
    }

    /** Header and text with the file name in words: "parental-leave.pdf" is searched as "parental leave". */
    public static String searchText(String sourceName, String section, String text) {
        String name = sourceName.replaceFirst("\\.[^.]*$", "").replaceAll("[._]", " ");
        return name + "\n" + (section == null ? "" : section + "\n") + text;
    }
}

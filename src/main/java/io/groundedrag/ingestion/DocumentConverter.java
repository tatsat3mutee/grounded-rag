package io.groundedrag.ingestion;

import java.util.List;

/** An external document-understanding service that takes over the formats it supports. */
public interface DocumentConverter {

    boolean supports(String extension);

    /** Sections in reading order. Throws when the document cannot be converted; never returns partial guesses. */
    List<ParsedSection> convert(String filename, byte[] bytes);
}

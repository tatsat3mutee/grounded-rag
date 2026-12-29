# 0014: Docling for document understanding, with no silent fallback

## Context
PDFBox and Tika read a file's text layer. They lose table structure (a price ends up far from its
plan), guess reading order in multi-column pages, find no headings in PDFs, and return nothing for
a scan. A retriever can't recover what the parser dropped.

## Decision
The `docling` profile sends PDF, Office files and images to Docling Serve (open source, started at IBM,
MIT) as a separate container. We read its structured `DoclingDocument` JSON, not its Markdown, because the JSON
keeps page numbers, and citations need them. Tables are written as one sentence per row with the
column names repeated, so a row survives chunking and matches "surcharge in Mumbai" on its own.
The same rendering applies to Markdown tables and CSV in every profile.
CSV has no header marker: a first record that contains a figure (other than a year) is read as data. A headerless file
with only words in its first record is not recognised, so give such files a header row.

The built-in parser stays the default, so the project still runs with no infrastructure. Markdown,
text and CSV never go to Docling: they already have their structure.

**If Docling fails, or converts only part of the document, the document fails**, with the reason in its status, and the previous version keeps
serving. Falling back to the plain parser would index a worse version of the document, and nobody
would know why its tables can't be found.

## Alternatives
- **Unstructured, LlamaParse or a cloud document API.** Weaker open-source table handling, or
  documents leave the network.
- **A vision model per page.** Better on some charts, but costs a model call per page and can invent text.
- **Docling in-process.** It is Python; a service also isolates its memory use and can have a GPU.

## Consequences
- Conversions are slow on a CPU (seconds per page with OCR), so the client uses Docling's
  asynchronous API and polls. Ingestion was already asynchronous.
- The container image is several GB.
- `DoclingLiveTest` runs in CI against the real service: a PDF table, a scan and a Word table.
  The unit tests replay recorded responses.
- Row sentences repeat the column names, so a table takes more tokens than its Markdown form.

package io.groundedrag.store;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Objects;
import java.util.UUID;
import java.util.function.UnaryOperator;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/**
 * The heading and file name on a chunk used to be stored without PII redaction. V3 puts them into the
 * keyword index, so they are redacted first, with the same rules as new uploads. In Java because those rules are (Luhn check,
 * and the setting that turns redaction off). Vectors made from the old text stay as they are until the
 * document is deleted and uploaded again (the same file alone counts as a duplicate).
 */
public class V2_1__Redact_chunk_metadata extends BaseJavaMigration {

    private static final int BATCH = 1_000;

    private final UnaryOperator<String> redact;

    public V2_1__Redact_chunk_metadata(UnaryOperator<String> redact) {
        this.redact = redact;
    }

    @Override
    public void migrate(Context context) throws Exception {
        // Fetch and write in batches: the table may be far larger than the heap.
        try (Statement read = context.getConnection().createStatement();
                PreparedStatement write = context.getConnection().prepareStatement(
                        "UPDATE chunks SET source_name = ?, section = ? WHERE id = ?")) {
            read.setFetchSize(BATCH);
            int pending = 0;
            try (ResultSet rows = read.executeQuery("SELECT id, source_name, section FROM chunks")) {
                while (rows.next()) {
                    String name = rows.getString(2);
                    String section = rows.getString(3);
                    String cleanName = redact.apply(name);
                    String cleanSection = section == null ? null : redact.apply(section);
                    if (cleanName.equals(name) && Objects.equals(cleanSection, section)) {
                        continue;
                    }
                    write.setString(1, cleanName);
                    write.setString(2, cleanSection);
                    write.setObject(3, rows.getObject(1, UUID.class));
                    write.addBatch();
                    if (++pending == BATCH) {
                        write.executeBatch();
                        pending = 0;
                    }
                }
            }
            write.executeBatch();
        }
    }
}

package io.groundedrag.store;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;
import java.util.function.UnaryOperator;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/**
 * Headings used to be stored without PII redaction. V3 puts them into the keyword index, so they are
 * redacted first, with the same rules as new uploads. In Java because those rules are (Luhn check,
 * and the setting that turns redaction off). Vectors made from an old heading stay as they are until the
 * document is uploaded again.
 */
public class V2_1__Redact_stored_headings extends BaseJavaMigration {

    private final UnaryOperator<String> redact;

    public V2_1__Redact_stored_headings(UnaryOperator<String> redact) {
        this.redact = redact;
    }

    @Override
    public void migrate(Context context) throws Exception {
        try (Statement read = context.getConnection().createStatement();
                ResultSet rows = read.executeQuery("SELECT id, section FROM chunks WHERE section IS NOT NULL");
                PreparedStatement write = context.getConnection().prepareStatement(
                        "UPDATE chunks SET section = ? WHERE id = ?")) {
            while (rows.next()) {
                String section = rows.getString(2);
                String clean = redact.apply(section);
                if (!clean.equals(section)) {
                    write.setString(1, clean);
                    write.setObject(2, rows.getObject(1, UUID.class));
                    write.addBatch();
                }
            }
            write.executeBatch();
        }
    }
}

package dev.marregui.cdb.internal.store;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A JSON schema and its validation state travel with the table through Parquet detach, attach and reopen.
class JsonSchemaParquetTest {

    private static final String SCHEMA = """
            {"type":"object","required":["rpm"],"properties":{"rpm":{"type":"number","minimum":0}}}
            """.strip();
    private static final String SET = "ALTER TABLE readings ALTER COLUMN doc SET SCHEMA (" + SCHEMA + ')';
    private static final String VALIDATE = "ALTER TABLE readings ALTER COLUMN doc VALIDATE SCHEMA";
    private static final String DETACH = "ALTER TABLE readings DETACH PARTITION LIST '2026-06-01' TO PARQUET";
    private static final String ATTACH = "ALTER TABLE readings ATTACH PARTITION LIST '2026-06-01'";
    private static final String VALID = "{ \"rpm\": 2.00 }";
    private static final String INVALID = "{ \"rpm\": -1 }";
    private static final String LEGACY = "{\"type\":\"object\"}";

    /// SHOW CREATE carries the same checked schema through detach, attached recovery and reopen.
    @Test
    void detachAndReattachKeepTheSchemaAndDocumentAcrossRestarts(@TempDir final Path root) {
        final String schema;
        try (final Cdb cdb = openTable(root, SCHEMA)) {
            cdb.run(insert(0, VALID));
            schema = definition(cdb);
            assertThat(schema).contains(SCHEMA);
            detach(cdb);
            assertThat(definition(cdb)).isEqualTo(schema);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(definition(cdb)).isEqualTo(schema);
            assertThat(cdb.run(ATTACH).updateCount()).isEqualTo(1L);
            assertThat(definition(cdb)).isEqualTo(schema);
            assertThat(cdb.run("SELECT doc FROM readings").getText(0, 0)).isEqualTo(VALID);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(definition(cdb)).isEqualTo(schema);
            assertThat(cdb.run("SELECT doc FROM readings").getText(0, 0)).isEqualTo(VALID);
            assertThatThrownBy(() -> cdb.run(insert(1, INVALID)))
                    .isInstanceOf(CdbException.class).hasMessageContaining("$/rpm: fails minimum");
        }
    }

    /// Schema DDL needs every partition attached, and checked DDL then sees the historical row.
    @ParameterizedTest
    @EnumSource(Change.class)
    void schemaDdlRequiresAnAttachedTable(final Change change, @TempDir final Path root) {
        try (final Cdb cdb = openTable(root, LEGACY)) {
            cdb.run(insert(0, VALID));
            cdb.run(insert(1, INVALID));
            if (change == Change.VALIDATE_EXISTING) {
                cdb.run(SET + " FOR NEW WRITES");
            }
            final String before = definition(cdb);
            detach(cdb);
            assertThatThrownBy(() -> cdb.run(change.sql))
                    .isInstanceOf(CdbException.class)
                    .hasMessageContaining("refuse column change with detached partitions");
            assertThat(definition(cdb)).isEqualTo(before);
            assertThat(visible(cdb)).isZero();
            assertThat(cdb.run(ATTACH).updateCount()).isEqualTo(1L);
            assertThat(definition(cdb)).isEqualTo(before);
            final CdbResult rows = cdb.run("SELECT doc FROM readings ORDER BY ts");
            assertThat(rows.rowCount()).isEqualTo(2);
            assertThat(rows.getText(0, 0)).isEqualTo(VALID);
            assertThat(rows.getText(1, 0)).isEqualTo(INVALID);
            if (change.checked) {
                assertThatThrownBy(() -> cdb.run(change.sql))
                        .isInstanceOf(CdbException.class).hasMessageContaining("$/rpm: fails minimum");
                assertThat(definition(cdb)).isEqualTo(before);
                assertThat(cdb.run("""
                        UPDATE readings SET doc = '{"rpm":0}' WHERE ts = '2026-06-01T10:00:01Z'
                        """).updateCount()).isEqualTo(1L);
            }
            assertThat(cdb.run(change.sql).updateCount()).isZero();
            assertThat(definition(cdb)).isNotEqualTo(before);
            assertThat(definition(cdb).contains(SCHEMA)).isEqualTo(change != Change.DROP);
            assertThat(definition(cdb).contains("FOR NEW WRITES")).isEqualTo(change == Change.STAGE);
            assertThat(visible(cdb)).isEqualTo(2L);
        }
    }

    /// Membership refuses either document in an archived range. An attached range still checks the schema.
    @Test
    void detachedRangeRefusalDoesNotDisableSchemaChecksOutsideIt(@TempDir final Path root) {
        try (final Cdb cdb = openTable(root, SCHEMA)) {
            cdb.run(insert(0, VALID));
            detach(cdb);
            assertThatThrownBy(() -> cdb.run(insert(1, INVALID)))
                    .isInstanceOf(CdbException.class).hasMessageContaining("refuse row in detached partition");
            assertThatThrownBy(() -> cdb.run(insert(1, VALID)))
                    .isInstanceOf(CdbException.class).hasMessageContaining("refuse row in detached partition");
            assertThatThrownBy(() -> cdb.run("INSERT INTO readings VALUES ('2026-06-02T10:00:00Z', '" + INVALID + "')"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("$/rpm: fails minimum");
            assertThat(visible(cdb)).isZero();
            assertThat(cdb.run(ATTACH).updateCount()).isEqualTo(1L);
            assertThat(visible(cdb)).isEqualTo(1L);
        }
    }

    private static Cdb openTable(final Path root, final String schema) {
        final Cdb cdb = Cdb.open(root);
        try {
            cdb.run("CREATE TABLE readings (ts TIMESTAMP DESIGNATED PARTITION BY DAY, doc JSON SCHEMA (" + schema
                    + "))");
            return cdb;
        } catch (final RuntimeException | Error failure) {
            try {
                cdb.close();
            } catch (final RuntimeException | Error closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    private static String definition(final Cdb cdb) {
        return cdb.run("SHOW CREATE TABLE readings").getText(0, 0);
    }

    private static void detach(final Cdb cdb) {
        assertThat(cdb.run(DETACH).updateCount()).isEqualTo(1L);
        assertThat(cdb.run("SELECT count() FROM table_partitions('readings') WHERE format = 'parquet'")
                .getLong(0, 0)).isEqualTo(1L);
        assertThat(visible(cdb)).isZero();
    }

    private static long visible(final Cdb cdb) {
        return cdb.run("SELECT count() FROM readings").getLong(0, 0);
    }

    private static String insert(final int seconds, final String doc) {
        return "INSERT INTO readings VALUES ('2026-06-01T10:00:0" + seconds + "Z', '" + doc + "')";
    }

    /// The schema DDL forms and whether they scan existing documents.
    enum Change {

        SET_CHECKED(SET, true),
        STAGE(SET + " FOR NEW WRITES", false),
        VALIDATE_EXISTING(VALIDATE, true),
        DROP("ALTER TABLE readings ALTER COLUMN doc DROP SCHEMA", false);

        private final String sql;
        private final boolean checked;

        Change(final String sql, final boolean checked) {
            this.sql = sql;
            this.checked = checked;
        }
    }
}

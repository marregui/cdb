package dev.marregui.cdb.internal.server.wire;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;

import static org.assertj.core.api.Assertions.assertThat;

/// `information_schema.columns` and the wire agree: a column's `data_type` is PostgreSQL's name for the OID the wire
/// describes the column as, for every cdb type.
class PgTypesInformationSchemaTest {

    /// PostgreSQL's `information_schema` name of each OID the wire can send (PostgreSQL's `pg_type` and
    /// `format_type`); an array's is `ARRAY`, whatever its elements.
    private static final Map<Integer, String> POSTGRES_NAMES = Map.ofEntries(
            Map.entry(PgTypes.BOOL, "boolean"),
            Map.entry(PgTypes.INT8, "bigint"),
            Map.entry(PgTypes.FLOAT8, "double precision"),
            Map.entry(PgTypes.TIMESTAMP, "timestamp without time zone"),
            Map.entry(PgTypes.VARCHAR, "character varying"),
            Map.entry(PgTypes.TEXT, "text"),
            Map.entry(PgTypes.JSON, "json"),
            Map.entry(PgTypes.UUID_OID, "uuid"),
            Map.entry(PgTypes.BYTEA, "bytea"),
            Map.entry(PgTypes.INT8_ARRAY, "ARRAY"),
            Map.entry(PgTypes.FLOAT8_ARRAY, "ARRAY"));

    @TempDir
    private Path root;

    /// One column of each cdb type: the view's `data_type` is the name of the OID `PgTypes` sends it as.
    @Test
    void everyTypesDataTypeNamesTheOidTheWireSends() {
        try (final Cdb cdb = Cdb.open(root)) {
            final StringBuilder ddl = new StringBuilder("CREATE TABLE t (ts TIMESTAMP");
            for (final CdbType type : CdbType.values()) {
                ddl.append(", c_").append(type.name().toLowerCase(Locale.ROOT)).append(' ')
                        .append(type.sqlName());
            }
            cdb.run(ddl.append(") TIMESTAMP(ts)").toString());
            for (final CdbType type : CdbType.values()) {
                final CdbResult row = cdb.run("SELECT data_type FROM information_schema.columns WHERE column_name = 'c_"
                        + type.name().toLowerCase(Locale.ROOT) + "'");
                assertThat(row.rowCount()).as("the column of %s", type).isEqualTo(1);
                assertThat(row.getText(0, 0)).as("the data_type of %s", type)
                        .isEqualTo(POSTGRES_NAMES.get(PgTypes.oid(type)));
            }
        }
    }
}

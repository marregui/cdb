package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.Cdb;

import static org.assertj.core.api.Assertions.assertThat;

/// An `UPDATE` writes every row of the partitions it changes again: a column of any type keeps the values of the rows
/// it does not match, NULL among them, and takes the new value in the one it does.
class UpdateTypesTest {

    /// The matched row has the new value, the one after it its own, and the last stays NULL.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "UUID     | '11111111-2222-3333-4444-555555555555'::UUID | 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee'::UUID",
            "UUID     | '11111111-2222-3333-4444-555555555555'::UUID | 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee'",
            "BINARY   | '\\x0102'::BINARY                            | '\\xff'::BINARY",
            "LONG[]   | ARRAY[1, 2]::LONG[]                          | ARRAY[7]::LONG[]",
            "DOUBLE[] | ARRAY[1.5, 2.5]                              | ARRAY[7.5]",
            "BOOLEAN  | true                                         | false",
            "JSON     | '{\"a\":1}'                                  | '{\"a\":2}'",
            "DOUBLE   | 1.5                                          | 2"
    })
    void rowsKeepTheirValuesAndTakeTheNewOne(
            final String type,
            final String before,
            final String after,
            @TempDir final Path root
    ) {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, n LONG, v " + type + ") TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 1, " + before + "), ('2026-11-10T02:00:00Z', 2, "
                    + before + "), ('2026-11-10T03:00:00Z', 3, NULL)");
            assertThat(cdb.run("UPDATE t SET v = " + after + " WHERE n = 1").updateCount()).isEqualTo(1);
            final String select = "SELECT v::VARCHAR FROM t WHERE n = ";
            cdb.run("CREATE TABLE e (v " + type + ')');
            cdb.run("INSERT INTO e VALUES (" + after + ')');
            assertThat(SqlRows.rows(cdb.run(select + 1))).isEqualTo(SqlRows.rows(cdb.run("SELECT v::VARCHAR FROM e")));
            cdb.run("INSERT INTO e VALUES (" + before + ')');
            assertThat(SqlRows.rows(cdb.run(select + 2)))
                    .isEqualTo(SqlRows.rows(cdb.run("SELECT v::VARCHAR FROM e")).subList(1, 2))
                    .isNotEqualTo(SqlRows.rows(cdb.run(select + 1)));
            assertThat(SqlRows.rows(cdb.run(select + 3))).containsExactly("");
        }
    }
}

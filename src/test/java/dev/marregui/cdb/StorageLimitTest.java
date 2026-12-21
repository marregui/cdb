package dev.marregui.cdb;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.store.StoreOptions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// `--storage-limit` as the server reads it, and `SHOW STORAGE` through SQL: one row per table, then the root's,
/// each with the limit and the free space; and an INSERT over the limit refused with the reason.
class StorageLimitTest {

    @TempDir
    private Path root;

    /// A size is bytes or a number of K, M, G or T, powers of 1024; none means no limit; zero, a negative, a word and
    /// an overflow are refused.
    @Test
    void theOptionTakesBytesOrAUnit() {
        assertThat(limit()).isZero();
        assertThat(limit("--storage-limit", "4096")).isEqualTo(4_096L);
        assertThat(limit("--storage-limit", "10k")).isEqualTo(10L << 10);
        assertThat(limit("--storage-limit", "512M")).isEqualTo(512L << 20);
        assertThat(limit("--storage-limit", "10G")).isEqualTo(10L << 30);
        assertThat(limit("--storage-limit", "2T")).isEqualTo(2L << 40);
        for (final String refused : new String[] {"0", "-1G", "ten", "G", "9000000T"}) {
            assertThatThrownBy(() -> limit("--storage-limit", refused)).as(refused)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    /// SHOW STORAGE lists each table by name, then the root with a NULL name and a total no smaller than the tables';
    /// every row carries the limit and the free space. Past the limit an INSERT is refused, and SHOW STORAGE and
    /// SELECT still answer.
    @Test
    void showStorageListsTablesThenTheRootAndALimitRefusesRows() {
        try (Cdb cdb = Cdb.open(root, new StoreOptions(0L, 1L << 20))) {
            cdb.run("CREATE TABLE b (ts TIMESTAMP, v DOUBLE) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("CREATE TABLE a (ts TIMESTAMP, v DOUBLE) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO a SELECT timestamp_sequence('2026-01-01', 1000000), rnd_double()"
                    + " FROM long_sequence(1000)");
            final CdbResult storage = cdb.run("SHOW STORAGE");
            assertThat(storage.rowCount()).isEqualTo(3);
            assertThat(storage.getText(0, 0)).isEqualTo("a");
            assertThat(storage.getText(1, 0)).isEqualTo("b");
            assertThat(storage.isNull(2, 0)).isTrue();
            assertThat(storage.getLong(0, 4)).isPositive();
            assertThat(storage.getLong(2, 4)).isGreaterThanOrEqualTo(storage.getLong(0, 4) + storage.getLong(1, 4));
            for (int row = 0; row < 3; row++) {
                assertThat(storage.getLong(row, 1) + storage.getLong(row, 2) + storage.getLong(row, 3))
                        .isEqualTo(storage.getLong(row, 4));
                assertThat(storage.getLong(row, 5)).isEqualTo(1L << 20);
                assertThat(storage.getLong(row, 6)).isPositive();
            }
            assertThatThrownBy(() -> cdb.run("INSERT INTO a SELECT timestamp_sequence('2026-01-02', 1000),"
                    + " rnd_double() FROM long_sequence(100000)"))
                    .isInstanceOf(CdbException.class)
                    .hasMessageContaining("refuse write, the storage limit is reached");
            assertThat(cdb.run("SELECT count() FROM a").getLong(0, 0)).isEqualTo(1_000L);
            assertThat(cdb.run("SELECT * FROM storage()").rowCount()).isEqualTo(3);
        }
    }

    private static long limit(final String... options) {
        final String[] args = new String[options.length + 2];
        args[0] = "/data";
        args[1] = "9000";
        System.arraycopy(options, 0, args, 2, options.length);
        return CdbServe.parse(args).storageLimitBytes();
    }
}

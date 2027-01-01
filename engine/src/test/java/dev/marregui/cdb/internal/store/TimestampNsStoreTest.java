package dev.marregui.cdb.internal.store;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.internal.request.IngestKind;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Nanosecond columns keep their exact values through metadata changes and commit recovery.
class TimestampNsStoreTest {

    /// An ingest row whose text reader does not match its kind is refused before it reaches any appender.
    @Test
    void ingestRowRefusesATextReaderThatDoesNotMatchItsKind() {
        assertThatThrownBy(() -> Store.appendIngestRow(null, 0L, 0L, true, IngestKind.JSON, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Store.appendIngestRow(null, 0L, 0L, true, IngestKind.ILP, _ -> 0L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /// Applying logged nanoseconds one commit at a time or in one batch preserves order and dedup on reopen.
    @Test
    void batchedApplyPreservesAdjacentNanoseconds(@TempDir final Path root) {
        final TableDef def = new TableDef("a", List.of(new ColumnDef("ts", CdbType.TIMESTAMP_NS),
                new ColumnDef("value", CdbType.LONG)), 0, PartitionBy.DAY, List.of("ts"), 0L);
        final List<String> expected = List.of("-1001|2", "-1000|4", "-999|1", "0|3");
        for (final boolean batch : List.of(false, true)) {
            final Path path = root.resolve(batch ? "batch" : "one");
            try (final Store store = Store.open(path)) {
                store.create(def, false);
                store.applyOnCommit = !batch;
                store.applierPaused = batch;
                final long[] timesNanos = {-999, -1001, 0, -1000, -1000};
                final long[] values = {1, 2, 3, 0, 4};
                for (int i = 0; i < timesNanos.length; i++) {
                    // This test owns the only writer. The timeout bounds fixture failures.
                    try (final TableWriter writer = store.writer(def.name(), 1000)) {
                        writer.newRow(timesNanos[i]);
                        writer.putLong(1, values[i]);
                        writer.endRow();
                        writer.commit();
                    }
                }
                store.applierPaused = false;
                try (final TableReader reader = store.freshReader(def.name())) {
                    assertThat(StoreRows.rows(reader)).isEqualTo(expected);
                }
            }
            try (final Store store = Store.open(path); final TableReader reader = store.freshReader(def.name())) {
                assertThat(StoreRows.rows(reader)).isEqualTo(expected);
            }
        }
    }

    /// The format-2 and format-3 metadata and transaction files match the bytes written before TIMESTAMP_NS existed.
    @Test
    void legacyWritesMatchTheBaseBytes(@TempDir final Path root) throws Exception {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE plain (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("CREATE TABLE schemed (ts TIMESTAMP, v JSON SCHEMA ({\"type\":\"object\"}))"
                    + " TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO plain VALUES (0, 7)");
            cdb.run("INSERT INTO schemed VALUES (0, '{}')");
        }
        final String plain = """
                format=2
                name=plain
                partitionBy=DAY
                timestamp=0
                ttl=0
                dedup=
                col=ts:TIMESTAMP
                col=v:LONG
                """;
        final String schemed = """
                format=3
                name=schemed
                partitionBy=DAY
                timestamp=0
                ttl=0
                dedup=
                col=ts:TIMESTAMP
                col=v:JSON:schema=eyJ0eXBlIjoib2JqZWN0In0=
                """;
        final byte[] transaction = "1\n1970-01-01.1\t1\t2\n@columns=2\n@ttl=0\n".getBytes(StandardCharsets.UTF_8);
        assertThat(Files.readAllBytes(root.resolve("plain").resolve(TableFiles.META)))
                .containsExactly(plain.getBytes(StandardCharsets.UTF_8));
        assertThat(Files.readAllBytes(root.resolve("schemed").resolve(TableFiles.META)))
                .containsExactly(schemed.getBytes(StandardCharsets.UTF_8));
        for (final String table : List.of("plain", "schemed")) {
            assertThat(Files.readAllBytes(root.resolve(table).resolve("_txn"))).containsExactly(transaction);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("ALTER TABLE schemed ADD COLUMN precise TIMESTAMP_NS");
            assertThat(Files.readString(root.resolve("schemed").resolve(TableFiles.META))).startsWith("format=4\n");
            cdb.run("ALTER TABLE schemed DROP COLUMN precise");
            assertThat(Files.readAllBytes(root.resolve("schemed").resolve(TableFiles.META)))
                    .containsExactly(schemed.getBytes(StandardCharsets.UTF_8));
        }
    }

    /// A partition survives whenever a nanosecond predicate excludes any part of its range.
    @Test
    void dropsOnlyFullyContainedPartitions(@TempDir final Path root) {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE a (ts TIMESTAMP_NS) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO a VALUES (0), (86399999999999), (86400000000000), (9223372036854775807)");
            assertThat(cdb.run("ALTER TABLE a DROP PARTITION WHERE ts < '1970-01-01T23:59:59.999999999Z'")
                    .updateCount()).isZero();
            assertThat(cdb.run("SELECT ts FROM a").rowCount()).isEqualTo(4);
            assertThat(cdb.run("ALTER TABLE a DROP PARTITION WHERE ts < 9223372036854775807")
                    .updateCount()).isEqualTo(2);
            final CdbResult remaining = cdb.run("SELECT ts FROM a");
            assertThat(remaining.rowCount()).isOne();
            assertThat(remaining.getLong(0, 0)).isEqualTo(Long.MAX_VALUE);
        }
    }

    /// A lower bound rounds up across the epoch, and a boundary at midnight can drop the whole next day.
    @Test
    void dropsAtExactNegativeBoundaries(@TempDir final Path root) {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE a (ts TIMESTAMP_NS) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO a VALUES (-86400000000000), (-1), (0), (86400000000000)");
            assertThat(cdb.run("ALTER TABLE a DROP PARTITION WHERE ts >= -86399999999999 AND ts < 0")
                    .updateCount()).isZero();
            assertThat(cdb.run("ALTER TABLE a DROP PARTITION WHERE ts >= -86400000000000 AND ts < 0")
                    .updateCount()).isOne();
            assertThat(cdb.run("SELECT ts FROM a").rowCount()).isEqualTo(2);
        }
    }

    /// Each direct and logged commit boundary recovers the last durable transaction with its raw nanoseconds.
    @ParameterizedTest
    @EnumSource(StoreCrashChild.Kill.class)
    void recoversDirectAndLoggedCommits(
            final StoreCrashChild.Kill boundary,
            @TempDir final Path root
    ) throws Exception {
        final long firstNanos = Timestamps.nanosExact(StoreCrashChild.DAY1);
        final long secondNanos = Timestamps.nanosExact(StoreCrashChild.DAY2);
        StoreCrashTest.checkCrash(boundary, root, CdbType.TIMESTAMP_NS, List.of(
                "1|\"one\"|" + firstNanos,
                "2|\"two\"|" + (firstNanos + 1),
                "3|\"three\"|" + (firstNanos + 2),
                "4|\"four\"|" + secondNanos));
    }

    /// Adding a nanosecond column raises just that definition to format 4 and its old rows read NULL on reopen.
    @Test
    void upgradesOnlyTheChangedDefinition(@TempDir final Path root) throws Exception {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE a (ts TIMESTAMP)");
            cdb.run("CREATE TABLE b (ts TIMESTAMP)");
            final Path meta = root.resolve("b").resolve(TableFiles.META);
            final byte[] original = Files.readAllBytes(meta);
            cdb.run("INSERT INTO a VALUES (0)");
            cdb.run("ALTER TABLE a ADD COLUMN precise TIMESTAMP_NS");
            cdb.run("INSERT INTO a VALUES (1, -999)");
            assertThat(Files.readAllBytes(meta)).containsExactly(original);
            assertThat(Files.readString(meta)).startsWith("format=2\n");
            assertThat(Files.readString(root.resolve("a").resolve(TableFiles.META))).startsWith("format=4\n");
        }
        try (final Cdb cdb = Cdb.open(root)) {
            final CdbResult result = cdb.run("SELECT precise FROM a ORDER BY ts");
            assertThat(result.type(0)).isEqualTo(CdbType.TIMESTAMP_NS);
            assertThat(result.isNull(0, 0)).isTrue();
            assertThat(result.getLong(1, 0)).isEqualTo(-999);
        }
    }
}

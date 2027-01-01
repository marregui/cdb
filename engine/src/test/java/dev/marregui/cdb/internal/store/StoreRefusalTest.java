package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/// What the store refuses leaves it as it was: a definition no table can have, a read lag below zero, and a drop whose
/// marker cannot be written.
class StoreRefusalTest {

    private static final ColumnDef TS = new ColumnDef("ts", CdbType.TIMESTAMP);
    private static final ColumnDef X = new ColumnDef("x", CdbType.LONG);

    /// Each definition is refused by what is wrong with it, before a folder is made for it: the same name with a
    /// definition that holds is then created.
    @ParameterizedTest
    @MethodSource
    void aDefinitionNoTableCanHaveIsRefused(final String refusal, final TableDef def, @TempDir final Path root)
            throws IOException {
        try (final Store store = Store.open(root)) {
            assertThatExceptionOfType(CdbException.class).isThrownBy(() -> store.create(def, false))
                    .withMessageStartingWith(refusal);
            assertThat(root.resolve(def.name())).doesNotExist();
            store.create(table("t", List.of(TS, X), 0, PartitionBy.DAY, List.of("ts")), false);
        }
    }

    /// A negative read lag is refused, and a read still sees every commit.
    @Test
    void aNegativeReadLagIsRefused(@TempDir final Path root) throws IOException {
        try (final Store store = Store.open(root)) {
            store.create(table("t", List.of(TS, X), 0, PartitionBy.DAY, List.of()), false);
            assertThatExceptionOfType(CdbException.class).isThrownBy(() -> store.readMaxLagMillis(-1L));
            try (final TableWriter writer = store.writer("t", 1_000L)) {
                writer.newRow(1L);
                writer.putLong(1, 2L);
                writer.endRow();
                writer.commit();
            }
            try (final TableReader reader = store.reader("t")) {
                assertThat(StoreRows.rows(reader)).containsExactly("1|2");
            }
        }
    }

    /// A drop whose marker cannot take its place is refused, and the table reads and can be dropped once it can.
    @Test
    void aDropWithoutItsMarkerKeepsTheTable(@TempDir final Path root) throws IOException {
        try (final Store store = Store.open(root)) {
            store.create(table("t", List.of(TS, X), 0, PartitionBy.DAY, List.of()), false);
            final Path marker = Files.createDirectory(root.resolve("t").resolve(TableFiles.DROPPED));
            final Path inTheWay = Files.createFile(marker.resolve("file"));
            assertThatExceptionOfType(CdbException.class).isThrownBy(() -> store.dropTable("t", 1_000L))
                    .withCauseInstanceOf(IOException.class);
            try (final TableReader reader = store.reader("t")) {
                assertThat(reader.rowCount()).isZero();
            }
            Files.delete(inTheWay);
            Files.delete(marker);
            assertThat(store.dropTable("t", 1_000L)).isTrue();
            assertThatExceptionOfType(CdbException.class).isThrownBy(() -> store.reader("t"));
        }
    }

    private static List<Arguments> aDefinitionNoTableCanHaveIsRefused() {
        final String longName = "n".repeat(TableDef.MAX_NAME_LENGTH + 1);
        final List<ColumnDef> many = IntStream.rangeClosed(0, TableDef.MAX_COLUMNS)
                .mapToObj(c -> new ColumnDef("c" + c, CdbType.LONG)).toList();
        return List.of(
                arguments("refuse table without columns", table("t", List.of(), -1, PartitionBy.NONE, List.of())),
                arguments("cannot create table: name too long",
                        table(longName, List.of(X), -1, PartitionBy.NONE, List.of())),
                arguments("cannot create table: too many columns",
                        table("t", many, -1, PartitionBy.NONE, List.of())),
                arguments("cannot create table: column name too long",
                        table("t", List.of(X.withName(longName)), -1, PartitionBy.NONE, List.of())),
                arguments("refuse duplicate column",
                        table("t", List.of(X, X.withName("X")), -1, PartitionBy.NONE, List.of())),
                arguments("refuse designated timestamp that is not",
                        table("t", List.of(TS, X), 1, PartitionBy.NONE, List.of())),
                arguments("refuse designated timestamp that is not",
                        table("t", List.of(TS, X), 2, PartitionBy.NONE, List.of())),
                arguments("refuse partitioning without designated timestamp",
                        table("t", List.of(TS, X), -1, PartitionBy.DAY, List.of())),
                arguments("refuse unknown dedup key",
                        table("t", List.of(TS, X), 0, PartitionBy.DAY, List.of("ts", "y"))),
                arguments("refuse dedup keys without the designated timestamp",
                        table("t", List.of(TS, X), 0, PartitionBy.DAY, List.of("x"))));
    }

    private static TableDef table(final String name, final List<ColumnDef> columns, final int ts,
            final PartitionBy partitionBy, final List<String> dedupKeys) {
        return new TableDef(name, columns, ts, partitionBy, dedupKeys, 0L);
    }
}

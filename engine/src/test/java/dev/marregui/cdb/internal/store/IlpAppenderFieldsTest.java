package dev.marregui.cdb.internal.store;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.request.IngestKind;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.TimeSpans;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The fields of one row of the store's appender: the calls refused out of order, rows wider than the arrays it starts
/// with, missing arrays and bytes, and what a discard leaves.
class IlpAppenderFieldsTest {

    private static final long TS = micros("2026-11-01T10:00:00Z");

    @TempDir
    Path root;

    /// A row or a field before its table is refused, also right after a row and after a discard; the appender goes on.
    @Test
    void callsWithoutATableAreRefused() {
        try (final Store store = Store.open(root)) {
            try (final IlpAppender appender = new IlpAppender(store)) {
                assertThatThrownBy(() -> appender.at(TS)).isInstanceOf(CdbException.class);
                assertThatThrownBy(() -> appender.longColumn("n", 1L)).isInstanceOf(CdbException.class)
                        .hasMessageContaining("column=n");
                appender.table("t").longColumn("n", 1L).at(TS);
                assertThatThrownBy(() -> appender.longColumn("n", 2L)).isInstanceOf(CdbException.class);
                assertThatThrownBy(() -> appender.atNanos(TS * 1_000L)).isInstanceOf(CdbException.class);
                appender.flush();
                appender.table("t").longColumn("n", 3L);
                appender.discard();
                assertThatThrownBy(() -> appender.at(TS)).isInstanceOf(CdbException.class);
            }
            assertThat(read(store, "t")).containsExactly("1|" + TS);
        }
    }

    /// A discard drops the rows since the last flush and the column only they had; the rows after it are kept.
    @Test
    void aDiscardDropsTheRowsSinceTheFlush() {
        try (final Store store = Store.open(root)) {
            try (final IlpAppender appender = new IlpAppender(store)) {
                appender.table("t").longColumn("n", 1L).at(TS);
                appender.flush();
                appender.table("t").longColumn("n", 2L).longColumn("late", 2L).at(TS + 1L);
                appender.discard();
                assertThat(store.def("t").columnIndex("late")).isNegative();
                appender.table("t").longColumn("n", 3L).at(TS + 2L);
            }
            assertThat(read(store, "t")).containsExactly("1|" + TS, "3|" + (TS + 2L));
        }
    }

    /// Rows of 100 fields, of every kind the appender keeps apart, read back whole after one of a few fields.
    @Test
    void aWideRowReadsBackWhole() {
        final int width = 100;
        final List<String> expected = new ArrayList<>();
        try (final Store store = Store.open(root)) {
            try (final IlpAppender appender = new IlpAppender(store)) {
                for (int row = 0; row < 2; row++) {
                    appender.table("wide");
                    final List<String> values = new ArrayList<>();
                    for (int c = 0; c < width; c++) {
                        final String name = "c" + c;
                        switch (c % 5) {
                            case 0 -> {
                                appender.longColumn(name, row * 1_000L + c);
                                values.add(Long.toString(row * 1_000L + c));
                            }
                            case 1 -> {
                                appender.doubleColumn(name, c + 0.5);
                                values.add(Double.toString(c + 0.5));
                            }
                            case 2 -> {
                                appender.symbol(name, "s" + row);
                                values.add("\"s" + row + '"');
                            }
                            case 3 -> {
                                appender.booleanColumn(name, row == 0);
                                values.add(Boolean.toString(row == 0));
                            }
                            default -> {
                                appender.stringColumn(name, "v" + c);
                                values.add("\"v" + c + '"');
                            }
                        }
                    }
                    appender.at(TS + row);
                    values.add(Long.toString(TS + row));
                    expected.add(String.join("|", values));
                }
            }
            assertThat(read(store, "wide")).containsExactlyElementsOf(expected);
        }
    }

    /// A missing array is NULL in an array column of either kind, and a missing text NULL in a BINARY one.
    @Test
    void missingArraysAndBytesAreNull() {
        try (final Store store = Store.open(root)) {
            createArrays(store);
            try (final IlpAppender appender = new IlpAppender(store)) {
                appender.table("a").doubleArrayColumn("d", null).longArrayColumn("l", null).binaryColumn("b", null)
                        .at(TS);
                appender.table("a").longArrayColumn("d", null).doubleArrayColumn("l", null);
                appender.wireTextColumn("b", null);
                appender.at(TS + 1L);
                // integers fill a DOUBLE[] column, a NULL one as NULL; an array of NULLs alone fills a LONG[] one
                appender.table("a").longArrayColumn("d", new long[] {1L, Long.MIN_VALUE})
                        .doubleArrayColumn("l", new double[] {Double.NaN});
                appender.wireTextColumn("b", "AQI=");
                appender.at(TS + 2L);
            }
            try (final TableReader r = store.reader("a")) {
                assertThat(r.rowCount()).isEqualTo(3L);
                final List<String> read = rows(r);
                assertThat(read.get(0)).isEqualTo("null|null|null|" + TS);
                assertThat(read.get(1)).isEqualTo("null|null|null|" + (TS + 1L));
                assertThat(read.get(2)).doesNotStartWith("null|").endsWith("|" + (TS + 2L));
            }
        }
    }

    /// A text that is no padded base64 is refused for a BINARY column, and the message gives its length, not its text.
    @ParameterizedTest
    @ValueSource(strings = {"AQI", "A", "####", "AQ=I"})
    void aTextThatIsNoBase64IsRefused(final String text) {
        try (final Store store = Store.open(root)) {
            createArrays(store);
            try (final IlpAppender appender = new IlpAppender(store)) {
                appender.table("a");
                appender.wireTextColumn("b", text);
                assertThatThrownBy(() -> appender.at(TS)).isInstanceOf(CdbException.class)
                        .hasMessageContaining("column=b, chars=" + text.length());
            }
            assertThat(read(store, "a")).isEmpty();
        }
    }

    /// A row without its own time whose designated field is NULL is refused, and the next one is kept.
    @Test
    void aRowWithoutItsTimestampIsRefused() {
        try (final Store store = Store.open(root)) {
            try (final IlpAppender appender = new IlpAppender(store)) {
                appender.table("t").longColumn("n", 1L).at(TS);
                appender.table("t").longColumn("n", 2L).timestampColumn("timestamp", Long.MIN_VALUE);
                assertThatThrownBy(() -> appender.appendRow(TS, TS * 1_000L, false, IngestKind.JSON, null))
                        .isInstanceOf(CdbException.class).hasMessageContaining("without designated timestamp");
                appender.table("t").longColumn("n", 3L).timestampColumn("timestamp", TS + 2L);
                appender.appendRow(TS, TS * 1_000L, false, IngestKind.JSON, null);
            }
            assertThat(read(store, "t")).containsExactly("1|" + TS, "3|" + (TS + 2L));
        }
    }

    /// A number with an exponent is a DOUBLE: it fills a DOUBLE[] column and is refused for a LONG[] one.
    @Test
    void anExponentIsNoInteger() {
        try (final Store store = Store.open(root)) {
            createArrays(store);
            try (final IlpAppender appender = new IlpAppender(store)) {
                for (final String text : List.of("[1e2]", "[1E2]", "[100.0]")) {
                    appender.table("a");
                    appender.jsonArrayColumn("d", text);
                    appender.at(TS);
                    appender.table("a");
                    appender.jsonArrayColumn("l", text);
                    assertThatThrownBy(() -> appender.at(TS)).isInstanceOf(CdbException.class)
                            .hasMessageContaining("columnType=LONG[]");
                }
            }
            final List<String> read = read(store, "a");
            assertThat(read).hasSize(3);
            assertThat(read).allMatch(row -> row.contains("100.0"), "holds 100.0");
        }
    }

    /// A text is a time for a TIMESTAMP_NS column only from JSON; texts and symbols fill each other's columns, JSON and
    /// UUID ones, and no other type does. The row after a refused one is kept.
    @Test
    void aFieldFitsByItsTypeAndItsWire() {
        final String time = "2026-11-01T10:00:00.000000001Z";
        final String uuid = "00000000-0000-0001-0000-000000000002";
        try (final Store store = Store.open(root)) {
            store.create(new TableDef("f", List.of(
                    new ColumnDef("nanos", CdbType.TIMESTAMP_NS),
                    new ColumnDef("j", CdbType.JSON),
                    new ColumnDef("u", CdbType.UUID),
                    new ColumnDef("s", CdbType.SYMBOL),
                    new ColumnDef("v", CdbType.VARCHAR),
                    new ColumnDef("ts", CdbType.TIMESTAMP)), 5, PartitionBy.DAY, List.of(), 0L), false);
            try (final IlpAppender appender = new IlpAppender(store)) {
                appender.table("f").stringColumn("nanos", time);
                assertThatThrownBy(() -> appender.at(TS)).isInstanceOf(CdbException.class)
                        .hasMessageContaining("column=nanos");
                for (final String column : List.of("j", "u", "s", "v")) {
                    appender.table("f").longColumn(column, 1L);
                    assertThatThrownBy(() -> appender.at(TS)).as(column).isInstanceOf(CdbException.class)
                            .hasMessageContaining("column=" + column);
                }
                appender.table("f").stringColumn("nanos", time).timestampColumn("ts", TS);
                appender.appendRow(TS, TS * 1_000L, false, IngestKind.JSON, _ -> TS * 1_000L + 1L);
                appender.table("f").symbol("j", "1").symbol("u", uuid).stringColumn("s", "text").symbol("v", "symbol")
                        .at(TS + 1L);
                appender.table("f").stringColumn("j", "2").stringColumn("u", uuid).at(TS + 2L);
            }
            final List<String> read = read(store, "f");
            assertThat(read).hasSize(3);
            assertThat(read.get(0)).startsWith((TS * 1_000L + 1L) + "|null|");
            assertThat(read.get(1)).startsWith("null|").contains("|\"text\"|\"symbol\"|");
            assertThat(read.get(2)).startsWith("null|").doesNotContain("text");
        }
    }

    /// A field named twice in the row that creates its table makes one column.
    @Test
    void aFieldNamedTwiceMakesOneColumn() {
        try (final Store store = Store.open(root)) {
            try (final IlpAppender appender = new IlpAppender(store)) {
                appender.table("t").longColumn("n", 1L).longColumn("N", 1L).at(TS);
            }
            assertThat(store.def("t").columns()).extracting(ColumnDef::name).containsExactly("n", "timestamp");
            assertThat(read(store, "t")).containsExactly("1|" + TS);
        }
    }

    /// An error of the log while an appender flushes closes the appender and lets its table go: nothing of the flush is
    /// kept, and the next appender writes.
    @Test
    void anErrorInAFlushLetsTheTableGo() {
        try (final Store store = Store.open(root)) {
            final OutOfMemoryError error = new OutOfMemoryError("log");
            try (final IlpAppender appender = new IlpAppender(store)) {
                appender.table("t").longColumn("n", 1L).at(TS);
                appender.flush();
                appender.table("t").longColumn("n", 2L).at(TS + 1L);
                store.beforeWalAppend = () -> {
                    throw error;
                };
                assertThatThrownBy(appender::flush).isSameAs(error);
                store.beforeWalAppend = () -> {
                };
                assertThatThrownBy(() -> appender.table("t")).isInstanceOf(CdbException.class);
            }
            try (final IlpAppender next = new IlpAppender(store)) {
                next.table("t").longColumn("n", 3L).at(TS + 2L);
            }
            assertThat(read(store, "t")).containsExactly("1|" + TS, "3|" + (TS + 2L));
        }
    }

    /// A listener that fails as it is told of the column a refused row added fails the flush, and when the commit
    /// failed too it is that failure's suppressed one. The column is gone, and the appender goes on.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFailingListenerDoesNotHideTheCommitsFailure(final boolean commitFails) {
        try (final Store store = Store.open(root)) {
            store.create(ViewDirtyPowerCutTest.B, false);
            store.create(ViewDirtyPowerCutTest.MV, false);
            final RuntimeException told = new IllegalStateException("listener");
            final AtomicReference<RuntimeException> failure = new AtomicReference<>(told);
            store.views().listen(new Views.Listener() {
                @Override
                public void columnsChanged(final String view) {
                    if (failure.get() != null) {
                        throw failure.get();
                    }
                }

                @Override
                public void dirty(final String view) {
                }

                @Override
                public void requested(final String view, final TimeSpans output) {
                }
            });
            try (final IlpAppender appender = new IlpAppender(store)) {
                final String table = ViewDirtyPowerCutTest.B.name();
                appender.table(table).longColumn("late", 1L).stringColumn("v", "x");
                assertThatThrownBy(() -> appender.at(TS)).isInstanceOf(CdbException.class);
                if (commitFails) {
                    final RuntimeException commit = new IllegalStateException("commit");
                    store.beforeWalAppend = () -> {
                        throw commit;
                    };
                    appender.table(table).longColumn("v", 1L).at(TS);
                    assertThatThrownBy(appender::flush).isSameAs(commit).hasSuppressedException(told);
                    store.beforeWalAppend = () -> {
                    };
                } else {
                    assertThatThrownBy(appender::flush).isSameAs(told);
                }
                failure.set(null);
                appender.table(table).longColumn("v", 2L).at(TS);
            }
            assertThat(store.def(ViewDirtyPowerCutTest.B.name()).columnIndex("late")).isNegative();
            try (final TableReader r = store.reader(ViewDirtyPowerCutTest.B.name())) {
                assertThat(r.rowCount()).isEqualTo(1L);
            }
        }
    }

    private static void createArrays(final Store store) {
        store.create(new TableDef("a", List.of(
                new ColumnDef("d", CdbType.DOUBLE_ARRAY),
                new ColumnDef("l", CdbType.LONG_ARRAY),
                new ColumnDef("b", CdbType.BINARY),
                new ColumnDef("ts", CdbType.TIMESTAMP)), 3, PartitionBy.DAY, List.of(), 0L), false);
    }

    private static List<String> read(final Store store, final String table) {
        try (final TableReader r = store.reader(table)) {
            return rows(r);
        }
    }
}

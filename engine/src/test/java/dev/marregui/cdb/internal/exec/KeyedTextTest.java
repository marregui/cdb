package dev.marregui.cdb.internal.exec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.apache.parquet.io.api.Binary;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.internal.catalog.FileFixture;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// `Executor.openWhole` hands the texts a Parquet file keeps in a dictionary on as keys of it, where they reach the
/// reader unchanged, and `Executor.open` never does; both give the same texts.
class KeyedTextTest {

    private static final long NOW_MICROS = 1_780_272_000_000_000L;
    private static final int NULL_EVERY = 7;
    private static final int ROWS = 200_000;
    private static final String SCHEMA = "message t { required int64 n; optional binary s (STRING);"
            + " required binary mixed (STRING); optional binary j (JSON); }";

    @TempDir
    private Path dir;
    private Path files;
    private Store store;

    /// Writes a file with a few names, names whose dictionary the writer gives up part way, and JSON.
    @BeforeEach
    void open() throws IOException {
        files = Files.createDirectory(dir.resolve("files"));
        FileFixture.parquet(files.resolve("t.parquet"), SCHEMA, ROWS, (group, i) -> {
            group.append("n", (long) i);
            if (i % NULL_EVERY != 0) {
                group.append("s", name(i));
            }
            group.append("mixed", mixed(i)).append("j", "{\"k\": " + i % 3 + "}");
        });
        store = Store.open(dir.resolve("root"), new CdbOptions(0L, 0L, files));
    }

    /// Closes the store.
    @AfterEach
    void close() {
        store.close();
    }

    /// A text column the plan passes on has a key for every value but NULL; the column beside it that is computed has
    /// the texts it would have.
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT s FROM read_parquet('t.parquet')",
        "SELECT s, n + 1, j FROM read_parquet('t.parquet')",
        "SELECT s, n, upper(mixed) FROM read_parquet('t.parquet')",
    })
    void aTextPassedOnHasKeys(final String sql) {
        assertThat(read(sql, true, 0)).isEqualTo(new Read(texts(), ROWS - texts().stream().filter(t -> t == null)
                .count()));
        assertThat(read(sql, false, 0)).isEqualTo(new Read(texts(), 0L));
    }

    /// The texts an INSERT reads for a SYMBOL column, and for a VARCHAR one, come with their keys, also through a
    /// select list that only picks columns.
    @ParameterizedTest
    @ValueSource(strings = {
        "INSERT INTO t SELECT n, s, mixed FROM read_parquet('t.parquet')",
        "INSERT INTO t (v, s, n) SELECT mixed, s, n FROM read_parquet('t.parquet')",
        "INSERT INTO t SELECT n, s, mixed FROM (SELECT mixed, s, n FROM read_parquet('t.parquet'))",
        "INSERT INTO t SELECT m, s, mixed FROM (SELECT mixed, s, n + 0 AS m FROM read_parquet('t.parquet'))",
    })
    void anInsertReadsTextsWithKeys(final String sql) {
        try (final Cdb cdb = Cdb.open(dir.resolve("insert"), new CdbOptions(0L, 0L, files))) {
            cdb.run("CREATE TABLE t (n LONG, s SYMBOL, v VARCHAR)");
            cdb.run(sql);
            assertThat(cdb.run("SELECT count(*) FROM t WHERE v IS NOT NULL").getLong(0, 0)).isEqualTo(ROWS);
            assertThat(cdb.run("SELECT count(*) FROM t WHERE s IS NULL AND n % " + NULL_EVERY + " = 0").getLong(0, 0))
                    .isEqualTo(texts().stream().filter(t -> t == null).count());
        }
        final Plan.Insert insert;
        try (final Store tables = Store.open(dir.resolve("insert"), new CdbOptions(0L, 0L, files))) {
            insert = (Plan.Insert) Planner.planned(Parser.parse(sql), tables.plannedDefs(), NOW_MICROS).plan();
        }
        assertThat(read(insert.sources().getFirst(), true, 1))
                .isEqualTo(new Read(texts(), ROWS - texts().stream().filter(t -> t == null).count()));
    }

    /// The empty text of a dictionary, which has no bytes, is a symbol of its own beside the others.
    @Test
    void anEmptyTextWithAKeyIsItsOwnSymbol() throws IOException {
        final String[] names = {"", "a", "", "b"};
        FileFixture.parquet(files.resolve("empty.parquet"),
                "message t { required int64 n; required binary s (STRING); }", 40_000,
                (group, i) -> group.append("n", (long) i).append("s", names[i % 4]));
        try (final Cdb cdb = Cdb.open(dir.resolve("insert"), new CdbOptions(0L, 0L, files))) {
            cdb.run("CREATE TABLE t (n LONG, s SYMBOL)");
            cdb.run("INSERT INTO t SELECT n, s FROM read_parquet('empty.parquet')");
            assertThat(cdb.run("SELECT count() FROM t WHERE s = 'a'").getLong(0, 0)).isEqualTo(10_000L);
            assertThat(cdb.run("SELECT count() FROM t WHERE s = 'b'").getLong(0, 0)).isEqualTo(10_000L);
            assertThat(cdb.run("SELECT count() FROM t WHERE s = ''").getLong(0, 0)).isEqualTo(20_000L);
        }
    }

    /// A text the plan computes with, filters or orders by, and one of a JSON column, has no keys.
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT s, upper(s) FROM read_parquet('t.parquet')",
        "SELECT s FROM read_parquet('t.parquet') WHERE n >= 0",
        "SELECT s FROM read_parquet('t.parquet') ORDER BY n",
    })
    void aTextThePlanUsesHasNoKeys(final String sql) {
        assertThat(read(sql, true, 0)).isEqualTo(new Read(texts(), 0L));
        assertThat(read("SELECT j FROM read_parquet('t.parquet')", true, 0).keyed()).isZero();
    }

    /// Every column of `SELECT *` is passed on: a text after the writer gave its dictionary up comes as bytes beside
    /// others with keys.
    @Test
    void aTextOutsideTheDictionaryComesAsBytes() {
        final List<String> expected = new ArrayList<>(ROWS);
        for (int i = 0; i < ROWS; i++) {
            expected.add(mixed(i));
        }
        final Read read = read("SELECT * FROM read_parquet('t.parquet')", true, 2);
        assertThat(read.texts()).isEqualTo(expected);
        assertThat(read.keyed()).isBetween(ROWS / 10L, ROWS - 1L);
        assertThat(read("SELECT * FROM read_parquet('t.parquet')", true, 1).keyed()).isPositive();
        assertThat(read("SELECT * FROM read_parquet('t.parquet')", false, 2)).isEqualTo(new Read(expected, 0L));
    }

    /// A dictionary that holds bytes that are no text is refused with the file and the column, with keys or without.
    @Test
    void aDictionaryThatIsNoTextIsRefused() throws IOException {
        FileFixture.parquet(files.resolve("bad.parquet"), "message t { required binary s (STRING); }", 5_000,
                (group, i) -> group.append("s", i % 3 == 0 ? Binary.fromConstantByteArray(new byte[]{'a', (byte) 0xFF})
                        : Binary.fromString("good")));
        for (final boolean whole : List.of(true, false)) {
            assertThatThrownBy(() -> read("SELECT s FROM read_parquet('bad.parquet')", whole, 0))
                    .isInstanceOf(CdbException.class).hasMessageContaining(
                            "cannot read value of Parquet column [file=bad.parquet, column=s, type=VARCHAR]");
        }
    }

    // of a few names in the first tenth of the rows, one of its own in each row after it
    private static String mixed(final int i) {
        return "mixed " + (i < ROWS / 10 ? i % 40 : i);
    }

    private static String name(final int i) {
        return "n\u00e4me " + i % 40;
    }

    private static List<String> texts() {
        final List<String> texts = new ArrayList<>(ROWS);
        for (int i = 0; i < ROWS; i++) {
            texts.add(i % NULL_EVERY == 0 ? null : name(i));
        }
        return texts;
    }

    // the texts of a column of sql, and how many of them came as keys of a dictionary that holds the text
    private Read read(final String sql, final boolean whole, final int column) {
        return read(Planner.planned(Parser.parse(sql), store.plannedDefs(), NOW_MICROS).plan(), whole, column);
    }

    private Read read(final Plan plan, final boolean whole, final int column) {
        final QueryContext ctx = new QueryContext(null, QueryPool.shared());
        final List<String> texts = new ArrayList<>(ROWS);
        long keyed = 0L;
        try (final Cursor rows = whole ? Executor.openWhole(plan, store, NOW_MICROS, ctx)
                : Executor.open(plan, store, NOW_MICROS, ctx)) {
            for (Page page = rows.next(); page != null; page = rows.next()) {
                final Vector text = page.columns[column];
                for (int r = 0; r < page.size; r++) {
                    texts.add(text.textAt(r));
                    if (!text.isNull(r) && text.symbolKey(r) != Vector.NO_KEY) {
                        assertThat(text.symbolDictionary().valueOf(text.symbolKey(r))).isEqualTo(text.textAt(r));
                        keyed++;
                    }
                }
            }
        }
        return new Read(texts, keyed);
    }

    private record Read(List<String> texts, long keyed) {
    }
}

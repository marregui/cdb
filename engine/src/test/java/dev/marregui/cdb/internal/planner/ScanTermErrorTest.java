package dev.marregui.cdb.internal.planner;

import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.ArraySamples;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.UuidSamples;
import dev.marregui.cdb.internal.catalog.Catalog;
import dev.marregui.cdb.internal.exec.Executor;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;

/// A WHERE over one table whose terms include one that can fail on a row (a text read as a TIMESTAMP, a negative
/// substring length) gives the scan no terms, so the filter sees the same rows with scan shortcuts on and off, and
/// the query fails or answers alike. Seeded differential: seed in the output; replay with
/// `-Dcdb.scan_term_error.seed=<seed>`.
class ScanTermErrorTest {

    private static final long NOW = Times.parse("2026-12-15T12:00:00", 0);
    private static final long BASE = Times.parse("2026-12-15T00:00:00", 0);
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'")
            .withZone(ZoneOffset.UTC);
    private static final String[] OPS = {"=", "!=", "<", "<=", ">", ">="};
    private static final int ROUNDS = 4;
    private static final int QUERIES = 60;

    @TempDir
    private Path root;

    /// The row whose text is no timestamp has `fx = -1`: with shortcuts on, a scan term `fx > 0` would drop it
    /// before the filter reads its text, and the query would answer where with shortcuts off it fails. Written before
    /// the test of the text, the term drops the row either way.
    @Test
    void failingTermFailsWithShortcutsOnAsOff() {
        try (final Store store = Store.open(root)) {
            run(store, "CREATE TABLE e2 (fts TIMESTAMP, fk SYMBOL, fv VARCHAR, fx LONG) TIMESTAMP(fts)"
                    + " PARTITION BY HOUR");
            run(store, "INSERT INTO e2 VALUES ('2026-12-15T01:00:00Z', 'x', '2026-02-01', 1),"
                    + " ('2026-12-15T02:00:00Z', 'w', 'garbage', -1)");
            for (final String sql : List.of("SELECT * FROM e2 WHERE fx > 0 AND fv > fts",
                    "SELECT * FROM e2 WHERE fk = 'x' AND fv > fts")) {
                assertThat(outcome(store, sql, false)).as(sql).isEqualTo(List.of());
                assertThat(outcome(store, sql, true)).as(sql).isEqualTo(List.of());
            }
            for (final String sql : List.of("SELECT * FROM e2 WHERE fv > fts AND fx > 0",
                    "SELECT * FROM e2 WHERE fv > fts AND fk = 'x'")) {
                final Object off = outcome(store, sql, false);
                assertThat(off).as(sql).isEqualTo("CdbException: cannot read text as timestamp [text=garbage]");
                assertThat(outcome(store, sql, true)).as(sql).isEqualTo(off);
            }
        }
    }

    /// Arithmetic that leaves the range of a LONG does not keep a condition from the scan. So it fails for a row that
    /// the other terms keep, and not for one they drop, a NULL among them, where the filter alone meets that row too.
    @Test
    void anOverflowIsRaisedOnlyForARowTheScanKeeps() {
        final String sql = "SELECT x FROM o WHERE l = 5 AND x * 9223372036854775807 > 0";
        try (final Store store = Store.open(root)) {
            run(store, "CREATE TABLE o (ts TIMESTAMP, l LONG, x LONG) TIMESTAMP(ts) PARTITION BY HOUR");
            run(store, "INSERT INTO o VALUES (1, NULL, 7), (2, 6, 7), (3, 5, 1)");
            assertThat(outcome(store, sql, true)).isEqualTo(List.of(List.of(1L)));
            assertThat(outcome(store, sql, false)).asString().contains("value out of range for LONG");
            run(store, "INSERT INTO o VALUES (4, 5, 7)");
            assertThat(outcome(store, sql, true)).asString().contains("value out of range for LONG");
        }
    }

    /// Random tables and random AND terms over one table, some of which fail on some rows, others LIKE, arithmetic,
    /// `abs`, casts and text functions that cannot: the outcome with scan shortcuts on, rows and order or the error,
    /// is the outcome with them off.
    @Test
    void shortcutsNeverChangeAnOutcome() {
        final long seed = Long.getLong("cdb.scan_term_error.seed", System.nanoTime());
        System.out.println("shortcutsNeverChangeAnOutcome seed=" + seed);
        final Random random = new Random(seed);
        int queries = 0;
        int answered = 0;
        int failed = 0;
        try (final Store store = Store.open(root)) {
            for (int round = 0; round < ROUNDS; round++) {
                final String table = "t" + round;
                final long last = table(store, table, 1 + random.nextInt(300), random);
                for (int q = 0; q < QUERIES; q++) {
                    final StringBuilder where = new StringBuilder();
                    final int terms = 1 + random.nextInt(4);
                    for (int i = 0; i < terms; i++) {
                        where.append(i == 0 ? " WHERE " : " AND ").append(term(random, last));
                    }
                    final String sql = "SELECT * FROM " + table + where;
                    final Object off = outcome(store, sql, false);
                    assertThat(outcome(store, sql, true)).as("seed=%d %s", seed, sql).isEqualTo(off);
                    queries++;
                    answered += off instanceof final List<?> rows && !rows.isEmpty() ? 1 : 0;
                    failed += off instanceof String ? 1 : 0;
                }
            }
        }
        System.out.println("shortcutsNeverChangeAnOutcome queries=" + queries + " answered=" + answered + " failed="
                + failed);
        assertThat(answered).isGreaterThan(queries / 4);
        assertThat(failed).isGreaterThan(queries / 50);
    }

    private static void run(final Store store, final String sql) {
        Executor.execute((Plan.Change) Planner.plan(Parser.parse(sql), store::def, NOW), store, NOW);
    }

    private static String iso(final long micros) {
        return '\'' + ISO.format(Instant.EPOCH.plusNanos(micros * 1_000)) + '\'';
    }

    private static String pick(final Random random, final String... options) {
        return options[random.nextInt(options.length)];
    }

    /// What `sql` gives on `store`, planned with or without scan shortcuts: its rows, each cell as its raw value, or
    /// its error's class and message as one string, so two runs that fail alike compare equal.
    private static Object outcome(final Store store, final String sql, final boolean shortcuts) {
        final List<List<Object>> out = new ArrayList<>();
        try (final Cursor cursor = Executor.open(Planner.plan(Parser.parse(sql), store::def, NOW, Catalog::fields,
                shortcuts), store, NOW)) {
            Page page;
            while ((page = cursor.next()) != null) {
                for (int r = 0; r < page.size; r++) {
                    final List<Object> row = new ArrayList<>(page.columns.length);
                    for (final Vector v : page.columns) {
                        row.add(switch (v.type) {
                            case LONG, TIMESTAMP, TIMESTAMP_NS -> v.getLong(r);
                            case DOUBLE -> v.getDouble(r);
                            case BOOLEAN -> v.getBoolean(r);
                            case SYMBOL, VARCHAR, JSON -> String.valueOf(v.textAt(r));
                            case UUID -> UuidSamples.at(v, r);
                            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> ArraySamples.at(v, r);
                        });
                    }
                    out.add(row);
                }
            }
        } catch (final CdbException e) {
            return e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        return out;
    }

    /// A table of `rows` random rows over a few hours; one table in two holds a text that is no timestamp. Returns its
    /// last timestamp.
    private static long table(final Store store, final String name, final int rows, final Random random) {
        run(store, "CREATE TABLE " + name + " (ts TIMESTAMP, k SYMBOL, x LONG, d DOUBLE, v VARCHAR) TIMESTAMP(ts)"
                + " PARTITION BY HOUR");
        final long step = 1 + random.nextInt(100_000_000);
        long ts = BASE + random.nextInt(1_000_000);
        final StringBuilder sql = new StringBuilder();
        final String text = random.nextBoolean() ? "'p'" : "'2026-12-15T05:00:00Z'";
        for (int i = 0; i < rows; i++) {
            ts += random.nextInt(4) == 0 ? 0 : random.nextLong(step);
            sql.append(sql.isEmpty() ? "INSERT INTO " + name + " VALUES " : ", ").append('(').append(iso(ts))
                    .append(", ").append(pick(random, "NULL", "'a'", "'b'", "'c'"))
                    .append(", ").append(random.nextInt(6) == 0 ? "NULL" : String.valueOf(random.nextInt(11) - 5))
                    .append(", ").append(pick(random, "NULL", "0.0", "-0.0", "1.5", "-2.5", "3.0"))
                    .append(", ").append(random.nextInt(8) == 0 ? text : pick(random, "NULL", "'2026-12-15T01:00:00Z'"))
                    .append(')');
        }
        run(store, sql.toString());
        return ts;
    }

    /// One AND term: a comparison a scan term can take, a time bound, one that fails on some rows, or a LIKE,
    /// arithmetic, `abs`, a cast, a text function or a calendar window that cannot fail.
    private static String term(final Random random, final long last) {
        final String op = pick(random, OPS);
        final long at = BASE + random.nextLong(Math.max(1, last - BASE + 2));
        return switch (random.nextInt(25)) {
            case 12 -> pick(random, "v", "k") + pick(random, " LIKE ", " ILIKE ", " NOT LIKE ")
                    + pick(random, "'2026%'", "'A'", "'%p'", "'_'", "'p\\'");
            case 13 -> "x " + pick(random, "*", "+", "-") + ' ' + (random.nextInt(5) - 2) + ' ' + op + " 1";
            case 14 -> "x " + pick(random, "/", "%") + ' ' + (random.nextInt(5) - 2) + ' ' + op + " 1";
            case 15 -> "d / " + pick(random, "0.0", "2", "x") + ' ' + op + " 0.5";
            case 16 -> "abs(" + pick(random, "x", "d") + ") " + op + " 2";
            case 17 -> "cast(d AS LONG) " + op + ' ' + (random.nextInt(5) - 2);
            case 18 -> "cast(ts AS LONG) " + op + ' ' + at;
            case 19 -> "cast(v AS LONG) IS NULL";
            case 20 -> "round(d) " + op + " 1";
            case 21 -> "coalesce(x, 0) " + op + " 1";
            case 22 -> "length(v) " + op + ' ' + random.nextInt(25) + " AND upper(k) != 'A'";
            case 23 -> "k || v " + pick(random, "=", "!=") + " 'ap'";
            case 24 -> "ts " + op + " dateadd(" + pick(random, "'M'", "'y'") + ", -1, now())";
            case 0, 1 -> "x " + op + ' ' + (random.nextInt(9) - 4);
            case 2 -> "d " + op + ' ' + pick(random, "1.5", "-2.5", "0.0", "3");
            case 3, 4 -> "k " + pick(random, "=", "!=") + ' ' + pick(random, "'a'", "'b'", "NULL");
            case 5 -> "v " + pick(random, "=", "!=") + ' ' + pick(random, "'p'", "'2026-12-15T01:00:00Z'");
            case 6, 7 -> "ts " + op + ' ' + iso(at);
            case 8 -> "x BETWEEN " + (random.nextInt(9) - 4) + " AND " + (random.nextInt(9) - 4);
            case 9, 10 -> "v " + op + " ts";
            default -> "substring(v, 1, x + 4) != 'z'";
        };
    }
}

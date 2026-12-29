package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;

import static org.assertj.core.api.Assertions.assertThat;

/// Statements over a view, partly stored and partly computed, against the same statements over its query as a subquery:
/// the same rows in the same order, or the same failure.
class ViewSubqueryTest {

    private static final long NOW = 1_794_830_400_000_000L;
    private static final int ROUNDS = Integer.getInteger("cdb.viewdiff.rounds", 6);
    private static final long SEED = Long.getLong("cdb.viewdiff.seed", System.nanoTime());
    private static final long START = 1_793_491_200_000_000L;

    // the time column, the mode and the query of each view
    private static final String[][] VIEWS = {
            {"b", "", "SELECT ts AS b, sym, sum(qty) AS q, count(*) AS n, first(px) AS f, last(px) AS l FROM trades"
                    + " SAMPLE BY 1h"},
            {"b", "", "SELECT ts AS b, avg(px) AS q, min(ts) AS n, max(note) AS f, max(sym) AS sym"
                    + " FROM trades WHERE sym = 'a' SAMPLE BY 3h"},
            {"b", "", "SELECT date_trunc('week', ts) AS b, sym, sum(qty) AS q, max(px) AS n FROM trades GROUP BY b,"
                    + " sym HAVING count(*) > 1 ORDER BY q DESC, sym"},
            {"b", "", "SELECT sym, timestamp_floor('5h', ts) AS b, percentile_cont(px, 0.5) AS q, count(note) AS n"
                    + " FROM trades GROUP BY sym, b"},
            {"b", "", "SELECT t.b AS b, t.sym AS sym, t.q AS q, u.p AS n FROM (SELECT timestamp_floor('2h', ts) AS b,"
                    + " sym, sum(qty) AS q FROM trades GROUP BY b, sym) t LEFT JOIN (SELECT timestamp_floor('2h', ts)"
                    + " AS b, sym, max(px) AS p FROM quotes GROUP BY b, sym) u ON t.b = u.b AND t.sym = u.sym"},
            {"b", "", "SELECT t.ts AS b, t.sym, t.qty AS q, q.px AS n, t.note FROM trades t ASOF JOIN quotes q ON"
                    + " (sym) TOLERANCE 45m"},
            {"b", "", "SELECT t.ts AS b, t.sym, t.qty AS q, q.px AS n FROM trades t ASOF JOIN quotes q TOLERANCE 45m"
                    + " WHERE q.px > 300 ORDER BY t.ts DESC, q"},
            {"b", "", "SELECT timestamp_floor('1h', t.ts) AS b, t.sym AS sym, sum(q.px) AS q, count(*) AS n FROM"
                    + " trades t ASOF JOIN (SELECT ts, sym, px FROM quotes WHERE px > 200) q ON (sym) TOLERANCE 2h"
                    + " GROUP BY b, sym"},
            {"b", "", "SELECT t.ts AS b, t.sym AS sym, t.qty AS q, u.qty AS n FROM trades t ASOF JOIN trades u ON"
                    + " (sym) TOLERANCE 10m"},
            {"b", "", "SELECT t.ts AS b, t.sym AS sym, t.qty AS q, q.px AS n FROM trades t JOIN quotes q ON"
                    + " timestamp_floor('1h', t.ts) = timestamp_floor('1h', q.ts) AND t.sym = q.sym AND t.qty > 500"},
            {"b", "", "SELECT q.ts AS b, t.sym AS sym, t.qty AS q, q.px AS n FROM trades t JOIN quotes q ON"
                    + " timestamp_floor('30m', t.ts) = timestamp_floor('30m', q.ts) WHERE q.px > 800"},
            {"b", "", "WITH d AS (SELECT ts AS b, sym, sum(qty) AS q FROM trades SAMPLE BY 1d) SELECT b, sym, q,"
                    + " q * 2 AS n FROM d WHERE q > 10"},
            {"b", "FULL REFRESH ", "SELECT ts AS b, sym, qty AS q, row_number() OVER (PARTITION BY sym ORDER BY ts,"
                    + " qty) AS n FROM trades"},
            {"b", "FULL REFRESH ", "SELECT max(ts) AS b, sym, max(qty) AS q, count(*) AS n FROM trades GROUP BY sym"},
            {"b", "FULL REFRESH ", "SELECT ts AS b, sym, qty AS q, 1 AS n FROM trades UNION ALL SELECT ts, sym, px,"
                    + " 2 FROM quotes"},
            {"b", "FULL REFRESH ", "SELECT t.ts AS b, t.sym AS sym, t.qty AS q, q.px AS n FROM trades t LEFT JOIN"
                    + " quotes q ON t.ts = q.ts AND t.sym = q.sym"},
            {"b", "FULL REFRESH ", "SELECT ts AS b, sym, qty AS q, px AS n FROM trades LATEST ON ts PARTITION BY sym"},
    };

    // {v} is the view, {o} the view's time order, {t} and {u} instants, {b} its time column
    private static final String[] READS = {
            "SELECT * FROM {v}{o}",
            "SELECT * FROM {v} WHERE b >= '{t}'{o}",
            "SELECT * FROM {v} WHERE b < '{t}'{o}",
            "SELECT * FROM {v} WHERE b >= '{t}' AND b < '{u}'{o}",
            "SELECT * FROM {v} WHERE b = '{t}'{o}",
            "SELECT * FROM {v} WHERE b > '{t}' AND b < '{t}'{o}",
            "SELECT * FROM {v} WHERE b IN ('{t}', '{u}'){o}",
            "SELECT * FROM {v} WHERE b >= '{t}' OR q > 700{o}",
            "SELECT * FROM {v} WHERE sym = 'b' AND b BETWEEN '{t}' AND '{u}'{o}",
            "SELECT b, q, n FROM {v} ORDER BY b DESC, q, n",
            "SELECT b FROM {v} ORDER BY b DESC LIMIT 7",
            "SELECT b FROM {v} WHERE b < '{u}' ORDER BY b DESC LIMIT 5",
            "SELECT b FROM {v} ORDER BY b LIMIT 7",
            "SELECT b FROM {v} ORDER BY b LIMIT -4",
            "SELECT count(*), min(b), max(b), sum(q), max(n) FROM {v}",
            "SELECT count(*), min(b), max(b) FROM {v} WHERE b >= '{t}'",
            "SELECT count(*) FROM {v}",
            "SELECT max(b) FROM {v}",
            "SELECT sym, count(*) AS c, sum(q) FROM {v} GROUP BY sym ORDER BY sym",
            "SELECT DISTINCT sym FROM {v} ORDER BY sym",
            "SELECT b, count(*) AS c, sum(q) AS s FROM (SELECT * FROM {v}{o}) SAMPLE BY 1d",
            "SELECT date_trunc('day', b) AS d, count(*), max(q) FROM {v} WHERE b >= '{t}' GROUP BY d ORDER BY d",
            "SELECT x.b, x.q, y.q FROM {v} x JOIN {v} y ON x.b = y.b AND x.sym = y.sym ORDER BY x.b, x.q, y.q",
            "SELECT x.b, x.q, y.n FROM {v} x LEFT JOIN {v} y ON x.b = y.b AND x.sym = y.sym AND y.b >= '{t}' ORDER"
                    + " BY x.b, x.q, y.n",
            "WITH d AS (SELECT * FROM {v} WHERE b >= '{t}') SELECT x.b, x.c, y.m FROM (SELECT b, count(*) AS c FROM d"
                    + " GROUP BY b) x JOIN (SELECT b, max(q) AS m FROM d GROUP BY b) y ON x.b = y.b ORDER BY x.b",
            "WITH d AS (SELECT * FROM {v}) SELECT b, q FROM d WHERE b < '{t}' UNION ALL SELECT b, q FROM d WHERE b >="
                    + " '{u}' ORDER BY b, q",
            "SELECT t.ts, t.qty, v.q FROM trades t JOIN {v} v ON t.ts = v.b AND t.sym = v.sym ORDER BY t.ts, t.qty,"
                    + " v.q",
            "SELECT t.ts, t.qty, v.b, v.q FROM trades t JOIN {v} v ON timestamp_floor('1h', t.ts) = v.b WHERE v.b >="
                    + " '{t}' AND t.qty > 900 ORDER BY t.ts, t.qty, v.q",
            "SELECT sym, max(b) AS b FROM (SELECT sym, b FROM {v} WHERE sym IS NOT NULL LATEST ON b PARTITION BY sym)"
                    + " GROUP BY sym ORDER BY sym",
            "SELECT count(*) FROM trades WHERE sym IN (SELECT sym FROM {v} WHERE q > 700)",
            "SELECT count(*) FROM trades WHERE ts IN (SELECT b FROM {v})",
            "SELECT b, q, sum(q) OVER (PARTITION BY sym ORDER BY b, q, n) AS w FROM {v} ORDER BY b, q, w",
            "SELECT b, q FROM {v} EXCEPT SELECT b, q FROM {v} WHERE b < '{t}' ORDER BY b, q",
            "SELECT b, q FROM {v} WHERE sym IS NULL ORDER BY b, q",
            "SELECT sym || 'x' AS s, q FROM {v} WHERE q % 3 = 1 AND n IS NOT NULL ORDER BY s, q",
    };

    @TempDir
    private Path root;

    /// Random rows, random changes, a refresh of a random range between them, for each view.
    @Test
    void aReadAnswersWhatTheQueryAnswers() {
        System.out.println("diff seed " + SEED);
        final Random random = new Random(SEED);
        final Map<String, String> wrong = new LinkedHashMap<>();
        int cases = 0;
        final Map<String, Integer> failing = new TreeMap<>();
        for (final boolean nanos : new boolean[] {false, true}) {
            for (int v = 0; v < VIEWS.length; v++) {
                final String name = (nanos ? "ns " : "us ") + v;
                try (final Store store = Store.open(root.resolve((nanos ? "n" : "u") + v))) {
                    base(store, random, nanos);
                    run(store, "CREATE MATERIALIZED VIEW v " + VIEWS[v][1] + "AS " + VIEWS[v][2]);
                    for (int round = 0; round < ROUNDS; round++) {
                        for (final String read : READS) {
                            final String t = instant(random);
                            final String u = instant(random);
                            final String sql = read.replace("{t}", t).replace("{u}", u)
                                    .replace("{o}", " ORDER BY b, sym, q, n");
                            final String query = VIEWS[v][2];
                            final String expected = outcome(store, sql.replace("{v}", '(' + query + ')'));
                            final String actual = outcome(store, sql.replace("{v}", "v"));
                            cases++;
                            if (expected.startsWith("fails")) {
                                failing.merge(read + " -> " + expected, 1, Integer::sum);
                            }
                            if (!expected.equals(actual)) {
                                wrong.putIfAbsent(name + " " + read, "round " + round + ", " + sql + "\n  expected "
                                        + around(expected, actual) + "\n  got      " + around(actual, expected));
                            }
                        }
                        change(store, random, nanos);
                        try {
                            refresh(store, random, round);
                        } catch (final CdbException e) {
                            wrong.putIfAbsent(name + " refresh", "round " + round + " " + e.getMessage());
                        }
                        if (random.nextBoolean()) {
                            change(store, random, nanos);
                        }
                    }
                } catch (final CdbException e) {
                    wrong.put(name, e.getMessage());
                }
            }
        }
        System.out.println("diff cases " + cases + ", failing as the query " + failing.values().stream()
                .mapToInt(Integer::intValue).sum());
        failing.forEach((read, count) -> System.out.println("BOTH " + count + ' ' + read));
        wrong.forEach((read, why) -> System.out.println("DIFF " + read + ": " + why));
        assertThat(wrong.keySet()).as("seed " + SEED).isEmpty();
    }

    // the part of text around the first difference
    private static String around(final String text, final String other) {
        int i = 0;
        while (i < text.length() && i < other.length() && text.charAt(i) == other.charAt(i)) {
            i++;
        }
        return "@" + i + " " + text.substring(Math.max(0, i - 80), Math.min(text.length(), i + 160)).replace('\n', '/');
    }

    private static void base(final Store store, final Random random, final boolean nanos) {
        final String type = nanos ? "TIMESTAMP_NS" : "TIMESTAMP";
        run(store, "CREATE TABLE trades (ts " + type + ", sym SYMBOL, qty LONG, px DOUBLE, note VARCHAR) TIMESTAMP(ts)"
                + " PARTITION BY DAY");
        run(store, "CREATE TABLE quotes (ts " + type + ", sym SYMBOL, px LONG) TIMESTAMP(ts) PARTITION BY DAY");
        insert(store, random, nanos, "trades", 160);
        insert(store, random, nanos, "quotes", 160);
    }

    private static void change(final Store store, final Random random, final boolean nanos) {
        final String table = random.nextInt(3) == 0 ? "quotes" : "trades";
        final String where = " WHERE ts >= '" + instant(random) + "' AND " + ("quotes".equals(table) ? "px" : "qty")
                + " % 7 = " + random.nextInt(7);
        switch (random.nextInt(5)) {
            case 0 -> run(store, "DELETE FROM " + table + where);
            case 1 -> run(store, "UPDATE " + table + " SET sym = 'c'" + where);
            default -> insert(store, random, nanos, table, 1 + random.nextInt(3));
        }
    }

    private static void insert(final Store store, final Random random, final boolean nanos, final String table,
            final int rows) {
        final StringBuilder sql = new StringBuilder("INSERT INTO ").append(table).append(" VALUES ");
        for (int i = 0; i < rows; i++) {
            final long micros = micros(random);
            sql.append(i == 0 ? "(" : ", (").append(nanos ? micros * 1000L + random.nextInt(1000) + "::TIMESTAMP_NS"
                    : micros + "::TIMESTAMP").append(", ")
                    .append(random.nextInt(8) == 0 ? "NULL" : "'" + (char) ('a' + random.nextInt(4)) + '\'')
                    .append(", ").append(random.nextInt(1000));
            if ("trades".equals(table)) {
                sql.append(", ").append(random.nextInt(9) == 0 ? "NULL" : random.nextInt(100) + ".25").append(", ")
                        .append(random.nextInt(5) == 0 ? "NULL" : "'n" + random.nextInt(50) + '\'');
            }
            sql.append(')');
        }
        run(store, sql.toString());
    }

    private static String instant(final Random random) {
        return Instant.EPOCH.plus(micros(random), ChronoUnit.MICROS).toString();
    }

    // six days, often on a round hour, so that rows tie and buckets are hit at their edges
    private static long micros(final Random random) {
        final long hour = START + random.nextInt(6 * 24) * 3_600_000_000L;
        return switch (random.nextInt(5)) {
            case 0 -> hour;
            case 1 -> hour - 1;
            default -> hour + random.nextInt(60) * 60_000_000L;
        };
    }

    private static String outcome(final Store store, final String sql) {
        try {
            final ParallelRows.Answer a = ParallelRows.drain(Executor.open(ParallelRows.plan(store, sql, NOW), store,
                    NOW));
            final StringBuilder rows = new StringBuilder();
            a.fields().forEach(f -> rows.append(f.name()).append(':').append(f.type()).append(' '));
            for (int r = 0; r < a.rows(); r++) {
                rows.append('\n');
                for (int c = 0; c < a.fields().size(); c++) {
                    final CdbType type = a.fields().get(c).type();
                    final long bits = a.bits()[c] == null ? 0L : a.bits()[c][r];
                    rows.append(a.texts()[c] != null ? a.texts()[c][r]
                            : type == CdbType.DOUBLE ? rounded(Double.longBitsToDouble(bits))
                            : String.valueOf(bits)).append('|');
                }
            }
            return rows.toString();
        } catch (final CdbException e) {
            return "fails " + e.getMessage();
        }
    }

    // the order of a sum of doubles is not fixed: its last bits are not compared
    private static String rounded(final double value) {
        return Double.isFinite(value) ? String.format(Locale.ROOT, "%.9g", value) : String.valueOf(value);
    }

    private static void refresh(final Store store, final Random random, final int round) {
        if (round == 0 || random.nextInt(4) == 0) {
            run(store, "REFRESH MATERIALIZED VIEW v");
        } else if (random.nextBoolean()) {
            final String a = instant(random);
            final String b = instant(random);
            run(store, "REFRESH MATERIALIZED VIEW v RANGE '" + (a.compareTo(b) < 0 ? a : b) + "' TO '"
                    + (a.compareTo(b) < 0 ? b : a) + '\'');
        }
    }

    private static void run(final Store store, final String sql) {
        Executor.execute((Plan.Change) Planner.plan(Parser.parse(sql), store::def, NOW), store, NOW);
    }
}

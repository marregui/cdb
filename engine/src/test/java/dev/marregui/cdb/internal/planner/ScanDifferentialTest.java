package dev.marregui.cdb.internal.planner;

import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.ArraySamples;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.UuidSamples;
import dev.marregui.cdb.internal.catalog.Catalog;
import dev.marregui.cdb.internal.exec.Executor;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.plan.PlanText;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;

/// Random tables and random queries over them: every query answers the same rows in the same order with the scan's
/// terms, newest-first reads and sort limits as planned, and with all of them taken out of the plan. Seed in the
/// output; replay with `-Dcdb.scan.seed=<seed>`.
class ScanDifferentialTest {

    private static final long NOW = Times.parse("2026-11-15T12:00:00", 0);
    private static final long BASE = Times.parse("2026-11-15T00:00:00", 0);
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'")
            .withZone(ZoneOffset.UTC);
    private static final String[] OPS = {"=", "!=", "<", "<=", ">", ">="};
    private static final Pattern COLUMN = Pattern.compile("(?<!['\\w])(ts|at|x|d|s|v|b)(?!['\\w])");
    private static final Pattern TIME = Pattern.compile("\\bts\\b");
    // true of every row, but by a call that may be refused, which keeps every condition beside it where it is written
    private static final String GUARD = " AND dateadd('y', 0, " + iso(BASE) + ") = " + iso(BASE);
    private static final int SHAPES = 12;
    private static final int TABLES = 10;
    private static final int QUERIES = 60;
    private static final int MOVED_TABLES = 4;

    @TempDir
    private Path root;

    private static String iso(final long micros) {
        return '\'' + ISO.format(Instant.EPOCH.plusNanos(micros * 1_000)) + '\'';
    }

    private static void run(final Store store, final String sql) {
        Executor.execute((Plan.Change) Planner.plan(Parser.parse(sql), store::def, NOW), store, NOW);
    }

    /// Every row of `plan` run on `store`, each cell as its raw value (NULL as its sentinel).
    private static List<List<Object>> rows(final Plan plan, final Store store) {
        final List<List<Object>> out = new ArrayList<>();
        try (final Cursor cursor = Executor.open(plan, store, NOW)) {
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
        }
        return out;
    }

    /// `plan` with no scan terms, every scan and LATEST ON in time order, and every sort unbounded.
    private static Plan plain(final Plan plan) {
        return switch (plan) {
            case Plan.Scan(final String table, final int[] columns, final long from, final long to,
                           final List<Plan.ScanTerm> _, final boolean _, final List<?> _, final boolean nanos,
                           final Plan.TimeRanges _) ->
                    new Plan.Scan(table, columns, from, to, List.of(), false, plan.fields(), nanos);
            case Plan.Filter(final Plan child, final Bound predicate) -> new Plan.Filter(plain(child), predicate);
            case Plan.Project(final Plan child, final List<Bound> exprs, final List<?> _) ->
                    new Plan.Project(plain(child), exprs, plan.fields());
            case Plan.LatestOn(final Plan child, final int ts, final int[] partition, final boolean _) ->
                    new Plan.LatestOn(plain(child), ts, partition, false);
            case Plan.Sort(final Plan child, final List<Plan.SortKey> keys, final long _) ->
                    new Plan.Sort(plain(child), keys, -1);
            case Plan.Limit(final Plan child, final long lo, final long hi) -> new Plan.Limit(plain(child), lo, hi);
            case Plan.Shared(final String name, final Plan child) -> new Plan.Shared(name, plain(child));
            case Plan.Window(final Plan child, final List<Bound.WindowCall> calls, final List<?> _) ->
                    new Plan.Window(plain(child), calls, plan.fields());
            case Plan.Source _, Plan.FileScan _, Plan.Aggregate _, Plan.SampleBy _, Plan.Distinct _, Plan.SetOp _,
                 Plan.Join _,
                 Plan.AsOfJoin _, Plan.JsonEach _, Plan.CreateTable _, Plan.Update _, Plan.Insert _, Plan.AddColumns _,
                 Plan.SetTtl _, Plan.SetCompression _, Plan.SetJsonSchema _, Plan.Explain _,
                 Plan.DropTable _, Plan.Truncate _, Plan.DropPartitions _, Plan.Delete _,
                 Plan.DropColumn _, Plan.RenameColumn _, Plan.Backup _, Plan.CreateView _, Plan.DropView _,
                 Plan.SetRefresh _, Plan.RefreshView _ -> plan;
            case Plan.ViewScan v -> new Plan.ViewScan(v.view(), (Plan.Scan) plain(v.stored()), plain(v.query()),
                    v.timestamp(), v.inputs());
        };
    }

    private static int termCount(final Plan plan) {
        return switch (plan) {
            case Plan.Scan(final String _, final int[] _, final long _, final long _,
                           final List<Plan.ScanTerm> terms, final boolean _, final List<?> _, final boolean _,
                           final Plan.TimeRanges _) -> terms.size();
            case Plan.Filter(final Plan child, final Bound _) -> termCount(child);
            case Plan.Project(final Plan child, final List<Bound> _, final List<?> _) -> termCount(child);
            case Plan.LatestOn(final Plan child, final int _, final int[] _, final boolean _) -> termCount(child);
            case Plan.Sort(final Plan child, final List<Plan.SortKey> _, final long _) -> termCount(child);
            case Plan.Limit(final Plan child, final long _, final long _) -> termCount(child);
            case Plan.Shared(final String _, final Plan child) -> termCount(child);
            case Plan.Window(final Plan child, final List<Bound.WindowCall> _, final List<?> _) -> termCount(child);
            case Plan.Source _, Plan.FileScan _, Plan.Aggregate _, Plan.SampleBy _, Plan.Distinct _, Plan.SetOp _,
                 Plan.Join _,
                 Plan.AsOfJoin _, Plan.JsonEach _, Plan.CreateTable _, Plan.Update _, Plan.Insert _, Plan.AddColumns _,
                 Plan.SetTtl _, Plan.SetCompression _, Plan.SetJsonSchema _, Plan.Explain _,
                 Plan.DropTable _, Plan.Truncate _, Plan.DropPartitions _, Plan.Delete _,
                 Plan.DropColumn _, Plan.RenameColumn _, Plan.Backup _, Plan.CreateView _, Plan.DropView _,
                 Plan.SetRefresh _, Plan.RefreshView _ -> 0;
            case Plan.ViewScan v -> termCount(v.stored()) + termCount(v.query());
        };
    }

    private static String pick(final Random random, final String... options) {
        return options[random.nextInt(options.length)];
    }

    /// A table of random rows over a few hours, one partition an hour; timestamps strictly rising when `unique`, else
    /// with runs of equal ones. At most `most` rows. Returns its last timestamp.
    private static long table(
            final Store store,
            final String name,
            final Random random,
            final boolean unique,
            final int most
    ) {
        run(store, "CREATE TABLE " + name + " (ts TIMESTAMP, x LONG, d DOUBLE, s SYMBOL, v VARCHAR, b BOOLEAN,"
                + " at TIMESTAMP) TIMESTAMP(ts) PARTITION BY HOUR");
        final int rows = 1 + random.nextInt(most);
        final long step = 1 + random.nextInt(20_000_000);
        long ts = BASE + random.nextInt(1_000_000);
        StringBuilder sql = new StringBuilder();
        for (int i = 0; i < rows; i++) {
            ts += unique ? 1 + random.nextLong(step) : random.nextInt(3) == 0 ? 0 : random.nextLong(step);
            sql.append(sql.isEmpty() ? "INSERT INTO " + name + " VALUES " : ", ").append('(').append(iso(ts))
                    .append(", ").append(random.nextInt(6) == 0 ? "NULL" : String.valueOf(random.nextInt(11) - 5))
                    .append(", ").append(pick(random, "NULL", "0.0", "-0.0", "1.5", "-2.5", "3.0", "0.5", "-4.0"))
                    .append(", ").append(pick(random, "NULL", "'a'", "'b'", "'c'"))
                    .append(", ").append(pick(random, "NULL", "'p'", "'q'"))
                    .append(", ").append(random.nextBoolean())
                    .append(", ").append(random.nextInt(4) == 0 ? "NULL" : iso(BASE + random.nextLong(10_800_000_000L)))
                    .append(')');
            if (sql.length() > 50_000 || i == rows - 1) {
                run(store, sql.toString());
                sql = new StringBuilder();
            }
        }
        return ts;
    }

    private static String term(final Random random, final long first, final long last) {
        final String op = pick(random, OPS);
        final long at = first + random.nextLong(Math.max(1, last - first + 2));
        return switch (random.nextInt(18)) {
            case 0 -> "x " + op + ' ' + (random.nextInt(13) - 6);
            case 1 -> (random.nextInt(13) - 6) + " " + op + " x";
            case 2 -> "d " + op + ' ' + pick(random, "1.5", "-2.5", "0.0", "-0.0", "2", "0", "3.0", "-1");
            case 3 -> "s " + pick(random, "=", "!=") + ' ' + pick(random, "'a'", "'b'", "'zz'", "NULL");
            case 4 -> "v " + pick(random, "=", "!=", "<", ">=") + ' ' + pick(random, "'p'", "'q'", "'zz'");
            case 5 -> "x BETWEEN " + (random.nextInt(13) - 6) + " AND " + (random.nextInt(13) - 6);
            case 6 -> "d BETWEEN " + pick(random, "-2.5", "0.5", "-0.0") + " AND " + pick(random, "3.0", "-1.5", "1");
            case 7 -> "ts " + op + ' ' + iso(at);
            case 8 -> "at " + op + ' ' + iso(at);
            case 9 -> "(x " + op + " 1 OR s = 'a')";
            case 10 -> "x * 2 " + op + " 2";
            case 11 -> "x " + op + " NULL";
            case 12 -> "b = " + random.nextBoolean();
            case 13 -> "x " + op + ' ' + pick(random, "1.5", "-2.5", "0.0", "-0.0", "3.0");
            case 14 -> "s " + pick(random, "IN", "NOT IN") + ' '
                    + pick(random, "('a')", "('zz')", "(NULL)", "('a', 'b')");
            case 15 -> "(ts < " + iso(at) + " OR ts " + pick(random, "=", ">", ">=") + ' '
                    + iso(first + random.nextLong(Math.max(1, last - first + 2))) + ')';
            case 16 -> "ts IN (" + iso(at) + ", " + iso(first + random.nextLong(Math.max(1, last - first + 2))) + ')';
            default -> "ts BETWEEN " + iso(at) + " AND " + iso(first + random.nextLong(Math.max(1, last - first + 2)));
        };
    }

    /// `term` with each of its columns read from `alias`.
    private static String of(final String alias, final String term) {
        return COLUMN.matcher(term).replaceAll(alias + ".$1");
    }

    /// A query over `l` and `r` with a condition over a join, a set operation, a grouping, a window or a subquery, each
    /// condition followed by `guard`.
    private static String shape(final Random random, final int kind, final long last, final String guard) {
        final boolean kept = !guard.isEmpty();
        final String one = open(term(random, BASE, last), kept);
        final String other = open(term(random, BASE, last), kept);
        final String both = " WHERE " + of("a", one) + " AND " + of("b", other) + guard;
        final String time = iso(BASE + random.nextLong(last - BASE + 1));
        return switch (kind) {
            case 0 -> "SELECT a.ts, a.x, b.ts, b.v, b.d FROM l a JOIN r b ON a.s = b.s AND a.x = b.x" + both;
            case 1 -> "SELECT a.ts, a.x, b.ts, b.v, b.d FROM l a LEFT JOIN r b ON a.s = b.s AND "
                    + of("b", other) + " WHERE " + of("a", one) + " AND "
                    + of("b", open(term(random, BASE, last), kept)) + guard;
            case 2 -> "SELECT a.ts, b.ts, a.x + b.x FROM l a CROSS JOIN r b" + both + " AND a.x < b.x";
            case 3 -> "SELECT a.ts, b.ts, b.x FROM l a ASOF JOIN r b ON s" + both;
            case 4 -> "SELECT a.ts, b.ts, b.x FROM l a JOIN r b ON a.s = b.s AND b.ts "
                    + pick(random, "BETWEEN dateadd('s', -20, a.ts) AND dateadd('s', 20, a.ts)", ">= a.ts", "< a.ts")
                    + both;
            case 5 -> "SELECT * FROM (SELECT * FROM l " + pick(random, "UNION ALL", "UNION", "EXCEPT", "INTERSECT")
                    + " SELECT * FROM r) WHERE " + one + guard;
            case 6 -> "SELECT * FROM (SELECT s, x, count() n, min(ts) ts FROM l WHERE " + one + guard
                    + " GROUP BY s, x) WHERE x " + pick(random, OPS) + " 1 AND " + open("ts >= ", kept) + time + guard;
            case 7 -> "SELECT * FROM (SELECT *, row_number() OVER (PARTITION BY s ORDER BY ts) n FROM l WHERE " + one
                    + guard + ") WHERE " + other + guard;
            case 8 -> "SELECT ts, x FROM l WHERE x IN (SELECT x FROM r WHERE " + one + guard + ") AND " + other + guard;
            case 9 -> "SELECT * FROM (SELECT ts, s, sum(x) x FROM l SAMPLE BY 1m) WHERE ts " + pick(random, OPS) + ' '
                    + time + guard;
            case 10 -> "SELECT ts, x FROM l WHERE " + open("ts ", kept) + pick(random, OPS) + " dateadd('"
                    + pick(random, "h", "m", "s", "u") + "', " + (random.nextInt(9) - 4) + ", " + time + ')' + guard;
            default -> "SELECT ts, x FROM l WHERE " + open(pick(random, "ts", "at"), kept) + ' ' + pick(random, OPS)
                    + " CAST(" + time + " AS TIMESTAMP_NS)" + guard;
        };
    }

    /// `term`, and when it is of the `kept` query with the table's time as a sum, which bounds no scan: the two plans
    /// would else read the same range, found by the same code.
    private static String open(final String term, final boolean kept) {
        return kept ? TIME.matcher(term).replaceAll("(ts + 0)") : term;
    }

    private static List<String> sorted(final List<List<Object>> rows) {
        return rows.stream().map(List::toString).sorted().toList();
    }

    private static String query(final Random random, final String table, final boolean unique, final long last) {
        final StringBuilder sql = new StringBuilder("SELECT ")
                .append(pick(random, "*", "x, d, s", "ts, v, at"))
                .append(" FROM ").append(table);
        final int terms = random.nextInt(4);
        for (int i = 0; i < terms; i++) {
            sql.append(i == 0 ? " WHERE " : " AND ").append(term(random, BASE, last));
        }
        final int tail = random.nextInt(unique ? 4 : 3);
        if (tail == 1) {
            sql.append(" ORDER BY ").append(pick(random, "x", "x DESC", "d, x", "s DESC", "ts DESC"));
            sql.append(random.nextBoolean() ? " LIMIT " + random.nextInt(50)
                    : " LIMIT " + random.nextInt(10) + ", " + random.nextInt(60));
        } else if (tail == 2) {
            sql.append(" LIMIT ").append(random.nextBoolean() ? random.nextInt(40) : -1 - random.nextInt(40));
        } else if (tail == 3) {
            // equal timestamps pick a row per order of reading until LATEST ON reads newest first, so only on unique
            sql.replace(0, sql.indexOf(" FROM "), "SELECT *");
            sql.append(" LATEST ON ts PARTITION BY ").append(pick(random, "s", "v", "s, v"));
        }
        return sql.toString();
    }

    private static int sameAnswers(final Store store, final String table, final String where) {
        final String sql = "SELECT * FROM " + table + " WHERE " + where;
        final Plan planned = Planner.plan(Parser.parse(sql), store::def, NOW);
        final Plan reference = Planner.plan(Parser.parse(sql), store::def, NOW, Catalog::fields, false);
        final List<List<Object>> want = rows(plain(reference), store);
        assertThat(rows(planned, store)).as(sql).isEqualTo(want);
        return want.size();
    }

    /// Every operator, either way round, between a LONG column and fractions, whole doubles, both zeros and the doubles
    /// around 2^53, over rows on both sides of each, NULL and the largest LONG: as the filter alone answers.
    @Test
    void aLongAgainstADoubleAnswersAsTheFilterAtEveryEdge() {
        try (final Store store = Store.open(root)) {
            run(store, "CREATE TABLE e (ts TIMESTAMP, x LONG) TIMESTAMP(ts) PARTITION BY HOUR");
            run(store, "INSERT INTO e VALUES (1, NULL), (2, -9223372036854775807), (3, -9007199254740993),"
                    + " (4, -9007199254740992), (5, -9007199254740991), (6, -91), (7, -90), (8, -1), (9, 0), (10, 1),"
                    + " (11, 90), (12, 91), (13, 9007199254740990), (14, 9007199254740991), (15, 9007199254740992),"
                    + " (16, 9007199254740993), (17, 9223372036854775807)");
            int answered = 0;
            for (final String value : List.of("90.0", "90.5", "-90.0", "-90.5", "0.0", "-0.0", "0.5", "-0.5",
                    "9007199254740990.0", "9007199254740991.0", "9007199254740992.0", "9007199254740994.0",
                    "-9007199254740991.0", "-9007199254740992.0", "1e300", "-1e300")) {
                for (final String op : OPS) {
                    answered += sameAnswers(store, "e", "x " + op + ' ' + value);
                    answered += sameAnswers(store, "e", value + ' ' + op + " x");
                }
            }
            assertThat(answered).isPositive();
        }
    }

    /// A TIMESTAMP past what a TIMESTAMP_NS can hold counts as the last instant of that type, for the scan as for the
    /// filter: a row of that instant is not before it.
    @Test
    void aTimestampPastTheNanosecondsAnswersAsTheFilter() {
        try (final Store store = Store.open(root)) {
            run(store, "CREATE TABLE n (ts TIMESTAMP, at TIMESTAMP_NS) TIMESTAMP(ts) PARTITION BY HOUR");
            run(store, "INSERT INTO n VALUES (1, NULL), (2, 0), (3, 9223372036854775807)");
            for (final String where : List.of("at < CAST('9999-12-31' AS TIMESTAMP)",
                    "at != CAST('9999-12-31' AS TIMESTAMP)")) {
                assertThat(sameAnswers(store, "n", where)).as(where).isOne();
            }
        }
    }

    private static Bound call(final String function, final Bound... args) {
        return new Bound.Call(function, List.of(args), CdbType.BOOLEAN);
    }

    /// Bounds on a designated timestamp of either unit at its first, last and inner instants, alone and in pairs, over
    /// rows stamped with them: the scan's range and its spans answer as the filter does. The bounds are built, not
    /// written, as SQL has no text for the last microseconds.
    @Test
    void aTimeBoundAnswersAsTheFilterAtEveryEdge() {
        final long max = Long.MAX_VALUE;
        final long[] instants = {Long.MIN_VALUE + 1, -1, 0, 999, 1_000, 1_001, max - 808, max - 807, max - 2, max - 1,
                max};
        try (final Store store = Store.open(root)) {
            for (final CdbType type : List.of(CdbType.TIMESTAMP, CdbType.TIMESTAMP_NS)) {
                final String name = type + "_edges";
                run(store, "CREATE TABLE " + name + " (ts " + type + ", x LONG) TIMESTAMP(ts) PARTITION BY YEAR");
                run(store, "INSERT INTO " + name + " VALUES (-1, 1), (0, 2), (999, 3), (1000, 4), (1000, 5), (1001, 6),"
                        + " (9223372036854775000, 7), (9223372036854775805, 8), (9223372036854775806, 9),"
                        + " (9223372036854775807, 10)");
                final Bound ts = new Bound.Column(0, type);
                final Bound other = call(">", new Bound.Column(1, CdbType.LONG),
                        new Bound.Constant(2.5, CdbType.DOUBLE));
                final List<Bound> predicates = new ArrayList<>();
                final List<Bound> lists = new ArrayList<>();
                for (final long instant : instants) {
                    final Bound one = new Bound.Constant(instant, type);
                    for (final String op : OPS) {
                        predicates.add(call(op, ts, one));
                        predicates.add(call(op, one, ts));
                        predicates.add(call("and", call(op, ts, one), other));
                    }
                    for (final long second : instants) {
                        final Bound two = new Bound.Constant(second, type);
                        predicates.add(call("between", ts, one, two));
                        predicates.add(call("and", call(">=", ts, one), call("<", ts, two)));
                        lists.add(call("in", ts, one, two));
                        lists.add(call("or", call("<=", ts, one), call(">", ts, two)));
                        lists.add(call("or", call("<", ts, one), call("=", ts, two)));
                    }
                }
                int scansAlone = 0;
                for (final Bound predicate : predicates) {
                    final Plan.Scan scan = Planner.scan(store.def(name));
                    final Plan planned = Pushdown.filter(Planner.of(store::def, NOW, true), scan, predicate, 0);
                    assertThat(rows(planned, store)).as("%s", predicate)
                            .isEqualTo(rows(new Plan.Filter(scan, predicate), store));
                    scansAlone += planned instanceof Plan.Scan ? 1 : 0;
                }
                assertThat(scansAlone).as(name).isGreaterThan(predicates.size() / 4);
                int withSpans = 0;
                for (final Bound predicate : lists) {
                    final Plan.Scan scan = Planner.scan(store.def(name));
                    final Plan planned = Pushdown.filter(Planner.of(store::def, NOW, true), scan, predicate, 0);
                    assertThat(rows(planned, store)).as("%s", predicate)
                            .isEqualTo(rows(new Plan.Filter(scan, predicate), store));
                    withSpans += planned instanceof Plan.Filter(final Plan.Scan read, final Bound _)
                            && read.spans() != null ? 1 : 0;
                }
                assertThat(withSpans).as(name).isGreaterThan(lists.size() / 4);
            }
        }
    }

    /// 600 queries over 10 tables, half with equal timestamps: the planned plan and the plain one (planned without scan
    /// shortcuts, every filter kept, sorts unbounded) answer alike, and the
    /// planned plans do carry terms.
    @Test
    void termsAndNewestFirstNeverChangeAnAnswer() {
        final long seed = Long.getLong("cdb.scan.seed", System.nanoTime());
        System.out.println("termsAndNewestFirstNeverChangeAnAnswer seed=" + seed);
        final Random random = new Random(seed);
        int queries = 0;
        int withTerms = 0;
        int answered = 0;
        try (final Store store = Store.open(root)) {
            for (int t = 0; t < TABLES; t++) {
                final boolean unique = t % 2 == 0;
                final String name = "r" + t;
                final long last = table(store, name, random, unique, random.nextBoolean() ? 40 : 3000);
                for (int q = 0; q < QUERIES; q++) {
                    final String sql = query(random, name, unique, last);
                    final Plan planned = Planner.plan(Parser.parse(sql), store::def, NOW);
                    final Plan reference = Planner.plan(Parser.parse(sql), store::def, NOW, Catalog::fields, false);
                    final List<List<Object>> want = rows(plain(reference), store);
                    assertThat(rows(planned, store)).as("seed=%d %s", seed, sql).isEqualTo(want);
                    queries++;
                    withTerms += termCount(planned) > 0 ? 1 : 0;
                    answered += want.isEmpty() ? 0 : 1;
                }
            }
        }
        System.out.println("termsAndNewestFirstNeverChangeAnAnswer queries=" + queries + " withTerms=" + withTerms
                + " answered=" + answered);
        assertThat(queries).isEqualTo(TABLES * QUERIES);
        assertThat(withTerms).isGreaterThan(queries / 4);
        assertThat(answered).isGreaterThan(queries / 4);
    }

    /// Conditions over joins, set operations, groupings, windows and subqueries: the plan that moves them to the scans
    /// answers the rows of the plan that cannot move any, as each has a term beside it that may be refused.
    @Test
    void aConditionMovedBelowAStepNeverChangesAnAnswer() {
        final long seed = Long.getLong("cdb.scan.seed", System.nanoTime());
        System.out.println("aConditionMovedBelowAStepNeverChangesAnAnswer seed=" + seed);
        final Random random = new Random(seed);
        final int[] answered = new int[SHAPES];
        int withTerms = 0;
        // a shape that kept no row of the tables so far gets more of them: some conditions keep few
        for (int t = 0; t < MOVED_TABLES || t < 10 * MOVED_TABLES && Arrays.stream(answered).anyMatch(n -> n == 0);
                t++) {
            try (final Store store = Store.open(root.resolve("moved" + t))) {
                final long last = Math.max(table(store, "l", random, true, 40), table(store, "r", random, true, 40));
                for (int q = 0; q < QUERIES; q++) {
                    final int kind = q % SHAPES;
                    final long draws = random.nextLong();
                    final String sql = shape(new Random(draws), kind, last, "");
                    final String kept = shape(new Random(draws), kind, last, GUARD);
                    final Plan planned = Planner.plan(Parser.parse(sql), store::def, NOW);
                    final Plan reference = Planner.plan(Parser.parse(kept), store::def, NOW, Catalog::fields, false);
                    final List<String> want = sorted(rows(reference, store));
                    assertThat(sorted(rows(planned, store))).as("seed=%d %s", seed, sql).isEqualTo(want);
                    answered[kind] += want.size();
                    withTerms += PlanText.of(planned).contains(" terms [") ? 1 : 0;
                }
            }
        }
        assertThat(answered).as("seed=%d rows by shape", seed).doesNotContain(0);
        // about a third of the plans; the draw of a seed can fall under a quarter
        assertThat(withTerms).as("seed=%d plans with terms", seed).isGreaterThan(MOVED_TABLES * QUERIES / 10);
    }

    /// A query used twice and run once answers as its text written out twice, whatever steps it is made of.
    @Test
    void aSharedQueryAnswersAsItsTextWrittenTwice() {
        final long seed = Long.getLong("cdb.scan.seed", System.nanoTime());
        System.out.println("aSharedQueryAnswersAsItsTextWrittenTwice seed=" + seed);
        final Random random = new Random(seed);
        try (final Store store = Store.open(root)) {
            final long last = Math.max(table(store, "l", random, true, 60), table(store, "r", random, true, 60));
            for (int q = 0; q < QUERIES; q++) {
                final String where = " WHERE " + term(random, BASE, last);
                final String query = switch (q % 6) {
                    case 0 -> "SELECT s, x, count() n FROM l" + where + " GROUP BY s, x";
                    case 1 -> "SELECT DISTINCT s, x, 1 n FROM l" + where;
                    case 2 -> "SELECT s, x, row_number() OVER (ORDER BY ts) n FROM l" + where;
                    case 3 -> "SELECT b.s, a.x, 1 n FROM l a JOIN r b ON a.s = b.s AND a.x = b.x";
                    case 4 -> "SELECT s, x, 1 n FROM l" + where + " ORDER BY ts DESC LIMIT 7";
                    default -> "SELECT s, x, 1 n FROM l UNION SELECT s, x, 2 n FROM r" + where;
                };
                final String use = "SELECT a.s, a.x, b.x, b.n FROM %s a JOIN %s b ON a.s = b.s WHERE a.x > b.x";
                final String sql = "WITH c AS (" + query + ") " + use.formatted("c", "c");
                final Plan planned = Planner.plan(Parser.parse(sql), store::def, NOW);
                assertThat(PlanText.of(planned)).as("seed=%d %s", seed, sql).contains("Shared c");
                final String twice = use.formatted('(' + query + ')', '(' + query + ')');
                final Plan reference = Planner.plan(Parser.parse(twice), store::def, NOW, Catalog::fields, false);
                assertThat(sorted(rows(planned, store))).as("seed=%d %s", seed, sql)
                        .isEqualTo(sorted(rows(reference, store)));
            }
        }
    }
}

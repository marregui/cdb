package dev.marregui.cdb.internal.exec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbOptions;

import static dev.marregui.cdb.internal.exec.SqlRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// `INSERT INTO t REPLACE WHERE <range> <query>`: the rows of the range go and the query's rows come in one commit;
/// what it refuses leaves the table as it was.
class ReplaceWhereTest {

    private static final String BY_DAY = " TIMESTAMP(ts) PARTITION BY DAY";
    private static final Instant FIRST_DAY = Instant.parse("2026-06-01T00:00:00Z");
    // the days the random rows lie in: a range can leave whole days on both sides
    private static final int DAYS = 6;
    private static final int MINUTES = (int) TimeUnit.DAYS.toMinutes(DAYS);
    // each round makes three tables of at most DAYS days, by hour at most 144 partitions, and takes some seconds
    private static final int ROUNDS = Integer.getInteger("cdb.replace.rounds", 15);
    private static final long PLENTY = 1L << 40;

    @TempDir
    private Path root;

    /// For random tables, ranges and queries the rows left are those a `DELETE` of the range and then the `INSERT`
    /// leave, the count answered is the `INSERT`'s, every file of a partition outside the range is the same file, and
    /// the same statement again leaves the same rows.
    @Test
    void leavesWhatADeleteAndAnInsertLeave() throws IOException {
        final TwoSeedRandom random = TwoSeedRandom.of("cdb.replace", "leavesWhatADeleteAndAnInsertLeave");
        int outsideFiles = 0;
        int replacedRows = 0;
        for (int round = 0; round < ROUNDS; round++) {
            final Path store = root.resolve("s" + round);
            final Range range = range(random);
            final String partition = switch (random.nextInt(5)) {
                case 0 -> "HOUR";
                case 1 -> "NONE";
                default -> "DAY";
            };
            final String columns = " (ts " + (random.percent(30) ? "TIMESTAMP_NS" : "TIMESTAMP") + ", k SYMBOL, v LONG,"
                    + " doc JSON, g LONG GENERATED ALWAYS AS (doc ->> 'g') STORED) TIMESTAMP(ts) PARTITION BY "
                    + partition;
            final String dedup = random.nextBoolean() ? " DEDUP UPSERT KEYS(ts, k)" : "";
            final boolean own = random.percent(30);
            final String query = query(random, range, own);
            final String as = "round " + round + ": REPLACE WHERE " + range.sql() + ' ' + query + " over" + columns
                    + dedup;
            try (final Cdb cdb = Cdb.open(store)) {
                cdb.run("CREATE TABLE a" + columns + dedup);
                cdb.run("CREATE TABLE b" + columns + dedup);
                cdb.run("CREATE TABLE src" + columns);
                for (int batch = random.nextInt(4); batch > 0; batch--) {
                    final String values = values(random, random.between(1, 80));
                    cdb.run("INSERT INTO a (ts, k, v, doc) VALUES " + values);
                    cdb.run("INSERT INTO b (ts, k, v, doc) VALUES " + values);
                }
                cdb.run("INSERT INTO src (ts, k, v, doc) VALUES " + values(random, random.between(1, 80)));
            }
            // the close wrote the log into the partitions: every row has a file of its own by now
            final Map<String, Object> before = files(store.resolve("a"), range, partition);
            try (final Cdb cdb = Cdb.open(store)) {
                cdb.run("DELETE FROM b WHERE " + range.sql());
                // b first: the query may read a, which still holds its rows
                final long inserted = cdb.run("INSERT INTO b (ts, k, v, doc) " + query).updateCount();
                final String replace = "INSERT INTO a (ts, k, v, doc) REPLACE WHERE " + range.sql() + ' ' + query;
                assertThat(cdb.run(replace).updateCount()).as(as).isEqualTo(inserted);
                final List<String> expected = sorted(cdb, "b");
                assertThat(sorted(cdb, "a")).as(as).isEqualTo(expected);
                assertThat(files(store.resolve("a"), range, partition)).as(as).containsAllEntriesOf(before);
                outsideFiles += before.size();
                replacedRows += (int) inserted;
                if (!own) {
                    assertThat(cdb.run(replace).updateCount()).as(as).isEqualTo(inserted);
                    assertThat(sorted(cdb, "a")).as("again, " + as).isEqualTo(expected);
                    assertThat(files(store.resolve("a"), range, partition)).as(as).containsAllEntriesOf(before);
                }
            }
            try (final Cdb cdb = Cdb.open(store)) {
                assertThat(sorted(cdb, "a")).as("reopened, " + as).isEqualTo(sorted(cdb, "b"));
            }
        }
        System.out.println("leavesWhatADeleteAndAnInsertLeave rounds=" + ROUNDS + ", files outside=" + outsideFiles
                + ", rows inserted=" + replacedRows);
        assertThat(outsideFiles).isPositive();
        assertThat(replacedRows).isPositive();
    }

    /// The statement a backfill sends: one day of an hourly table made again from its raw rows, twice with the same
    /// rows, the days beside it kept.
    @Test
    void rebuildsADayOfAnAggregate() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE raw (ts TIMESTAMP, device SYMBOL, rpm LONG)" + BY_DAY);
            cdb.run("CREATE TABLE hourly (ts TIMESTAMP, device SYMBOL, rpm DOUBLE)" + BY_DAY);
            cdb.run("INSERT INTO raw VALUES ('2026-06-01T10:05:00.000000Z', 'a', 10), "
                    + "('2026-06-01T10:35:00.000000Z', 'a', 20), ('2026-06-01T11:00:00.000000Z', 'b', 7), "
                    + "('2026-06-02T00:00:00.000000Z', 'a', 99)");
            cdb.run("INSERT INTO hourly VALUES ('2026-05-31T23:00:00.000000Z', 'a', 1), "
                    + "('2026-06-01T03:00:00.000000Z', 'old', 2), ('2026-06-02T00:00:00.000000Z', 'a', 3)");
            final String rebuild = "INSERT INTO hourly REPLACE WHERE ts IN '2026-06-01' "
                    + "SELECT ts, device, avg(rpm) FROM raw WHERE ts IN '2026-06-01' SAMPLE BY 1h";
            for (int run = 0; run < 2; run++) {
                assertThat(cdb.run(rebuild).updateCount()).isEqualTo(2);
                assertThat(sorted(cdb, "hourly")).containsExactly("2026-05-31T23:00:00Z|a|1.0",
                        "2026-06-01T10:00:00Z|a|15.0", "2026-06-01T11:00:00Z|b|7.0", "2026-06-02T00:00:00Z|a|3.0");
            }
        }
    }

    /// `VALUES`, a column list, a query without rows, a range without rows, one before 1970 and one open at an end.
    @Test
    void takesEveryKindOfSource() {
        try (final Cdb cdb = Cdb.open(root)) {
            seed(cdb);
            assertThat(run(cdb, "REPLACE WHERE ts IN '2026-06-01' VALUES ('2026-06-01T05:00:00.000000Z', 'x', 9)"))
                    .isEqualTo(1);
            assertThat(sorted(cdb, "t")).containsExactly("2026-06-01T05:00:00Z|x|9", "2026-06-02T01:00:00Z|b|2",
                    "2026-06-03T01:00:00Z|c|3");
            assertThat(cdb.run("insert into t (n, ts) replace where ts in ('2026-06-01', '2026-06-03')"
                    + " values (7, '2026-06-03T02:00:00.000000Z')").updateCount()).isEqualTo(1);
            assertThat(sorted(cdb, "t")).containsExactly("2026-06-02T01:00:00Z|b|2", "2026-06-03T02:00:00Z||7");
            assertThat(run(cdb, "REPLACE WHERE ts >= '2026-06-03' SELECT * FROM t WHERE n > 100")).isZero();
            assertThat(sorted(cdb, "t")).containsExactly("2026-06-02T01:00:00Z|b|2");
            assertThat(run(cdb, "REPLACE WHERE ts < '1970-01-01' VALUES ('1969-12-31T00:00:00.000000Z', 'y', 1)"))
                    .isEqualTo(1);
            assertThat(sorted(cdb, "t")).containsExactly("1969-12-31T00:00:00Z|y|1", "2026-06-02T01:00:00Z|b|2");
            assertThat(run(cdb, "REPLACE WHERE ts <= now() VALUES (now(), 'z', 2)")).isEqualTo(1);
            assertThat(rows(cdb.run("SELECT s, n FROM t"))).containsExactly("z|2");
        }
    }

    /// The largest timestamp is an instant like any other: at it and beside it each condition takes the rows a `DELETE`
    /// takes, and lets in the rows it takes.
    @Test
    void theLargestTimestampIsAnInstant() {
        try (final Cdb cdb = Cdb.open(root)) {
            final String max = "9223372036854775807";
            final String before = "9223372036854775806";
            cdb.run("CREATE TABLE e (ts TIMESTAMP, n LONG) TIMESTAMP(ts)");
            final String explain = "EXPLAIN INSERT INTO e REPLACE WHERE ts <= %s SELECT * FROM e";
            assertThat(rows(cdb.run(explain.formatted(max))).getFirst()).contains("replacing [-inf, +inf)");
            assertThat(rows(cdb.run(explain.formatted(before))).getFirst()).contains("replacing [-inf, ")
                    .doesNotContain("+inf");
            for (final String type : List.of("TIMESTAMP", "TIMESTAMP_NS")) {
                for (final String condition : List.of("ts < " + max, "ts <= " + max, "ts = " + max, "ts >= " + max,
                        "ts > " + max, "ts < " + before, "ts <= " + before, "ts > " + before, max + " > ts",
                        "ts = " + before + " OR ts = " + max, "ts < '9999-01-01'", "ts >= '9999-01-01'")) {
                    for (final String table : List.of("a", "b", "src")) {
                        cdb.run("CREATE TABLE " + table + " (ts " + type + ", n LONG) TIMESTAMP(ts)");
                        cdb.run("INSERT INTO " + table + " VALUES (0, 0), (" + before + ", 6), (" + max + ", 7)");
                    }
                    final String as = type + ' ' + condition;
                    final String rows = " SELECT ts, n + 10 FROM src WHERE " + condition;
                    cdb.run("DELETE FROM b WHERE " + condition);
                    cdb.run("INSERT INTO a REPLACE WHERE " + condition + " SELECT * FROM src WHERE n > 100");
                    assertThat(sorted(cdb, "a")).as(as).isEqualTo(sorted(cdb, "b"));
                    cdb.run("INSERT INTO b" + rows);
                    cdb.run("INSERT INTO a REPLACE WHERE " + condition + rows);
                    assertThat(sorted(cdb, "a")).as(as).isEqualTo(sorted(cdb, "b"));
                    for (final String table : List.of("a", "b", "src")) {
                        cdb.run("DROP TABLE " + table);
                    }
                }
            }
        }
    }

    /// `replace` stays the text function and the name of a column and of a table.
    @Test
    void replaceStaysAName() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE replace (ts TIMESTAMP, replace VARCHAR)" + BY_DAY);
            cdb.run("INSERT INTO replace VALUES ('2026-06-01T00:00:00.000000Z', 'ab')");
            cdb.run("INSERT INTO replace (ts, replace) REPLACE WHERE ts IN '2026-06-01' "
                    + "SELECT ts, replace(replace, 'a', 'c') replace FROM replace");
            assertThat(rows(cdb.run("SELECT replace FROM replace"))).containsExactly("cb");
        }
    }

    /// A condition that is no range of the designated timestamp is refused and the message says what is one; so are a
    /// table without a designated timestamp and a statement cut short.
    @Test
    void refusesAConditionThatIsNoRange() {
        try (final Cdb cdb = Cdb.open(root)) {
            seed(cdb);
            final String allowed = "cannot replace rows by this condition: only IN with intervals, BETWEEN, =, <, <=, >"
                    + " and >= between the designated timestamp and constants or now(), joined by AND and OR"
                    + " [table=t, column=ts]";
            final String row = " VALUES ('2026-06-01T05:00:00.000000Z', 'x', 9)";
            for (final String condition : List.of("n = 1", "ts IN '2026-06-01' AND n = 1",
                    "ts IN '2026-06-01' OR s = 'a'", "ts != '2026-06-01'", "ts IS NULL", "ts + 1 > '2026-06-01'",
                    "false", "true", "ts IN '2026-06-01' OR false", "(false AND ts IN '2026-06-01') OR ts < now()")) {
                refused(cdb, "INSERT INTO t REPLACE WHERE " + condition + row, allowed);
            }
            for (final String condition : List.of("nope IN '2026-06-01'", "ts IN 'June'", "ts",
                    "ts IN (SELECT ts FROM t)", "ts > (SELECT max(ts) FROM t)", "ts > max(ts)")) {
                refused(cdb, "INSERT INTO t REPLACE WHERE " + condition + row, "");
            }
            // an IN whose interval holds no instant of the type binds to false, whatever the column
            cdb.run("CREATE TABLE two (ts TIMESTAMP_NS, o TIMESTAMP_NS)" + BY_DAY);
            assertThat(cdb.run("INSERT INTO two REPLACE WHERE ts IN '3000' SELECT * FROM two").updateCount()).isZero();
            for (final String condition : List.of("o IN '3000'", "ts IN '2026-06-01' AND o IN '3000'",
                    "o IN '3000' OR ts IN '2026-06-01'", "false::BOOLEAN", "ts IN '3000' OR false::BOOLEAN")) {
                refused(cdb, "INSERT INTO two REPLACE WHERE " + condition + " SELECT * FROM two",
                        "cannot replace rows by this condition");
            }
            refused(cdb, "INSERT INTO t REPLACE" + row, "");
            refused(cdb, "INSERT INTO t REPLACE WHERE ts IN '2026-06-01'", "");
            cdb.run("CREATE TABLE plain (ts TIMESTAMP, n LONG)");
            refused(cdb, "INSERT INTO plain REPLACE WHERE ts IN '2026-06-01' VALUES (now(), 1)",
                    "cannot replace rows of a table without designated timestamp [table=plain]");
        }
    }

    /// A row outside the range or with a NULL timestamp, from `VALUES` or late in a query, refuses the statement.
    @Test
    void refusesARowOutsideTheRange() {
        try (final Cdb cdb = Cdb.open(root)) {
            seed(cdb);
            final String outside = "cannot replace rows by a row outside the range [table=t, column=ts, timestamp=";
            final String day = "INSERT INTO t REPLACE WHERE ts IN '2026-06-01' ";
            refused(cdb, day + "VALUES ('2026-06-01T05:00:00.000000Z', 'x', 9),"
                    + " ('2026-06-02T00:00:00.000000Z', 'x', 9)", outside + "2026-06-02T00:00:00");
            refused(cdb, day + "SELECT dateadd('s', x, '2026-06-01T00:00:00.000000Z'), 'x', x"
                    + " FROM long_sequence(100000)", outside + "2026-06-02T00:00:00");
            refused(cdb, day + "SELECT CASE WHEN n > 100 THEN ts END, s, n FROM t",
                    "cannot replace rows by a row with a NULL timestamp [table=t, column=ts]");
            // a literal NULL is refused as in any INSERT, before the statement runs
            refused(cdb, day + "VALUES (NULL, 'x', 9)", "cannot insert NULL designated timestamp [column=ts]");
            // two instants that contradict each other: a range of nothing takes no row
            refused(cdb, "INSERT INTO t REPLACE WHERE ts > '2026-06-02' AND ts < '2026-06-01'"
                    + " VALUES ('2026-06-01T05:00:00.000000Z', 'x', 9)", outside);
        }
    }

    /// A range that touches a detached partition refuses the statement by the partition's name; one beside it runs.
    @Test
    void refusesADetachedPartition() {
        try (final Cdb cdb = Cdb.open(root)) {
            seed(cdb);
            cdb.run("ALTER TABLE t DETACH PARTITION LIST '2026-06-02'");
            refused(cdb, "INSERT INTO t REPLACE WHERE ts >= '2026-06-01T12:00:00.000000Z' AND ts < "
                    + "'2026-06-02T00:00:00.000001Z' VALUES ('2026-06-01T13:00:00.000000Z', 'x', 9)",
                    "refuse change of rows in detached partition [table=t, partition=2026-06-02]");
            assertThat(run(cdb, "REPLACE WHERE ts >= '2026-06-01T12:00:00.000000Z' AND ts < '2026-06-02'"
                    + " VALUES ('2026-06-01T13:00:00.000000Z', 'x', 9)")).isEqualTo(1);
            cdb.run("ALTER TABLE t ATTACH PARTITION LIST '2026-06-02'");
            assertThat(rows(cdb.run("SELECT n FROM t WHERE ts IN '2026-06-02'"))).containsExactly("2");
        }
    }

    /// A row the column's schema refuses, a value for a generated column and a column count that is wrong leave the
    /// table as it was, though the rows of the range were already set to go.
    @Test
    void refusesWhatAnInsertRefuses() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE d (ts TIMESTAMP, doc JSON SCHEMA ({\"type\":\"object\",\"required\":[\"v\"]}), "
                    + "v LONG GENERATED ALWAYS AS (doc ->> 'v') STORED)" + BY_DAY);
            cdb.run("INSERT INTO d VALUES ('2026-06-01T01:00:00.000000Z', '{\"v\":1}'), "
                    + "('2026-06-01T02:00:00.000000Z', '{\"v\":2}')");
            final List<String> before = sorted(cdb, "d");
            for (final String source : List.of(
                    "VALUES ('2026-06-01T03:00:00.000000Z', '{\"v\":3}'), ('2026-06-01T04:00:00.000000Z', '{}')",
                    "VALUES ('2026-06-01T03:00:00.000000Z')")) {
                assertThatThrownBy(() -> cdb.run("INSERT INTO d REPLACE WHERE ts IN '2026-06-01' " + source))
                        .as(source).isInstanceOf(CdbException.class);
                assertThat(sorted(cdb, "d")).isEqualTo(before);
            }
            assertThatThrownBy(() -> cdb.run("INSERT INTO d (ts, v) REPLACE WHERE ts IN '2026-06-01' "
                    + "VALUES ('2026-06-01T03:00:00.000000Z', 3)")).isInstanceOf(CdbException.class);
            assertThat(cdb.run("INSERT INTO d REPLACE WHERE ts < '2026-06-01T02:00:00.000000Z' "
                    + "VALUES ('2026-06-01T00:30:00.000000Z', '{\"v\":3}')").updateCount()).isEqualTo(1);
            assertThat(rows(cdb.run("SELECT v FROM d ORDER BY ts"))).containsExactly("3", "2");
        }
    }

    /// At its storage limit a store refuses the statement and keeps the rows; one whose query has no rows frees space
    /// and runs, as a `DELETE` does.
    @Test
    void holdsTheStorageLimit() {
        final long used;
        try (final Cdb cdb = Cdb.open(root)) {
            seed(cdb);
        }
        try (final Cdb cdb = Cdb.open(root, new CdbOptions(0L, PLENTY))) {
            used = cdb.health().usedBytes();
        }
        try (final Cdb cdb = Cdb.open(root, new CdbOptions(0L, used / 2L))) {
            final List<String> before = sorted(cdb, "t");
            assertThatThrownBy(() -> run(cdb,
                    "REPLACE WHERE ts IN '2026-06-01' VALUES ('2026-06-01T05:00:00.000000Z', 'x', 9)"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("the storage limit is reached");
            assertThat(sorted(cdb, "t")).isEqualTo(before);
            assertThat(run(cdb, "REPLACE WHERE ts IN '2026-06-01' SELECT * FROM t WHERE n > 100")).isZero();
            assertThat(sorted(cdb, "t")).isEqualTo(before.subList(1, before.size()));
        }
    }

    /// Rows committed while the statement repeats are kept: a table that rebuilds a day from itself, each time with
    /// every answered commit, loses none and doubles none, and a reader sees the number of its rows only grow.
    @Test
    void commitsAndReadersBesideItSeeWholeStates() throws InterruptedException {
        // enough commits to overlap many rebuilds, few enough for a second or two
        final int commits = 300;
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, n LONG, gen LONG)" + BY_DAY);
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final AtomicBoolean written = new AtomicBoolean();
            final CyclicBarrier start = new CyclicBarrier(3);
            final Thread writer = Thread.ofPlatform().name("replace-writer").start(() -> guarded(failure, () -> {
                try {
                    start.await(10L, TimeUnit.SECONDS);
                    for (int n = 0; n < commits; n++) {
                        // every third row lies outside the day that is rebuilt
                        cdb.run("INSERT INTO t VALUES ('2026-06-0" + (n % 3 == 0 ? 2 : 1) + "T00:00:00.00"
                                + String.format("%04d", n) + "Z', " + n + ", 0)");
                    }
                } finally {
                    written.set(true);
                }
            }));
            final Thread reader = Thread.ofPlatform().name("replace-reader").start(() -> guarded(failure, () -> {
                start.await(10L, TimeUnit.SECONDS);
                long seen = 0;
                while (!written.get()) {
                    final long count = cdb.run("SELECT count() FROM t").getLong(0, 0);
                    if (count < seen) {
                        throw new AssertionError("rows went missing [seen=" + seen + ", count=" + count + ']');
                    }
                    seen = count;
                }
            }));
            int rebuilds = 0;
            guarded(failure, () -> start.await(10L, TimeUnit.SECONDS));
            while (!written.get() && failure.get() == null) {
                run(cdb, "REPLACE WHERE ts IN '2026-06-01' SELECT ts, n, gen + 1 FROM t WHERE ts IN '2026-06-01'");
                rebuilds++;
            }
            for (final Thread thread : List.of(writer, reader)) {
                thread.join(TimeUnit.SECONDS.toMillis(30L));
                assertThat(thread.isAlive()).as(thread.getName()).isFalse();
            }
            assertThat(failure.get()).isNull();
            System.out.println("commitsAndReadersBesideItSeeWholeStates rebuilds=" + rebuilds);
            assertThat(rebuilds).isGreaterThan(1);
            assertThat(rows(cdb.run("SELECT count(), count_distinct(n) FROM t")))
                    .containsExactly(commits + "|" + commits);
            assertThat(rows(cdb.run("SELECT max(gen) FROM t WHERE ts IN '2026-06-02'"))).containsExactly("0");
            assertThat(cdb.run("SELECT max(gen) FROM t").getLong(0, 0)).isPositive();
        }
    }

    /// `EXPLAIN` names the ranges in UTC, overlapping ones as one, and changes nothing.
    @Test
    void explainNamesTheRanges() {
        try (final Cdb cdb = Cdb.open(root)) {
            seed(cdb);
            assertThat(cdb.explain("INSERT INTO t REPLACE WHERE ts IN ('2026-06-01', '2026-06-01T12', '2026-06-03') "
                    + "SELECT * FROM t")).contains("replacing [2026-06-01T00:00:00")
                    .contains("2026-06-02T00:00:00").contains("2026-06-03T00:00:00").contains("2026-06-04T00:00:00")
                    .doesNotContain("T12");
            assertThat(rows(cdb.run("SELECT count() FROM t"))).containsExactly("3");
        }
    }

    // three days of t, one row each
    private static void seed(final Cdb cdb) {
        cdb.run("CREATE TABLE t (ts TIMESTAMP, s SYMBOL, n LONG)" + BY_DAY);
        cdb.run("INSERT INTO t VALUES ('2026-06-01T01:00:00.000000Z', 'a', 1), "
                + "('2026-06-02T01:00:00.000000Z', 'b', 2), ('2026-06-03T01:00:00.000000Z', 'c', 3)");
    }

    private static long run(final Cdb cdb, final String replace) {
        return cdb.run("INSERT INTO t " + replace).updateCount();
    }

    // the statement fails with a message that starts with `message`, t reads as before and takes and loses a row after
    private static void refused(final Cdb cdb, final String sql, final String message) {
        final List<String> before = sorted(cdb, "t");
        assertThatThrownBy(() -> cdb.run(sql)).as(sql).isInstanceOf(CdbException.class)
                .hasMessageStartingWith(message);
        assertThat(sorted(cdb, "t")).as(sql).isEqualTo(before);
        cdb.run("INSERT INTO t VALUES ('2026-06-04T01:00:00.000000Z', 'next', 4)");
        assertThat(sorted(cdb, "t")).as(sql).hasSize(before.size() + 1);
        cdb.run("DELETE FROM t WHERE s = 'next'");
    }

    private static List<String> sorted(final Cdb cdb, final String table) {
        return rows(cdb.run("SELECT * FROM " + table)).stream().sorted().toList();
    }

    // one of the shapes a range takes over the six days
    private static Range range(final TwoSeedRandom random) {
        final int a = random.nextInt(MINUTES);
        final int b = random.nextInt(MINUTES);
        final long from = Math.min(a, b);
        final long to = Math.max(a, b) + 1L;
        final int day = random.nextInt(DAYS);
        final int other = random.nextInt(DAYS);
        final long minutes = TimeUnit.DAYS.toMinutes(1L);
        final Interval whole = new Interval(day * minutes, (day + 1L) * minutes);
        return switch (random.nextInt(8)) {
            case 0 -> new Range("ts IN '" + date(day) + "'", List.of(whole));
            case 1 -> new Range("ts IN ('" + date(day) + "', '" + date(other) + "')",
                    List.of(whole, new Interval(other * minutes, (other + 1L) * minutes)));
            case 2 -> new Range("ts >= " + instant(from) + " AND ts < " + instant(to),
                    List.of(new Interval(from, to)));
            // both ends included: one minute more covers the last instant
            case 3 -> new Range("ts BETWEEN " + instant(from) + " AND " + instant(to),
                    List.of(new Interval(from, to + 1L)));
            case 4 -> new Range("ts < " + instant(to), List.of(new Interval(Long.MIN_VALUE, to)));
            case 5 -> new Range("ts >= " + instant(from), List.of(new Interval(from, Long.MAX_VALUE)));
            case 6 -> new Range("ts IN '" + date(day) + "' OR (ts > " + instant(from) + " AND ts <= " + instant(to)
                    + ')', List.of(whole, new Interval(from, to + 1L)));
            default -> new Range("ts IN '" + date(day) + "T05'",
                    List.of(new Interval(day * minutes + 300L, day * minutes + 360L)));
        };
    }

    // rows of the range from src or from the table itself, some, none, or literal ones at its start
    private static String query(final TwoSeedRandom random, final Range range, final boolean own) {
        final String where = " WHERE (" + range.sql() + ')';
        if (own) {
            return "SELECT ts, k, v + 1000, doc FROM a" + where + (random.nextBoolean() ? " AND v > 0" : "");
        }
        return switch (random.nextInt(6)) {
            case 0 -> "SELECT ts, k, v, doc FROM src" + where + " AND k = 'none'";
            case 1 -> {
                final Interval first = range.intervals().getFirst();
                final long at = first.from() == Long.MIN_VALUE ? first.to() - 1L
                        : first.to() == Long.MAX_VALUE ? first.from() : (first.from() + first.to()) / 2L;
                yield "VALUES (" + instant(at) + ", 'x', 1, '{\"g\":5}'), (" + instant(at) + ", 'x', 2, NULL)";
            }
            default -> "SELECT ts, k, v, doc FROM src" + where;
        };
    }

    private static String values(final TwoSeedRandom random, final int rows) {
        final StringBuilder values = new StringBuilder();
        for (int i = 0; i < rows; i++) {
            values.append(i == 0 ? "(" : ", (").append(instant(random.nextInt(MINUTES))).append(", ")
                    .append(random.percent(10) ? "NULL" : "'k" + random.nextInt(3) + '\'').append(", ")
                    .append(random.between(-500, 500)).append(", ")
                    .append(random.percent(10) ? "NULL" : "'{\"g\":" + random.nextInt(100) + "}'").append(')');
        }
        return values.toString();
    }

    private static String date(final long day) {
        return FIRST_DAY.plus(day, ChronoUnit.DAYS).toString().substring(0, 10);
    }

    private static String instant(final long minute) {
        return '\'' + FIRST_DAY.plus(minute, ChronoUnit.MINUTES).toString().replace("Z", ".000000Z") + '\'';
    }

    // the files of the days the range does not touch, each by its path with the identity of what it names
    private static Map<String, Object> files(final Path table, final Range range, final String partition)
            throws IOException {
        final Map<String, Object> files = new TreeMap<>();
        if ("NONE".equals(partition)) {
            return files;
        }
        for (int day = 0; day < DAYS; day++) {
            if (range.touches(day)) {
                continue;
            }
            final String date = date(day);
            final List<Path> folders;
            try (final Stream<Path> entries = Files.list(table)) {
                folders = entries.filter(p -> p.getFileName().toString().startsWith(date)).toList();
            }
            for (final Path folder : folders) {
                try (final Stream<Path> entries = Files.walk(folder)) {
                    for (final Path file : entries.filter(Files::isRegularFile).toList()) {
                        files.put(table.relativize(file).toString(), Files.getAttribute(file, "unix:ino"));
                    }
                }
            }
        }
        return files;
    }

    private static void guarded(final AtomicReference<Throwable> failure, final Step step) {
        try {
            step.run();
        } catch (final Throwable e) {
            failure.compareAndSet(null, e);
        }
    }

    /// Work of a thread that may fail.
    private interface Step {
        void run() throws Exception;
    }

    /// Minutes since the first day, `to` excluded.
    private record Interval(long from, long to) {
    }

    /// A condition and the minutes it holds.
    private record Range(String sql, List<Interval> intervals) {

        boolean touches(final int day) {
            final long from = TimeUnit.DAYS.toMinutes(day);
            final long to = from + TimeUnit.DAYS.toMinutes(1L);
            final List<Interval> touching = new ArrayList<>(intervals);
            touching.removeIf(i -> i.to() <= from || i.from() >= to);
            return !touching.isEmpty();
        }
    }
}

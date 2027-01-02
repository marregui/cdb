package dev.marregui.cdb;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.IntPredicate;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The UUID type through SQL, against a model that keeps the same rows in Java and orders UUIDs by their text.
class UuidTest {

    private static final long SEED = Long.getLong("cdb.uuid.seed", System.nanoTime());
    private static final Comparator<UUID> TEXT_ORDER =
            Comparator.nullsFirst(Comparator.comparing(UUID::toString));
    private static final int ROWS = 3_000;
    // one row a second from the epoch; the rows span three partitions of an hour
    private static final int ROWS_PER_BUCKET = 600;

    @TempDir
    private static Path shared;

    private static Cdb cdb;
    // the columns u and w of table t, null for NULL, by n
    private static UUID[] u;
    private static UUID[] w;

    @TempDir
    private Path root;

    @BeforeAll
    static void writeRows() {
        System.out.println("UuidTest seed: -Dcdb.uuid.seed=" + SEED);
        final Random random = new Random(SEED);
        u = new UUID[ROWS];
        w = new UUID[ROWS];
        // a pool, so that keys repeat
        final List<UUID> pool = new ArrayList<>(UuidSamples.SORTED);
        for (int i = 0; i < 40; i++) {
            pool.add(new UUID(random.nextLong(), random.nextLong()));
        }
        cdb = Cdb.open(shared);
        cdb.run("CREATE TABLE t (ts TIMESTAMP, u UUID, w UUID, n LONG) TIMESTAMP(ts) PARTITION BY HOUR");
        try (final CdbAppender appender = cdb.appender()) {
            for (int n = 0; n < ROWS; n++) {
                u[n] = random.nextInt(10) == 0 ? null : pool.get(random.nextInt(pool.size()));
                w[n] = random.nextInt(4) == 0 ? u[n] : pool.get(random.nextInt(pool.size()));
                appender.table("t").uuidColumn("u", u[n]).uuidColumn("w", w[n]).longColumn("n", n)
                        .at(n * 1_000_000L);
            }
        }
    }

    @AfterAll
    static void closeRows() {
        if (cdb != null) {
            cdb.close();
        }
    }

    /// `=`, `!=`, `<`, `>`, `<=`, `>=`, BETWEEN and IN against a text literal and against a column keep the rows the
    /// order of the text keeps.
    @Test
    void comparesInTheOrderOfTheText() {
        for (final UUID c : UuidSamples.SORTED) {
            final String text = "'" + c + '\'';
            assertRows("u = " + text, n -> c.equals(u[n]));
            assertRows("u != " + text, n -> !c.equals(u[n]));
            assertRows("u < " + text, n -> TEXT_ORDER.compare(u[n], c) < 0);
            assertRows("u > " + text, n -> TEXT_ORDER.compare(u[n], c) > 0);
            assertRows("u <= " + text, n -> TEXT_ORDER.compare(u[n], c) <= 0);
            assertRows(text + "::UUID <= u", n -> TEXT_ORDER.compare(c, u[n]) <= 0);
            final UUID other = UuidSamples.SORTED.get(3);
            assertRows("u BETWEEN '" + other + "' AND " + text,
                    n -> TEXT_ORDER.compare(u[n], other) >= 0 && TEXT_ORDER.compare(u[n], c) <= 0);
            assertRows("u BETWEEN SYMMETRIC '" + other + "' AND " + text,
                    n -> TEXT_ORDER.compare(u[n], other) * TEXT_ORDER.compare(u[n], c) <= 0);
            assertRows("u IN (" + text + ", '" + UuidSamples.NIL + "')",
                    n -> c.equals(u[n]) || UuidSamples.NIL.equals(u[n]));
        }
        assertRows("u = w", n -> u[n].equals(w[n]));
        assertRows("u < w", n -> w[n] != null && TEXT_ORDER.compare(u[n], w[n]) < 0);
        assertThat(cdb.run("SELECT n FROM t WHERE u IS NULL").rowCount())
                .isEqualTo((int) Arrays.stream(u).filter(Objects::isNull).count());
        assertThat(cdb.run("SELECT n FROM t WHERE u IS NOT NULL").rowCount())
                .isEqualTo((int) Arrays.stream(u).filter(Objects::nonNull).count());
    }

    /// The text is read in either case, on both sides of a comparison and in a cast.
    @Test
    void readsUpperCase() {
        final UUID c = UuidSamples.MAX;
        final int expected = cdb.run("SELECT n FROM t WHERE u = '" + c + '\'').rowCount();
        assertThat(expected).isPositive();
        final String upper = c.toString().toUpperCase(Locale.ROOT);
        assertThat(cdb.run("SELECT n FROM t WHERE u = '" + upper + '\'').rowCount()).isEqualTo(expected);
        assertThat(cdb.run("SELECT CAST('" + upper + "' AS UUID)").getUuid(0, 0)).isEqualTo(c);
        assertThat(cdb.run("SELECT CAST('" + upper + "' AS UUID)::VARCHAR").getText(0, 0)).isEqualTo(c.toString());
    }

    /// ORDER BY, forwards and backwards, whole and with a LIMIT, is the order of the text.
    @Test
    void sortsInTheOrderOfTheText() {
        final List<UUID> sorted = new ArrayList<>(Arrays.asList(u));
        sorted.sort(TEXT_ORDER);
        assertThat(uuids(cdb.run("SELECT u FROM t ORDER BY u NULLS FIRST"), 0)).isEqualTo(sorted);
        assertThat(uuids(cdb.run("SELECT u FROM t ORDER BY u DESC NULLS LAST"), 0)).isEqualTo(sorted.reversed());
        assertThat(uuids(cdb.run("SELECT u FROM t WHERE u IS NOT NULL ORDER BY u LIMIT 700"), 0))
                .isEqualTo(sorted.stream().filter(Objects::nonNull).limit(700).toList());
        assertThat(uuids(cdb.run("SELECT u FROM t ORDER BY u DESC NULLS LAST LIMIT 700"), 0))
                .isEqualTo(sorted.reversed().subList(0, 700));
    }

    /// A UUID is a key of GROUP BY, DISTINCT, UNION, EXCEPT, INTERSECT and a join, NULL one key of its own where NULL
    /// is a key.
    @Test
    void servesAsAKey() {
        final Map<UUID, Long> counts = new HashMap<>();
        for (final UUID value : u) {
            counts.merge(value, 1L, Long::sum);
        }
        final CdbResult groups = cdb.run("SELECT u, count() FROM t GROUP BY u");
        final Map<UUID, Long> grouped = new HashMap<>();
        for (int row = 0; row < groups.rowCount(); row++) {
            assertThat(grouped.put(groups.getUuid(row, 0), groups.getLong(row, 1))).isNull();
        }
        assertThat(grouped).isEqualTo(counts);
        assertThat(uuids(cdb.run("SELECT DISTINCT u FROM t"), 0)).containsExactlyInAnyOrderElementsOf(counts.keySet());
        final Set<UUID> right = new HashSet<>(Arrays.asList(w));
        final Set<UUID> either = new HashSet<>(counts.keySet());
        either.addAll(right);
        assertThat(uuids(cdb.run("SELECT u FROM t UNION SELECT w FROM t"), 0))
                .containsExactlyInAnyOrderElementsOf(either);
        final Set<UUID> both = new HashSet<>(counts.keySet());
        both.retainAll(right);
        assertThat(uuids(cdb.run("SELECT u FROM t INTERSECT SELECT w FROM t"), 0))
                .containsExactlyInAnyOrderElementsOf(both);
        final Set<UUID> none = new HashSet<>(right);
        none.removeAll(both);
        assertThat(uuids(cdb.run("SELECT w FROM t EXCEPT SELECT u FROM t"), 0))
                .containsExactlyInAnyOrderElementsOf(none);
        long joined = 0;
        for (final UUID value : w) {
            joined += value == null ? 0 : counts.getOrDefault(value, 0L);
        }
        assertThat(cdb.run("SELECT count() FROM t a JOIN t b ON a.u = b.w WHERE a.u IS NOT NULL").getLong(0, 0))
                .isEqualTo(joined);
    }

    /// count, count(DISTINCT), min, max, first and last of a UUID, by group and over every row.
    @Test
    void aggregates() {
        final String aggregates = "count(u), count(DISTINCT u), min(u), max(u), first(u), last(u)";
        final CdbResult all = cdb.run("SELECT " + aggregates + " FROM t");
        assertAggregates(all, 0, 0, Arrays.asList(u));
        final Map<Long, List<UUID>> groups = new LinkedHashMap<>();
        for (int n = 0; n < ROWS; n++) {
            groups.computeIfAbsent(n % 7L, _ -> new ArrayList<>()).add(u[n]);
        }
        final CdbResult grouped = cdb.run("SELECT n % 7 k, " + aggregates + " FROM t GROUP BY k ORDER BY k");
        assertThat(grouped.rowCount()).isEqualTo(groups.size());
        for (int row = 0; row < grouped.rowCount(); row++) {
            assertAggregates(grouped, row, 1, groups.get(grouped.getLong(row, 0)));
        }
    }

    /// LATEST ON, ASOF JOIN, SAMPLE BY and a window keep one series per UUID.
    @Test
    void keepsASeriesPerUuid() {
        final Map<UUID, Long> latest = new HashMap<>();
        final List<Long> previous = new ArrayList<>();
        final List<UUID> before = new ArrayList<>();
        final Map<List<Object>, Long> buckets = new HashMap<>();
        for (int n = 0; n < ROWS; n++) {
            previous.add(latest.put(u[n], (long) n));
            before.add(n == 0 ? null : u[n - 1]);
            buckets.merge(Arrays.asList(n / ROWS_PER_BUCKET, u[n]), 1L, Long::sum);
        }
        final CdbResult last = cdb.run("SELECT u, n FROM t LATEST ON ts PARTITION BY u");
        final Map<UUID, Long> found = new HashMap<>();
        for (int row = 0; row < last.rowCount(); row++) {
            found.put(last.getUuid(row, 0), last.getLong(row, 1));
        }
        assertThat(found).isEqualTo(latest);
        assertThat(longs(cdb.run("SELECT p FROM (SELECT n, lag(n) OVER (PARTITION BY u ORDER BY ts) p FROM t)"
                + " ORDER BY n"), 0)).isEqualTo(previous);
        assertThat(uuids(cdb.run("SELECT p FROM (SELECT n, lag(u) OVER (ORDER BY ts) p FROM t) ORDER BY n"), 0))
                .isEqualTo(before);
        final CdbResult sampled = cdb.run("SELECT ts, u, count() FROM t SAMPLE BY 10m");
        final Map<List<Object>, Long> counted = new HashMap<>();
        for (int row = 0; row < sampled.rowCount(); row++) {
            final int bucket = Math.toIntExact(sampled.getLong(row, 0) / (ROWS_PER_BUCKET * 1_000_000L));
            counted.put(Arrays.asList(bucket, sampled.getUuid(row, 1)), sampled.getLong(row, 2));
        }
        assertThat(counted).isEqualTo(buckets);
        final CdbResult asOf = cdb.run("SELECT a.n, b.n FROM t a ASOF JOIN t b ON (u) WHERE a.u IS NOT NULL");
        assertThat(asOf.rowCount()).isPositive();
        for (int row = 0; row < asOf.rowCount(); row++) {
            assertThat(asOf.getLong(row, 1)).isEqualTo(asOf.getLong(row, 0));
        }
    }

    /// `lag` and `lead` give their default to the rows without a neighbour: NULL, bare or cast, or a UUID.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "lag  | -1 | NULL",
            "lag  | -1 | NULL::UUID",
            "lag  | -1 | 'ffffffff-ffff-ffff-ffff-ffffffffffff'::UUID",
            "lead |  1 | NULL",
            "lead |  1 | NULL::UUID",
            "lead |  1 | 'ffffffff-ffff-ffff-ffff-ffffffffffff'::UUID"}, quoteCharacter = '"')
    void shiftsToTheDefault(final String function, final int step, final String fallback) {
        final UUID expected = fallback.startsWith("NULL") ? null : UuidSamples.MAX;
        final List<UUID> shifted = new ArrayList<>();
        for (int n = 0; n < ROWS; n++) {
            final int from = n + step;
            shifted.add(from < 0 || from >= ROWS ? expected : u[from]);
        }
        final CdbResult rows = cdb.run("SELECT p FROM (SELECT n, " + function + "(u, 1, " + fallback
                + ") OVER (ORDER BY ts) p FROM t) ORDER BY n");
        assertThat(rows.type(0)).isEqualTo(CdbType.UUID);
        assertThat(uuids(rows, 0)).isEqualTo(shifted);
    }

    /// coalesce and CASE keep the type, and NULL's own pattern is NULL wherever it is written.
    @Test
    void keepsTheTypeThroughExpressions() {
        final CdbResult rows = cdb.run("SELECT coalesce(u, w), CASE WHEN n % 2 = 0 THEN u ELSE w END, n FROM t"
                + " ORDER BY n");
        assertThat(rows.type(0)).isEqualTo(CdbType.UUID);
        assertThat(rows.type(1)).isEqualTo(CdbType.UUID);
        for (int n = 0; n < ROWS; n++) {
            assertThat(rows.getUuid(n, 0)).isEqualTo(u[n] == null ? w[n] : u[n]);
            assertThat(rows.getUuid(n, 1)).isEqualTo(n % 2 == 0 ? u[n] : w[n]);
        }
        final String pattern = '\'' + UuidSamples.NULL.toString() + '\'';
        assertThat(cdb.run("SELECT " + pattern + "::UUID IS NULL").getBoolean(0, 0)).isTrue();
        assertThat(cdb.run("SELECT " + pattern + "::UUID").isNull(0, 0)).isTrue();
        assertThat(cdb.run("SELECT n FROM t WHERE u IS NOT NULL AND u = " + pattern).rowCount()).isZero();
    }

    /// CAST of text that is no UUID is refused for a constant, and NULL for each row of a column.
    @Test
    void castsUnreadableTextOfARowToNull() {
        for (final String text : List.of("", "x", "00000000-0000-0000-0000-00000000000g",
                "00000000-0000-0000-0000-0000000000000", "00000000000000000000000000000000",
                "{00000000-0000-0000-0000-000000000000}", "0-0-0-0-0")) {
            assertThatThrownBy(() -> cdb.run("SELECT CAST('" + text + "' AS UUID)")).as(text)
                    .isInstanceOf(CdbException.class).hasMessageContaining("text=" + text + ']');
        }
        final CdbResult rows = cdb.run("SELECT CAST(CASE WHEN n % 2 = 0 THEN 'x' ELSE u::VARCHAR END AS UUID) FROM t"
                + " ORDER BY n");
        for (int n = 0; n < ROWS; n++) {
            assertThat(rows.getUuid(n, 0)).isEqualTo(n % 2 == 0 ? null : u[n]);
        }
    }

    /// What a UUID has no meaning for is refused, with a message that names the type or the text.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "SELECT u + 1 FROM t                                         | UUID",
            "SELECT -u FROM t                                            | UUID",
            "SELECT u FROM t WHERE u LIKE 'a%'                           | UUID",
            "SELECT sum(u) FROM t                                        | UUID",
            "SELECT avg(u) FROM t                                        | UUID",
            "SELECT u::LONG FROM t                                       | UUID",
            "SELECT n::UUID FROM t                                       | UUID",
            "SELECT n FROM t WHERE u = 1                                 | UUID",
            "SELECT n FROM t WHERE u = 'zz'                              | text=zz",
            "SELECT n FROM t WHERE u IN ('zz')                           | text=zz",
            "SELECT coalesce(u, 1) FROM t                                | UUID",
            "SELECT lag(u, 1, 'zz') OVER (ORDER BY ts) FROM t            | UUID",
            "SELECT lead(u, 1, '00000000-0000-0000-0000-000000000001') OVER (ORDER BY ts) FROM t | UUID",
            "CREATE TABLE d (u UUID) TIMESTAMP(u)                        | column=u",
            "INSERT INTO t VALUES (0, 'zz', NULL, 0)                     | column=u",
            "INSERT INTO t SELECT 0, concat('z', x), NULL, 0 FROM long_sequence(1) | column=u",
            "INSERT INTO t VALUES (0, 5, NULL, 0)                        | u",
            "UPDATE t SET u = 'zz'                                       | column=u"})
    void refuses(final String sql, final String named) {
        assertThatThrownBy(() -> cdb.run(sql)).as(sql).isInstanceOf(CdbException.class).hasMessageContaining(named);
        assertThat(cdb.run("SELECT count() FROM t").getLong(0, 0)).isEqualTo(ROWS);
    }

    /// A UUID column is added, written, updated, renamed and dropped, and is a key of DEDUP; each state survives a
    /// reopen.
    @Test
    void changesColumnsAndRows() {
        final UUID a = new UUID(Long.MIN_VALUE, 5L);
        final UUID b = new UUID(5L, Long.MIN_VALUE);
        try (final Cdb own = Cdb.open(root)) {
            own.run("CREATE TABLE d (ts TIMESTAMP, u UUID, n LONG) TIMESTAMP(ts) PARTITION BY DAY"
                    + " DEDUP UPSERT KEYS(ts, u)");
            own.run("INSERT INTO d VALUES (0, '" + a + "', 1), (0, '" + b + "', 2), (0, NULL, 3)");
            own.run("INSERT INTO d VALUES (0, '" + a + "', 10), (0, NULL, 30), (0, '" + UuidSamples.NULL + "', 31)");
            own.run("ALTER TABLE d ADD COLUMN extra UUID");
            own.run("UPDATE d SET extra = u WHERE n = 2");
            own.run("UPDATE d SET extra = '" + a + "' WHERE n = 31");
        }
        try (final Cdb own = Cdb.open(root)) {
            CdbResult rows = own.run("SELECT u, extra, n FROM d ORDER BY n");
            assertThat(uuids(rows, 0)).containsExactly(b, a, null);
            assertThat(uuids(rows, 1)).containsExactly(b, null, a);
            assertThat(longs(rows, 2)).containsExactly(2L, 10L, 31L);
            own.run("ALTER TABLE d RENAME COLUMN extra TO other");
            own.run("DELETE FROM d WHERE other = '" + b + '\'');
            rows = own.run("SELECT other FROM d ORDER BY n");
            assertThat(uuids(rows, 0)).containsExactly(null, a);
            own.run("ALTER TABLE d DROP COLUMN other");
            assertThat(own.run("SELECT * FROM d").columnCount()).isEqualTo(3);
            final CdbResult columns = own.run("SELECT type FROM table_columns('d') WHERE \"column\" = 'u'");
            assertThat(columns.getText(0, 0)).isEqualTo("UUID");
        }
    }

    /// `rnd_uuid4()` draws random UUIDs of version 4, a new one a row.
    @Test
    void drawsVersionFour() {
        final List<UUID> drawn = uuids(cdb.run("SELECT rnd_uuid4() FROM long_sequence(2000)"), 0);
        assertThat(new HashSet<>(drawn)).hasSize(2_000);
        assertThat(drawn).allMatch(value -> value.version() == 4 && value.variant() == 2);
    }

    /// A vector of UUIDs counts 16 bytes a value in the query's memory.
    @Test
    void countsSixteenBytesAValue() {
        final long longs = Vector.of(CdbType.LONG, 1_024).heapBytes();
        assertThat(Vector.of(CdbType.UUID, 1_024).heapBytes()).isEqualTo(2 * longs);
    }

    // the rows whose u is not NULL that `where` keeps are those `expected` keeps
    private static void assertRows(final String where, final IntPredicate expected) {
        final List<Long> rows = new ArrayList<>();
        for (int n = 0; n < ROWS; n++) {
            if (u[n] != null && expected.test(n)) {
                rows.add((long) n);
            }
        }
        final String sql = "SELECT n FROM t WHERE u IS NOT NULL AND " + where + " ORDER BY n";
        assertThat(longs(cdb.run(sql), 0)).as("%s [seed=%d]", sql, SEED).isEqualTo(rows);
    }

    // the six aggregates from column `at` of row `row`, over `values` in time order; first and last count a NULL
    private static void assertAggregates(
            final CdbResult result,
            final int row,
            final int at,
            final List<UUID> values
    ) {
        final List<UUID> present = values.stream().filter(Objects::nonNull).toList();
        final TreeSet<UUID> distinct = new TreeSet<>(TEXT_ORDER);
        distinct.addAll(present);
        assertThat(result.getLong(row, at)).isEqualTo(present.size());
        assertThat(result.getLong(row, at + 1)).isEqualTo(distinct.size());
        assertThat(result.getUuid(row, at + 2)).isEqualTo(distinct.getFirst());
        assertThat(result.getUuid(row, at + 3)).isEqualTo(distinct.getLast());
        assertThat(result.getUuid(row, at + 4)).isEqualTo(values.getFirst());
        assertThat(result.getUuid(row, at + 5)).isEqualTo(values.getLast());
    }

    private static List<Long> longs(final CdbResult result, final int column) {
        final List<Long> values = new ArrayList<>();
        for (int row = 0; row < result.rowCount(); row++) {
            values.add(result.isNull(row, column) ? null : result.getLong(row, column));
        }
        return values;
    }

    private static List<UUID> uuids(final CdbResult result, final int column) {
        final List<UUID> values = new ArrayList<>();
        for (int row = 0; row < result.rowCount(); row++) {
            values.add(result.getUuid(row, column));
        }
        return values;
    }
}

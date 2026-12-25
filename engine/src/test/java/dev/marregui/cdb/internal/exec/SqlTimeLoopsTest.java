package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.UuidSamples;

import static org.assertj.core.api.Assertions.assertThat;

/// What only cdb has, over the random tables of [SqlTables], equals a plain loop over their rows: `SAMPLE BY` with
/// `FILL`, `LATEST ON` and the rules of `NULL`. Seeds `cdb.sql.seed0` and `cdb.sql.seed1`, printed by each test:
/// a test starts from its own pair, so it replays alone. A failure prints the statement and the tables.
class SqlTimeLoopsTest {

    private static final int S = 1;
    private static final int V = 2;
    private static final int L = 3;
    private static final int D = 4;
    private static final int B = 5;
    private static final int U = 7;
    // loading a set takes a fifth of a second, a statement a millisecond
    private static final int TABLE_SETS = 12;
    private static final int STATEMENTS_PER_TABLES = 80;
    private static final List<String> FILLS = List.of("NULL", "PREV", "LINEAR", "0", "-7", "3");
    private static final List<String> STRIDES = List.of("30m", "1h", "7h", "12h", "1d", "2d", "7d", "1M", "1y");
    private static final List<Aggregate> AGGREGATES = List.of(
            new Aggregate("count()", CdbType.LONG),
            new Aggregate("count(d)", CdbType.LONG),
            new Aggregate("sum(l)", CdbType.LONG),
            new Aggregate("sum(d)", CdbType.DOUBLE),
            new Aggregate("min(l)", CdbType.LONG),
            new Aggregate("max(d)", CdbType.DOUBLE),
            new Aggregate("first(l)", CdbType.LONG),
            new Aggregate("last(d)", CdbType.DOUBLE));

    @TempDir
    static Path root;
    private static SqlEngines engines;

    @AfterAll
    static void close() throws SQLException {
        engines.close();
    }

    @BeforeAll
    static void open() throws SQLException {
        engines = SqlEngines.open(root);
    }

    /// `LATEST ON ts PARTITION BY` some keys answers the row with the greatest `ts` of each, of equal ones the last
    /// stored, in time order; `WHERE` runs first and a `NULL` key is a group.
    @Test
    void latestOnKeepsTheNewestRowOfEachGroup() {
        final TwoSeedRandom random = random("latestOnKeepsTheNewestRowOfEachGroup");
        for (int set = 0; set < TABLE_SETS; set++) {
            final SqlTables tables = load(random);
            for (int i = 0; i < STATEMENTS_PER_TABLES; i++) {
                final SqlTables.Table table = tables.table(List.of("r", "r", "q", "n", "e").get(random.nextInt(5)));
                final int[] keys = List.of(
                        new int[] {S}, new int[] {V}, new int[] {L}, new int[] {U}, new int[] {S, B})
                        .get(random.nextInt(5));
                final Integer above = random.nextBoolean() ? random.between(-3, 6) : null;
                final Map<List<Object>, List<Object>> latest = new HashMap<>();
                final List<List<Object>> kept = table.stored().stream()
                        .filter(row -> row.getFirst() != null && passes(row, above)).map(SqlTimeLoopsTest::read)
                        .toList();
                for (final List<Object> row : kept) {
                    latest.merge(key(row, keys), row, (old, now) -> (Long) now.getFirst() >= (Long) old.getFirst()
                            ? now : old);
                }
                final Set<List<Object>> winners = Collections.newSetFromMap(new IdentityHashMap<>());
                winners.addAll(latest.values());
                final List<List<Object>> expected = kept.stream().filter(winners::contains)
                        .sorted(Comparator.comparingLong(row -> (Long) row.getFirst())).toList();
                check(tables, "SELECT ts, s, v, l, d, b, j, u, da::VARCHAR, la::VARCHAR FROM " + table.name()
                        + " WHERE ts IS NOT NULL" + (above == null ? "" : " AND l > " + above)
                        + " LATEST ON ts PARTITION BY " + names(keys),
                        expected);
            }
        }
    }

    /// Calculations, tests and functions over a missing value, row by row: "a calculation with NULL gives NULL", "a
    /// test is always true or false", "NULL equals NULL", "`||` reads NULL as an empty text", "a missing BOOLEAN reads
    /// false", "division by zero gives NULL".
    @Test
    void missingValuesFollowTheRulesOfNull() {
        final TwoSeedRandom random = random("missingValuesFollowTheRulesOfNull");
        for (int set = 0; set < TABLE_SETS; set++) {
            final SqlTables tables = load(random);
            for (final SqlTables.Table table : tables.tables()) {
                final List<List<Object>> expected = new ArrayList<>();
                for (final List<Object> row : table.stored()) {
                    final Long l = (Long) row.get(L);
                    final Double d = (Double) row.get(D);
                    final String v = (String) row.get(V);
                    expected.add(Arrays.asList(
                            l == null ? null : l + 1, l == null ? null : -l, null, d == null ? null : d * 2,
                            l != null && l > 2, l == null || l <= 2, l == null || l != 2, l == null, l == null,
                            l != null, l == null ? 7L : l, v == null ? -1L : (long) v.length(),
                            "a" + (v == null ? "" : v) + 'b', v == null || v.isEmpty() ? "none" : v,
                            row.get(B) == Boolean.TRUE, l == null || l == 1 ? 1L : 0L));
                }
                check(tables, "SELECT l + 1, -l, l / 0, d * 2, l > 2, NOT (l > 2), l != 2, l = NULL, l IS NULL,"
                        + " l IS NOT NULL, coalesce(l, 7), length(v), 'a' || v || 'b', CASE WHEN v IS NULL OR v = ''"
                        + " THEN 'none' ELSE v END, b, CASE WHEN l IN (1, NULL) THEN 1 ELSE 0 END FROM "
                        + table.name(), expected);
            }
        }
    }

    /// The bucket's start, the keys and the aggregates, buckets in time order and the keys of one as first seen. With a
    /// `FILL`, every bucket from the first to the last with data holds every key.
    @Test
    void sampleByFoldsEachBucketAndFillsTheEmptyOnes() {
        final TwoSeedRandom random = random("sampleByFoldsEachBucketAndFillsTheEmptyOnes");
        for (int set = 0; set < TABLE_SETS; set++) {
            final SqlTables tables = load(random);
            for (int i = 0; i < STATEMENTS_PER_TABLES; i++) {
                final SqlTables.Table table = tables.table(List.of("r", "r", "q", "e").get(random.nextInt(4)));
                final int[] keys = List.of(new int[0], new int[] {S}, new int[] {S, B}).get(random.nextInt(3));
                final Integer above = random.nextBoolean() ? random.between(-3, 6) : null;
                final String stride = STRIDES.get(random.nextInt(STRIDES.size()));
                final List<Aggregate> aggregates = new ArrayList<>(AGGREGATES);
                for (int drop = random.nextInt(AGGREGATES.size()); drop > 0; drop--) {
                    aggregates.remove(random.nextInt(aggregates.size()));
                }
                final List<String> fills = random.percent(25) ? List.of()
                        : aggregates.stream().map(_ -> FILLS.get(random.nextInt(FILLS.size()))).toList();
                final List<List<Object>> rows =
                        table.stored().stream().filter(row -> passes(row, above)).toList();
                check(tables, "SELECT ts, " + (keys.length == 0 ? "" : names(keys) + ", ")
                        + aggregates.stream().map(Aggregate::sql).collect(Collectors.joining(", ")) + " FROM "
                        + table.name() + (above == null ? "" : " WHERE l > " + above) + " SAMPLE BY " + stride
                        + (fills.isEmpty() ? "" : " FILL(" + String.join(", ", fills) + ')'),
                        sampled(rows, keys, stride, aggregates, fills));
            }
        }
    }

    // "a bucket includes its start and excludes its end, and buckets sit on round clock times"
    private static long bucketStart(final long micros, final String stride) {
        final ZonedDateTime day = Instant.EPOCH.plus(micros, ChronoUnit.MICROS).atZone(ZoneOffset.UTC)
                .truncatedTo(ChronoUnit.DAYS);
        final long size = Long.parseLong(stride.substring(0, stride.length() - 1));
        final long unit = switch (stride.charAt(stride.length() - 1)) {
            case 'm' -> SqlTables.MINUTE_MICROS;
            case 'h' -> SqlTables.HOUR_MICROS;
            case 'd' -> SqlTables.DAY_MICROS;
            case 'M' -> 0;
            default -> -1;
        };
        if (unit > 0) {
            return Math.floorDiv(micros, size * unit) * size * unit;
        }
        final ZonedDateTime month = day.withDayOfMonth(1);
        return ChronoUnit.MICROS.between(Instant.EPOCH, (unit == 0 ? month : month.withMonth(1)).toInstant());
    }

    private static void check(final SqlTables tables, final String sql, final List<List<Object>> expected) {
        final Supplier<String> shown = () -> sql + "\n over " + tables.tables().stream()
                .flatMap(table -> table.cdbStatements().stream()).collect(Collectors.joining(";\n"));
        final List<List<Object>> actual;
        try {
            actual = engines.cdbRows(sql);
        } catch (final RuntimeException | Error e) {
            throw new AssertionError("cdb fails: " + shown.get(), e);
        }
        assertThat(actual).as(shown).isEqualTo(expected);
    }

    // one key's values of one aggregate in every bucket: `real` holds those of the buckets with data, by position
    private static List<Object> filled(
            final String fill, final CdbType type, final NavigableMap<Integer, Object> real, final List<Long> starts) {
        final List<Object> values = new ArrayList<>();
        for (int at = 0; at < starts.size(); at++) {
            final Integer before = real.lowerKey(at);
            final Integer after = real.higherKey(at);
            if (real.containsKey(at)) {
                values.add(real.get(at));
                continue;
            }
            values.add(switch (fill) {
                case "NULL" -> null;
                case "PREV" -> before == null ? null : real.get(before);
                case "LINEAR" -> {
                    if (real.size() < 2) {
                        yield null;
                    }
                    if (before != null && after != null) {
                        yield line(type, starts, at, before, real.get(before), after, real.get(after));
                    }
                    // outside the key's own data the line of its nearest two buckets goes on
                    if (before == null) {
                        final int second = real.higherKey(after);
                        yield line(type, starts, at, after, real.get(after), second, real.get(second));
                    }
                    yield line(type, starts, at, before - 1, values.get(before - 1), before, real.get(before));
                }
                default -> type == CdbType.LONG ? (Object) Long.valueOf(fill) : (Object) Double.valueOf(fill);
            });
        }
        return values;
    }

    private static Object fold(final Aggregate aggregate, final List<List<Object>> rows) {
        final List<Long> longs = rows.stream().map(row -> (Long) row.get(L)).filter(Objects::nonNull).toList();
        final List<Double> doubles = rows.stream().map(row -> (Double) row.get(D)).filter(Objects::nonNull).toList();
        return switch (aggregate.sql) {
            case "count()" -> (long) rows.size();
            case "count(d)" -> (long) doubles.size();
            case "sum(l)" -> longs.isEmpty() ? null : longs.stream().mapToLong(Long::longValue).sum();
            case "sum(d)" -> doubles.isEmpty() ? null : doubles.stream().mapToDouble(Double::doubleValue).sum();
            case "min(l)" -> longs.isEmpty() ? null : Collections.min(longs);
            case "max(d)" -> doubles.isEmpty() ? null : Collections.max(doubles);
            case "first(l)" -> rows.getFirst().get(L);
            default -> rows.getLast().get(D);
        };
    }

    private static List<Object> key(final List<Object> row, final int[] keys) {
        final List<Object> read = read(row);
        return Arrays.stream(keys).mapToObj(read::get).collect(Collectors.toCollection(ArrayList::new));
    }

    // "a straight line between its neighbours", by the buckets' start times; a missing neighbour leaves no line
    private static Object line(
            final CdbType type, final List<Long> starts, final int at, final int from, final Object first,
            final int to, final Object second) {
        if (first == null || second == null) {
            return null;
        }
        final long x0 = starts.get(from);
        final long x1 = starts.get(to);
        final long x = starts.get(at);
        final double y = (((Number) first).doubleValue() * (x1 - x) + ((Number) second).doubleValue() * (x - x0))
                / (x1 - x0);
        return type == CdbType.LONG ? (Object) (long) y : (Object) y;
    }

    private static SqlTables load(final TwoSeedRandom random) {
        final SqlTables tables = SqlTables.random(random);
        engines.load(tables);
        return tables;
    }

    private static String names(final int[] keys) {
        return Arrays.stream(keys).mapToObj(key -> SqlTables.COLUMNS.get(key).name())
                .collect(Collectors.joining(", "));
    }

    private static boolean passes(final List<Object> row, final Integer above) {
        return above == null || row.get(L) != null && (Long) row.get(L) > above;
    }

    private static TwoSeedRandom random(final String test) {
        return TwoSeedRandom.of("cdb.sql", "SqlTimeLoopsTest." + test);
    }

    // "a missing BOOLEAN reads false", and the UUID of NULL's pattern reads NULL
    private static List<Object> read(final List<Object> row) {
        final List<Object> read = new ArrayList<>(row);
        read.set(B, row.get(B) == Boolean.TRUE);
        read.set(U, UuidSamples.NULL.toString().equals(row.get(U)) ? null : row.get(U));
        return read;
    }

    private static List<List<Object>> sampled(
            final List<List<Object>> rows, final int[] keys, final String stride, final List<Aggregate> aggregates,
            final List<String> fills) {
        // bucket start, then key as first seen, then the rows of the two
        final Map<Long, Map<List<Object>, List<List<Object>>>> buckets = new LinkedHashMap<>();
        final Set<List<Object>> seen = new LinkedHashSet<>();
        for (final List<Object> row : rows) {
            final List<Object> key = key(row, keys);
            seen.add(key);
            buckets.computeIfAbsent(bucketStart((Long) row.getFirst(), stride), _ -> new LinkedHashMap<>())
                    .computeIfAbsent(key, _ -> new ArrayList<>()).add(row);
        }
        final List<List<Object>> answer = new ArrayList<>();
        if (fills.isEmpty()) {
            buckets.forEach((start, groups) -> groups.forEach((key, group) -> {
                final List<Object> cells = new ArrayList<>(List.of(start));
                cells.addAll(key);
                aggregates.forEach(aggregate -> cells.add(fold(aggregate, group)));
                answer.add(cells);
            }));
            return answer;
        }
        final List<Long> starts = new ArrayList<>();
        if (!buckets.isEmpty()) {
            final long last = Collections.max(buckets.keySet());
            // the next bucket is found by its half hours: the shortest stride generated
            for (long at = Collections.min(buckets.keySet()); at <= last; at += 30 * SqlTables.MINUTE_MICROS) {
                if (bucketStart(at, stride) == at) {
                    starts.add(at);
                }
            }
        }
        final Map<List<Object>, List<List<Object>>> columns = new HashMap<>();
        for (final List<Object> key : seen) {
            final List<List<Object>> filled = new ArrayList<>();
            for (int a = 0; a < aggregates.size(); a++) {
                final NavigableMap<Integer, Object> real = new TreeMap<>();
                for (int at = 0; at < starts.size(); at++) {
                    final List<List<Object>> group = buckets.getOrDefault(starts.get(at), Map.of()).get(key);
                    if (group != null) {
                        real.put(at, fold(aggregates.get(a), group));
                    }
                }
                filled.add(filled(fills.get(a), aggregates.get(a).type, real, starts));
            }
            columns.put(key, filled);
        }
        for (int at = 0; at < starts.size(); at++) {
            for (final List<Object> key : seen) {
                final List<Object> cells = new ArrayList<>(List.of(starts.get(at)));
                cells.addAll(key);
                for (final List<Object> column : columns.get(key)) {
                    cells.add(column.get(at));
                }
                answer.add(cells);
            }
        }
        return answer;
    }

    /// An aggregate and the type it answers.
    private record Aggregate(String sql, CdbType type) {
    }
}

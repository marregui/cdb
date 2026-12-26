package dev.marregui.cdb.internal.exec;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.UuidSamples;

/// Test helper: small random tables of one shape, and the statements that write them into cdb and into the reference
/// engine. `r` is partitioned by day and `q` by hour, `n` has no designated timestamp and a NULL here and there in
/// `ts`, `e` is empty. The reference's tables have one column more, `rn`, the place of the row in cdb's stored order.
record SqlTables(long baseMicros, List<Table> tables) {

    static final List<Column> COLUMNS = List.of(
            new Column("ts", CdbType.TIMESTAMP),
            new Column("s", CdbType.SYMBOL),
            new Column("v", CdbType.VARCHAR),
            new Column("l", CdbType.LONG),
            new Column("d", CdbType.DOUBLE),
            new Column("b", CdbType.BOOLEAN),
            new Column("j", CdbType.JSON),
            new Column("u", CdbType.UUID),
            new Column("da", CdbType.DOUBLE_ARRAY),
            new Column("la", CdbType.LONG_ARRAY));
    static final int TS = 0;
    static final int LONG_BOUND = 1_000_000;
    static final int ELEMENT_BOUND = 10;
    static final int ELEMENTS = 6;
    // every DOUBLE is a multiple of an eighth
    static final int DOUBLE_BITS = 3;
    static final int MAX_ROWS = 250;
    // nearly every row opens an hourly partition of 14 files, each forced to disk
    private static final int MAX_HOURLY_ROWS = 40;
    static final long MINUTE_MICROS = 60_000_000L;
    static final long HOUR_MICROS = 60 * MINUTE_MICROS;
    static final long DAY_MICROS = 24 * HOUR_MICROS;
    static final int DAYS = 4;
    // few enough that rows share them, one of them NULL's own pattern
    private static final List<UUID> UUIDS = List.of(UuidSamples.NULL, UuidSamples.NIL, UuidSamples.MAX,
            new UUID(1L, Long.MIN_VALUE), new UUID(1L, Long.MAX_VALUE), new UUID(Long.MIN_VALUE, 1L),
            new UUID(0x4F5A_0B1C_2D3E_4F60L, 0x9A7B_8C9D_0E1F_2A3BL));
    private static final int BATCH_ROWS = 100;
    // an ordinary week, the days around 1970 where microseconds change sign, and a leap day
    private static final List<String> BASES =
            List.of("2026-06-01T00:00:00Z", "1969-12-30T00:00:00Z", "2024-02-28T00:00:00Z");
    private static final List<String> TEXTS = List.of("a", "b", "B", "cc", "", "x y", "it's", "é", "%_", "a,b,c");
    private static final List<String> DOCUMENTS = List.of("null", "5", "\"cc\"", "true", "[]", "[1,2]", "{}");
    private static final List<String> MEMBERS =
            List.of("\"a\"", "\"cc\"", "\"it's\"", "\"q\\\"q\"", "\"\"", "null", "7", "true", "[1]", "{\"x\":2}");
    private static final List<String> NUMBERS = List.of("0", "1", "2", "-3", "12", "1.5", "-0.25", "null", "\"4\"");

    static String instant(final long micros) {
        return quoted(Instant.EPOCH.plus(micros, ChronoUnit.MICROS).toString());
    }

    /// The text of a UUID the rows of the tables hold, or of NULL's own pattern.
    static String uuid(final TwoSeedRandom random) {
        return UUIDS.get(random.nextInt(UUIDS.size())).toString();
    }

    static long micros(final String instant) {
        return ChronoUnit.MICROS.between(Instant.EPOCH, Instant.parse(instant));
    }

    static String quoted(final String text) {
        return '\'' + text.replace("'", "''") + '\'';
    }

    /// The text of an array of up to [#ELEMENTS] elements of `type`'s element type, some of them NULL, or none.
    static String array(final TwoSeedRandom random, final CdbType type) {
        final List<String> elements = new ArrayList<>();
        for (int i = random.between(0, ELEMENTS); i > 0; i--) {
            elements.add(random.percent(15) ? "null"
                    : type == CdbType.LONG_ARRAY ? String.valueOf(random.between(-3, ELEMENT_BOUND))
                            : String.valueOf(random.between(-20, 40) / 8.0));
        }
        return '[' + String.join(",", elements) + ']';
    }

    /// Tables drawn from `random`.
    static SqlTables random(final TwoSeedRandom random) {
        final long base = micros(BASES.get(random.nextInt(BASES.size())));
        return new SqlTables(base, List.of(
                table(random, base, "r", "DAY", random.percent(5) ? 0 : random.between(1, MAX_ROWS)),
                table(random, base, "q", "HOUR", random.between(0, MAX_HOURLY_ROWS)),
                table(random, base, "n", null, random.between(0, 40)),
                table(random, base, "e", "DAY", 0)));
    }

    Table table(final String name) {
        return tables.stream().filter(table -> table.name.equals(name)).findFirst().orElseThrow();
    }

    /// The same tables, `name` holding `rows` instead.
    SqlTables withRows(final String name, final List<List<Object>> rows) {
        return new SqlTables(baseMicros, tables.stream()
                .map(table -> table.name.equals(name) ? new Table(name, table.partitionBy, rows) : table)
                .toList());
    }

    // written as the reference writes documents, so a value read out of one has the same text on both sides
    private static String document(final TwoSeedRandom random) {
        if (random.percent(15)) {
            return DOCUMENTS.get(random.nextInt(DOCUMENTS.size()));
        }
        final List<String> members = new ArrayList<>();
        if (random.percent(80)) {
            members.add("\"k\":" + MEMBERS.get(random.nextInt(MEMBERS.size())));
        }
        if (random.percent(80)) {
            members.add("\"m\":" + NUMBERS.get(random.nextInt(NUMBERS.size())));
        }
        if (random.percent(60)) {
            final List<String> elements = new ArrayList<>();
            for (int i = random.nextInt(4); i > 0; i--) {
                elements.add(NUMBERS.get(random.nextInt(NUMBERS.size())));
            }
            members.add("\"a\":[" + String.join(",", elements) + ']');
        }
        if (random.percent(50)) {
            members.add("\"o\":{\"x\":" + NUMBERS.get(random.nextInt(NUMBERS.size())) + '}');
        }
        return '{' + String.join(",", members) + '}';
    }

    private static long longValue(final TwoSeedRandom random) {
        return random.percent(5) ? random.between(-LONG_BOUND, LONG_BOUND) : random.between(-3, 10);
    }

    private static Table table(
            final TwoSeedRandom random, final long base, final String name, final String partitionBy, final int size) {
        final List<List<Object>> rows = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            final List<Object> row = new ArrayList<>();
            row.add(partitionBy == null && random.percent(15) ? null : base + timeOffset(random));
            row.add(random.percent(15) ? null : TEXTS.get(random.nextInt(4)));
            row.add(random.percent(15) ? null : TEXTS.get(random.nextInt(TEXTS.size())));
            row.add(random.percent(15) ? null : longValue(random));
            row.add(random.percent(15) ? null : random.between(-20, 40) / 8.0);
            row.add(random.percent(10) ? null : random.nextBoolean());
            row.add(random.percent(10) ? null : document(random));
            row.add(random.percent(10) ? null : uuid(random));
            row.add(random.percent(15) ? null : array(random, CdbType.DOUBLE_ARRAY));
            row.add(random.percent(15) ? null : array(random, CdbType.LONG_ARRAY));
            rows.add(row);
        }
        return new Table(name, partitionBy, rows);
    }

    // half of the instants sit on a grid of half hours, so many rows share one
    private static long timeOffset(final TwoSeedRandom random) {
        return random.percent(70)
                ? random.nextInt(DAYS * 48) * 30 * MINUTE_MICROS
                : (long) (random.nextDouble() * DAYS * DAY_MICROS);
    }

    /// A column of every table.
    record Column(String name, CdbType type) {
    }

    /// One table: `partitionBy` is null for a plain list, `rows` are in the order they are inserted.
    record Table(String name, String partitionBy, List<List<Object>> rows) {

        List<String> cdbStatements() {
            final List<String> statements = new ArrayList<>();
            final List<String> columns = COLUMNS.stream().map(column -> column.name + ' ' + column.type).toList();
            statements.add("CREATE TABLE " + name + " (" + String.join(", ", columns) + ')'
                    + (partitionBy == null ? "" : " TIMESTAMP(ts) PARTITION BY " + partitionBy));
            addInserts(statements, rows, false);
            return statements;
        }

        List<String> referenceStatements() {
            final List<String> statements = new ArrayList<>();
            statements.add("CREATE TABLE " + name + " (rn BIGINT, ts BIGINT, s VARCHAR, v VARCHAR, l BIGINT, d DOUBLE,"
                    + " b BOOLEAN, j JSON, u UUID, da DOUBLE[], la BIGINT[])");
            addInserts(statements, stored(), true);
            return statements;
        }

        /// The rows as cdb stores them: in time order, rows of one instant in the order they came.
        List<List<Object>> stored() {
            return partitionBy == null ? rows
                    : rows.stream().sorted(Comparator.comparingLong(row -> (Long) row.get(TS))).toList();
        }

        private static String literal(final Object value, final CdbType type, final boolean reference) {
            return switch (type) {
                // cdb: "A BOOLEAN has no NULL: a missing BOOLEAN reads false"
                case BOOLEAN -> value == null && reference ? "false" : String.valueOf(value);
                case TIMESTAMP -> value == null || reference ? String.valueOf(value) : instant((Long) value);
                case SYMBOL, VARCHAR, JSON -> value == null ? "NULL" : quoted((String) value);
                // "`80000000-0000-0000-8000-000000000000` is `NULL`"
                case UUID -> value == null || reference && value.equals(UuidSamples.NULL.toString()) ? "NULL"
                        : quoted((String) value);
                case LONG, DOUBLE, TIMESTAMP_NS -> String.valueOf(value);
                case DOUBLE_ARRAY, LONG_ARRAY -> value == null ? "NULL" : reference
                        ? SqlDialects.array(type, (String) value).ref() : SqlDialects.array(type, (String) value).cdb();
                case BINARY -> throw new IllegalArgumentException("no generated table has a BINARY column");
            };
        }

        private void addInserts(
                final List<String> statements, final List<List<Object>> source, final boolean reference) {
            for (int from = 0; from < source.size(); from += BATCH_ROWS) {
                final StringBuilder sql = new StringBuilder("INSERT INTO ").append(name).append(" VALUES ");
                for (int i = from; i < Math.min(from + BATCH_ROWS, source.size()); i++) {
                    sql.append(i == from ? "(" : ", (").append(reference ? i + ", " : "");
                    for (int c = 0; c < COLUMNS.size(); c++) {
                        sql.append(c == 0 ? "" : ", ")
                                .append(literal(source.get(i).get(c), COLUMNS.get(c).type, reference));
                    }
                    sql.append(')');
                }
                statements.add(sql.toString());
            }
        }
    }
}

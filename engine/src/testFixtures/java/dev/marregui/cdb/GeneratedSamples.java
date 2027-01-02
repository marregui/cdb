package dev.marregui.cdb;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.random.RandomGenerator;

import static org.assertj.core.api.Assertions.assertThat;

/// Tables whose columns of every type are generated from a JSON column, random documents to write into them, and the
/// check they all must pass: each stored value is what `CAST(<lookup> AS <type>)` gives on the stored document.
public final class GeneratedSamples {

    /// A generated column of each type from a text lookup of a member and of an array element's member, and of each
    /// type a JSON lookup casts to, written with every form of lookup and of cast the clause takes.
    public static final List<Column> COLUMNS = List.of(
            new Column("b1", CdbType.BOOLEAN, "doc ->> 'v'", "doc ->> 'v'"),
            new Column("b2", CdbType.BOOLEAN, "json_extract(doc, '$.a[1].v')", "(doc -> 'a' -> 1 ->> 'v')::BOOLEAN"),
            new Column("l1", CdbType.LONG, "doc ->> 'v'", "CAST(doc ->> 'v' AS LONG)"),
            new Column("l2", CdbType.LONG, "json_extract(doc, '$.a[1].v')", "json_extract(doc, '$.a[1].v')"),
            new Column("d1", CdbType.DOUBLE, "doc ->> 'v'", "(doc ->> 'v')::DOUBLE"),
            new Column("d2", CdbType.DOUBLE, "json_extract(doc, '$.a[1].v')", "doc -> 'a' -> 1 ->> 'v'"),
            new Column("t1", CdbType.TIMESTAMP, "doc ->> 'v'", "doc ->> 'v'"),
            new Column("t2", CdbType.TIMESTAMP, "json_extract(doc, '$.a[1].v')", "json_extract(doc, '$.a[1].v')"),
            new Column("p1", CdbType.TIMESTAMP_NS, "doc ->> 'v'", "doc ->> 'v'"),
            new Column("p2", CdbType.TIMESTAMP_NS, "json_extract(doc, '$.a[1].v')", "json_extract(doc, '$.a[1].v')"),
            new Column("s1", CdbType.SYMBOL, "doc ->> 'v'", "doc ->> 'v'"),
            new Column("s2", CdbType.SYMBOL, "json_extract(doc, '$.a[1].v')", "json_extract(doc, '$.a[1].v')"),
            new Column("v1", CdbType.VARCHAR, "doc ->> 'v'", "doc ->> 'v'"),
            new Column("v2", CdbType.VARCHAR, "json_extract(doc, '$.a[1].v')", "json_extract(doc, '$.a[1].v')"),
            new Column("v3", CdbType.VARCHAR, "doc -> 'v'", "doc -> 'v'"),
            new Column("v4", CdbType.VARCHAR, "doc ->> 'odd ''name'", "doc ->> 'odd ''name'"),
            new Column("j1", CdbType.JSON, "doc ->> 'v'", "doc ->> 'v'"),
            new Column("j2", CdbType.JSON, "json_extract(doc, '$.a[1].v')", "json_extract(doc, '$.a[1].v')"),
            new Column("j3", CdbType.JSON, "doc -> 'v'", "(doc -> 'v')::JSON"),
            new Column("j4", CdbType.JSON, "json_extract_json(doc, '$.a')", "json_extract_json(doc, '$.a')"),
            new Column("u1", CdbType.UUID, "doc ->> 'v'", "doc ->> 'v'"),
            new Column("u2", CdbType.UUID, "json_extract(doc, '$.a[1].v')", "json_extract(doc, '$.a[1].v')"));

    private GeneratedSamples() {
    }

    /// Creates `table` with a row number `n`, a document `doc` and [#COLUMNS]; `options` follows the column list.
    public static void create(final Cdb cdb, final String table, final String options) {
        final StringBuilder sql = new StringBuilder("CREATE TABLE ").append(table)
                .append(" (ts TIMESTAMP, n LONG, doc JSON");
        for (final Column column : COLUMNS) {
            sql.append(", ").append(column.declaration());
        }
        cdb.run(sql.append(") ").append(options).toString());
    }

    /// `count` documents, objects all: `v` and the `v` of the second element of `a` of every kind, or missing.
    public static List<String> documents(final RandomGenerator random, final int count) {
        final List<String> documents = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            final StringBuilder doc = new StringBuilder("{");
            if (random.nextInt(8) != 0) {
                doc.append("\"v\": ").append(value(random)).append(", ");
            }
            switch (random.nextInt(8)) {
                case 0 -> doc.append("\"a\":[],");
                case 1 -> doc.append("\"a\":{\"v\":1},");
                case 2 -> doc.append("\"a\":null, ");
                case 3 -> doc.append("\"a\" : [1, [2]],");
                default -> doc.append("\"a\":[{\"v\":0} , {\"w\":[1,2],\"v\":").append(value(random)).append("}, 3],");
            }
            if (random.nextInt(8) == 0) {
                // a name written twice
                doc.append("\"v\":7,");
            }
            if (random.nextInt(4) == 0) {
                doc.append("\"odd 'name\":").append(value(random)).append(',');
            }
            documents.add(doc.append("\"z\":").append(random.nextInt(100)).append('}').toString());
        }
        return documents;
    }

    /// `text` as an SQL string, NULL for null.
    public static String literal(final String text) {
        return text == null ? "NULL" : '\'' + text.replace("'", "''") + '\'';
    }

    /// Each generated column of `table` holds, row by row, what a query's cast of its lookup gives on the document,
    /// here in the column `document`; a text that is not JSON, which that cast refuses, is NULL, and so is, in a LONG
    /// column, one with a blank or a plus sign, which that cast reads and the releases before it did not. A DOUBLE
    /// column reads `5d` and `0x1p3` as they did, which that cast does not.
    public static void assertFilled(final Cdb cdb, final String table, final String document, final String context) {
        for (final Column column : COLUMNS) {
            final String lookup = column.lookup().replace("doc", document);
            final String cast = "CAST(" + lookup + " AS " + column.type() + ')';
            final boolean textToJson = column.type() == CdbType.JSON
                    && (lookup.contains("->>") || lookup.contains("json_extract("));
            final CdbResult stored = cdb.run("SELECT " + column.name() + " FROM " + table);
            final String expected = textToJson
                    ? "CASE WHEN json_type(" + lookup + ") IS NOT NULL THEN " + lookup + " END"
                    : column.type() == CdbType.LONG ? "CASE WHEN " + lookup + " NOT LIKE '% %' AND " + lookup
                            + " NOT LIKE '+%' THEN " + cast + " END"
                    : column.type() == CdbType.DOUBLE ? "CASE WHEN (" + lookup + ") = '5d' THEN 5.0 WHEN ("
                            + lookup + ") = '0x1p3' THEN 8.0 ELSE " + cast + " END"
                    : cast;
            final CdbResult queried = cdb.run("SELECT " + expected + " FROM " + table);
            assertThat(stored.type(0)).isEqualTo(column.type());
            assertThat(values(stored)).as("%s %s = %s [%s]", table, column.name(), cast, context)
                    .isEqualTo(values(queried));
        }
    }

    /// The values of the first column of `result`, comparable across the text types; null for NULL.
    public static List<Object> values(final CdbResult result) {
        final List<Object> values = new ArrayList<>();
        for (int row = 0; row < result.rowCount(); row++) {
            values.add(result.isNull(row, 0) ? null : switch (result.type(0)) {
                case BOOLEAN -> result.getBoolean(row, 0);
                case LONG, TIMESTAMP, TIMESTAMP_NS -> result.getLong(row, 0);
                case DOUBLE -> result.getDouble(row, 0);
                case SYMBOL, VARCHAR, JSON -> result.getText(row, 0);
                case DOUBLE_ARRAY, LONG_ARRAY, BINARY ->
                        throw new IllegalArgumentException("no column of arrays or of BINARY is generated");
                case UUID -> result.getUuid(row, 0);
            });
        }
        return values;
    }

    // a JSON value of any kind; many are texts that one of the column types reads, or nearly
    private static String value(final RandomGenerator random) {
        return switch (random.nextInt(25)) {
            case 0 -> "null";
            case 1 -> Integer.toString(random.nextInt(2_000) - 1_000);
            case 2 -> Long.toString(random.nextLong());
            case 3 -> Double.toString(random.nextGaussian() * 1e3);
            case 4 -> List.of("9223372036854775807", "-9223372036854775808", "9223372036854775808", "1e400", "-0.0",
                    "1E2", "12.50").get(random.nextInt(7));
            case 5 -> random.nextBoolean() ? "true" : "false";
            case 6 -> List.of("\"true\"", "\"TRUE\"", "\"t\"", "\"1\"", "\"no\"").get(random.nextInt(5));
            case 7 -> '"' + Integer.toString(random.nextInt(1_000)) + '"';
            case 8 -> List.of("\" 42 \"", "\"4.5\"", "\"1e3\"", "\"0x1p3\"", "\"NaN\"", "\"Infinity\"", "\"-\"",
                    "\"12abc\"", "\"5d\"", "\"+42\"").get(random.nextInt(10));
            case 9 -> "\"2026-1" + random.nextInt(3) + "-0" + (1 + random.nextInt(9)) + "T10:20:30."
                    + (100_000 + random.nextInt(900_000)) + "Z\"";
            case 10 -> List.of("\"2026-11-15\"", "\"2026-11-15 10:20:30\"", "\"2026-11-15T10:20:30.123456789Z\"",
                    "\"2026-13-45\"", "\"2026-11-15T10:20:30+02:00\"").get(random.nextInt(5));
            case 11 -> '"' + new UUID(random.nextLong(), random.nextLong()).toString() + '"';
            case 12 -> '"' + UuidSamples.MAX.toString().toUpperCase(Locale.ROOT) + '"';
            case 13 -> '"' + UuidSamples.NULL.toString() + '"';
            case 14 -> "\"\"";
            // escapes: a quote, a backslash, controls, a letter past ASCII, a pair past the first plane
            case 15 -> "\"q\\\" b\\\\ s\\/ \\n\\t \\u00e9 \\ud83d\\ude00\"";
            // digits written as escapes
            case 16 -> "\"\\u0034\\u0032\"";
            case 17 -> "\"é漢😀\"";
            case 18 -> "[1, {\"x\" : null}]";
            case 19 -> "{\"v\":{\"v\":" + random.nextInt(9) + "}}";
            // a text that is JSON itself
            case 20 -> "\"{\\\"x\\\":[1,2]}\"";
            case 21 -> "[]";
            // half a pair
            case 22 -> "\"\\ud83d x\"";
            case 23 -> "\"" + "x".repeat(random.nextInt(300)) + '"';
            default -> "\"ab" + random.nextInt(5) + '"';
        };
    }

    /// A generated column: the `lookup` its values equal the cast of, and the `expression` its clause has.
    public record Column(String name, CdbType type, String lookup, String expression) {

        /// The column as `CREATE TABLE` and `ALTER TABLE … ADD COLUMN` take it.
        public String declaration() {
            return name + ' ' + type + " GENERATED ALWAYS AS (" + expression + ") STORED";
        }
    }
}

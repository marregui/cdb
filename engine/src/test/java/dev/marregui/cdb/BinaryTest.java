package dev.marregui.cdb;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.StringJoiner;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.internal.exec.ReferenceCursors;
import dev.marregui.cdb.internal.vector.QueryMemory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// BINARY values in statements: the DDL that takes them, the appender and SQL that write them and a reopen that keeps
/// them, casts and functions by example, and what would order, hash or convert them, each refused by its message.
class BinaryTest {

    /// Over 1 MiB, the longest a value could be by a limit of a mebibyte.
    private static final int LARGE = (1 << 20) + 12_345;
    /// The wide rows hold 16 MB.
    private static final int WIDE_BYTES = 80_000;
    private static final int WIDE_ROWS = 200;
    private static final long LARGE_BUDGET_BYTES = 1L << 30;
    private static final long SMALL_BUDGET_BYTES = 4L << 20;

    @TempDir
    private Path root;

    private Cdb cdb;

    @BeforeEach
    void create() {
        cdb = Cdb.open(root);
        cdb.run("CREATE TABLE t (ts TIMESTAMP, n LONG, b BINARY, s VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
        try (final CdbAppender appender = cdb.appender()) {
            appender.table("t").longColumn("n", 1L).binaryColumn("b", new byte[]{(byte) 0xde, (byte) 0xad})
                    .stringColumn("s", "\\xDEAD").at(0L);
            appender.table("t").longColumn("n", 2L).binaryColumn("b", new byte[0]).at(1L);
            appender.table("t").longColumn("n", 3L).at(2L);
        }
    }

    @AfterEach
    void close() {
        cdb.close();
    }

    /// Each byte value alone, all of them together, no bytes, NULL and a value over 1 MiB, written by the appender and
    /// by SQL, read back the same from the handle that wrote them and after a reopen.
    @Test
    void everyValueReadsBack() {
        final Random random = ReferenceCursors.random("everyValueReadsBack");
        final List<byte[]> values = new ArrayList<>();
        final byte[] all = new byte[256];
        for (int i = 0; i < all.length; i++) {
            all[i] = (byte) i;
            values.add(new byte[]{(byte) i});
        }
        values.add(all);
        values.add(new byte[0]);
        values.add(null);
        final byte[] large = new byte[LARGE];
        random.nextBytes(large);
        values.add(large);
        cdb.run("CREATE TABLE appended (ts TIMESTAMP, b BINARY) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("CREATE TABLE inserted (ts TIMESTAMP, b BINARY) TIMESTAMP(ts) PARTITION BY DAY");
        try (final CdbAppender appender = cdb.appender()) {
            for (int i = 0; i < values.size(); i++) {
                appender.table("appended").binaryColumn("b", values.get(i)).at(i);
            }
        }
        for (int i = 0; i < values.size(); i++) {
            final byte[] value = values.get(i);
            cdb.run("INSERT INTO inserted VALUES (" + i + ", "
                    + (value == null ? "NULL" : "'\\x" + HexFormat.of().formatHex(value) + "'::BINARY") + ')');
        }
        assertValues("appended", values);
        assertValues("inserted", values);
        cdb.close();
        cdb = Cdb.open(root);
        assertValues("appended", values);
        assertValues("inserted", values);
    }

    /// The appender adds the column a row names and the table lacks, and copies the bytes: the caller's array is its
    /// own again when the call returns. The array a result gives is the caller's too.
    @Test
    void theAppenderAddsTheColumnAndCopies() {
        final byte[] value = {1, 2, 3};
        try (final CdbAppender appender = cdb.appender()) {
            appender.table("t").longColumn("n", 4L).binaryColumn("added", value);
            Arrays.fill(value, (byte) 9);
            appender.at(3L);
        }
        final CdbResult rows = cdb.run("SELECT added FROM t ORDER BY ts");
        assertThat(rows.type(0)).isEqualTo(CdbType.BINARY);
        assertThat(rows.getBinary(0, 0)).isNull();
        Arrays.fill(rows.getBinary(3, 0), (byte) 7);
        assertThat(rows.getBinary(3, 0)).containsExactly(1, 2, 3);
    }

    /// A value goes into a column of its own type only, by the appender as by SQL.
    @Test
    void theAppenderRefusesAnotherType() {
        try (final CdbAppender appender = cdb.appender()) {
            assertThatThrownBy(() -> {
                appender.table("t").binaryColumn("s", new byte[]{1});
                appender.at(4L);
            }).isInstanceOf(CdbException.class).hasMessageContaining("BINARY").hasMessageContaining("column=s");
        }
        for (final String value : List.of("'\\xdead'", "1", "JSON: [1]")) {
            assertThatThrownBy(() -> cdb.run("INSERT INTO t (ts, b) VALUES (9, " + value + ')')).as(value)
                    .isInstanceOf(CdbException.class).hasMessageContaining("BINARY");
        }
        assertThat(cdb.run("SELECT count() FROM t").getLong(0, 0)).isEqualTo(3L);
    }

    /// The names of other databases create the same type, which the catalog calls BINARY.
    @ParameterizedTest
    @ValueSource(strings = {"BINARY", "BYTEA", "BLOB", "VARBINARY", "bytea"})
    void everyNameIsTheType(final String name) {
        cdb.run("CREATE TABLE x (ts TIMESTAMP, b " + name + ") TIMESTAMP(ts) PARTITION BY DAY");
        assertThat(texts("SELECT type FROM table_columns('x')")).containsExactly("TIMESTAMP", "BINARY");
        assertThat(texts("SELECT ('\\x01'::" + name + ")::VARCHAR")).containsExactly("\\x01");
    }

    /// `ALTER TABLE` adds, renames and drops a BINARY column; the rows there before read NULL in the added one.
    @Test
    void alterTableTakesBinary() {
        cdb.run("ALTER TABLE t ADD COLUMN e BINARY");
        cdb.run("ALTER TABLE t RENAME COLUMN b TO f");
        assertThat(texts("SELECT e::VARCHAR, f::VARCHAR FROM t ORDER BY ts"))
                .containsExactly("NULL|\\xdead", "NULL|\\x", "NULL|NULL");
        cdb.run("ALTER TABLE t DROP COLUMN f");
        assertThat(cdb.run("SELECT * FROM t").columnCount()).isEqualTo(4);
    }

    /// Statements that only pass a value on return it: a filter on another column, a join, an order by another column,
    /// a subquery, a union that keeps every row, a copy into another table, and a count of the values there.
    @Test
    void statementsPassValuesOn() {
        assertDead("SELECT b FROM t WHERE n = 1");
        assertDead("SELECT b FROM t ORDER BY n LIMIT 1");
        assertDead("SELECT q.b FROM (SELECT n, b FROM t) q WHERE q.n < 2");
        assertDead("SELECT a.b FROM t a JOIN t b ON a.n = b.n WHERE b.n = 1");
        assertDead("SELECT b FROM t WHERE n = 1 UNION ALL SELECT b FROM t WHERE n = 9");
        assertDead("SELECT b FROM t WHERE b = '\\xdead'::BINARY");
        cdb.run("CREATE TABLE copied (ts TIMESTAMP, b BINARY) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO copied SELECT ts, b FROM t");
        assertDead("SELECT b FROM copied ORDER BY ts LIMIT 1");
        assertThat(cdb.run("SELECT count(b), count() FROM t").getLong(0, 0)).isEqualTo(2L);
        assertThat(cdb.run("SELECT n FROM t WHERE b IS NULL").getLong(0, 0)).isEqualTo(3L);
        assertThat(cdb.run("SELECT count() FROM t WHERE b IS NOT NULL").getLong(0, 0)).isEqualTo(2L);
    }

    /// An ASOF join that repeats one large value beside a page of rows ends its pages by the bytes they hold: a page
    /// of 1,024 copies would be past the size of an array.
    @Test
    void anAsOfJoinRepeatsALargeValue() {
        cdb.run("CREATE TABLE ticks (ts TIMESTAMP, n LONG) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO ticks SELECT timestamp_sequence(1000, 1), 1 FROM long_sequence(2048)");
        cdb.run("CREATE TABLE images (ts TIMESTAMP, b BINARY) TIMESTAMP(ts) PARTITION BY DAY");
        try (final CdbAppender appender = cdb.appender()) {
            appender.table("images").binaryColumn("b", new byte[2 * LARGE]).at(1L);
        }
        final CdbResult rows = cdb.run("SELECT sum(length(b)) FROM (SELECT a.ts, i.b FROM ticks a ASOF JOIN images i)");
        assertThat(rows.getLong(0, 0)).isEqualTo(2_048L * 2 * LARGE);
    }

    /// `first`, `last` and `count` take BINARY values, over a table, by group and by time with a filled gap.
    @Test
    void aggregatesKeepValues() {
        cdb.run("INSERT INTO t (ts, n, b) VALUES (3600000000, 4, '\\x00ff'::BINARY)");
        assertThat(texts("SELECT first(b)::VARCHAR, last(b)::VARCHAR, count(b)::VARCHAR FROM t"))
                .containsExactly("\\xdead|\\x00ff|3");
        assertThat(texts("SELECT first(b)::VARCHAR FROM t WHERE n = 1 OR n = 4 GROUP BY n ORDER BY n"))
                .containsExactly("\\xdead", "\\x00ff");
        assertThat(texts("SELECT v::VARCHAR FROM (SELECT ts, first(b) v FROM t SAMPLE BY 30m FILL(PREV))"))
                .containsExactly("\\xdead", "\\xdead", "\\x00ff");
    }

    /// A window function that answers the value of one row of its frame answers a BINARY value.
    @Test
    void windowsPassValuesOn() {
        assertThat(texts("SELECT p::VARCHAR, q::VARCHAR, f::VARCHAR FROM (SELECT ts, lag(b) OVER (ORDER BY ts) p, "
                + "lead(b) OVER (ORDER BY ts) q, first_value(b) OVER (ORDER BY ts) f FROM t) ORDER BY ts"))
                .containsExactly("NULL|\\x|\\xdead", "\\xdead|NULL|\\xdead", "\\x|NULL|\\xdead");
    }

    /// The default of `lag` and `lead` is a constant, which for bytes and for an array is a cast or a call.
    @Test
    void aWindowDefaultIsAConstantValue() {
        assertThat(texts("SELECT p::VARCHAR, q::VARCHAR FROM (SELECT ts, lag(b, 1, '\\x00'::BINARY) OVER (ORDER BY "
                + "ts) p, lead(b, 2, decode('/w==', 'base64')) OVER (PARTITION BY s ORDER BY ts) q FROM t) ORDER BY "
                + "ts")).containsExactly("\\x00|\\xff", "\\xdead|\\xff", "\\x|\\xff");
        assertThat(texts("SELECT lag(ARRAY[n], 1, ARRAY[7]) OVER (ORDER BY ts)::VARCHAR FROM t LIMIT 1"))
                .containsExactly("[7]");
        assertThat(cdb.run("SELECT lag(b, 1, '\\x00'::BINARY) OVER (ORDER BY ts) FROM t WHERE n > 9").rowCount())
                .isZero();
        assertThatThrownBy(() -> cdb.run("SELECT lag(b, 1, b) OVER (ORDER BY ts) FROM t"))
                .isInstanceOf(CdbException.class).hasMessageContaining("non-constant window argument");
    }

    /// Bytes joined in an `UPDATE` stay bytes.
    @Test
    void anUpdateAppendsBytes() {
        cdb.run("UPDATE t SET b = b || '\\xff'::BINARY WHERE n < 3");
        assertThat(texts("SELECT b::VARCHAR FROM t ORDER BY ts")).containsExactly("\\xdeadff", "\\xff", "NULL");
    }

    /// `LATEST ON` answers BINARY values, and is not partitioned by one.
    @Test
    void latestOnTakesBinary() {
        assertThat(texts("SELECT b::VARCHAR FROM t LATEST ON ts PARTITION BY n"))
                .containsExactly("\\xdead", "\\x", "NULL");
        assertThatThrownBy(() -> cdb.run("SELECT n FROM t LATEST ON ts PARTITION BY b"))
                .isInstanceOf(CdbException.class).hasMessage("cannot partition by a BINARY value [type=BINARY]");
    }

    /// `UPDATE` and `DELETE` over other columns leave the values of the rows they rewrite and keep; an `UPDATE` of the
    /// column writes bytes and NULL.
    @Test
    void updatesAndDeletes() {
        cdb.run("UPDATE t SET n = n + 10 WHERE n < 3");
        cdb.run("DELETE FROM t WHERE n = 12");
        assertThat(texts("SELECT n::VARCHAR, b::VARCHAR FROM t ORDER BY ts")).containsExactly("11|\\xdead", "3|NULL");
        cdb.run("UPDATE t SET b = convert_to('h\u00e9', 'UTF8') WHERE n = 3");
        cdb.run("UPDATE t SET b = NULL WHERE n = 11");
        assertThat(texts("SELECT b::VARCHAR FROM t ORDER BY ts")).containsExactly("NULL", "\\x68c3a9");
    }

    /// What would order, hash, group or convert a value is refused before a row is read, naming its type.
    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT b FROM t UNION SELECT b FROM t",
            "SELECT b FROM t EXCEPT SELECT b FROM t",
            "SELECT n FROM t WHERE b IN (SELECT b FROM t)",
            "SELECT n FROM t WHERE b IN (b)",
            "SELECT n FROM t WHERE b BETWEEN b AND b",
            "SELECT count(DISTINCT b) FROM t",
            "SELECT count_distinct(b) FROM t",
            "SELECT min(b) FROM t",
            "SELECT max(b) FROM t",
            "SELECT sum(b) FROM t",
            "SELECT row_number() OVER (PARTITION BY b) FROM t",
            "SELECT row_number() OVER (ORDER BY b) FROM t",
            "SELECT b % 2 FROM t",
            "SELECT -b FROM t",
            "SELECT b[1] FROM t",
            "SELECT upper(b) FROM t",
            "SELECT n FROM t WHERE b LIKE 'x'",
            "SELECT b || s FROM t",
            "SELECT concat(b, 1) FROM t",
            "SELECT * FROM json_each(JSON: [{\"b\":\"3q0=\"}] COLUMNS(b BINARY))",
            "SELECT b::LONG FROM t",
            "SELECT b::JSON FROM t",
            "SELECT b::UUID FROM t",
            "SELECT b::DOUBLE[] FROM t",
            "SELECT 1::BINARY",
            "SELECT now()::BINARY",
            "SELECT (JSON: [1])::BINARY",
            "SELECT ARRAY[1]::BINARY",
            "SELECT ARRAY[b] FROM t",
            "SELECT json_array(b) FROM t",
            "SELECT json_object('a', b) FROM t",
            "SELECT json_array_agg(b) FROM t",
            "SELECT json_object_agg('a', b) FROM t",
            "SELECT max(b) OVER (ORDER BY ts) FROM t",
            "SELECT encode(s, 'hex') FROM t",
            "SELECT decode(b, 'hex') FROM t",
            "SELECT convert_from(s, 'UTF8') FROM t",
            "SELECT convert_to(b, 'UTF8') FROM t",
    })
    void whatInterpretsAValueIsRefused(final String sql) {
        assertThatThrownBy(() -> cdb.run(sql)).isInstanceOf(CdbException.class)
                .hasMessageContaining(sql.contains("(s,") ? "VARCHAR" : "BINARY");
    }

    /// The refusals say what cannot be done with a BINARY value, as those of an array do, and which encodings there
    /// are.
    @ParameterizedTest
    @CsvSource(delimiter = '~', quoteCharacter = '`', textBlock = """
            SELECT n FROM t WHERE b < b ~ cannot apply function to argument types [function=<, args=[BINARY, BINARY]]
            SELECT n FROM t WHERE b > b ~ cannot apply function to argument types [function=>, args=[BINARY, BINARY]]
            SELECT n FROM t WHERE b = s ~ cannot apply function to argument types [function==, args=[BINARY, VARCHAR]]
            SELECT n FROM t ORDER BY b ~ cannot order by a BINARY value [type=BINARY]
            SELECT count() FROM t GROUP BY b ~ cannot group by a BINARY value [type=BINARY]
            SELECT ts, b, count() FROM t SAMPLE BY 1h ~ cannot group by a BINARY value [type=BINARY]
            SELECT DISTINCT b FROM t ~ cannot take distinct rows of a BINARY value [type=BINARY]
            SELECT a.n FROM t a JOIN t b ON a.b = b.b ~ cannot join on a BINARY value [type=BINARY]
            SELECT a.n FROM t a ASOF JOIN t b ON b ~ cannot join on a BINARY value [type=BINARY]
            SELECT a.n FROM t a LEFT JOIN t b ON a.n = b.n AND a.b = b.b ~ cannot join on a BINARY value [type=BINARY]
            CREATE TABLE x (ts TIMESTAMP, a BINARY) TIMESTAMP(ts) PARTITION BY DAY DEDUP UPSERT KEYS(ts, a) \
            ~ cannot dedup by BINARY column [column=a, type=BINARY]
            CREATE TABLE x (a BLOB) TIMESTAMP(a) ~ cannot designate non-timestamp column [column=a, type=BINARY]
            SELECT n FROM t WHERE b = JSON: [1] ~ cannot compare a BINARY value with JSON; encode it as text \
            [type=BINARY]
            SELECT encode(b, 'hexx') FROM t ~ unknown encode encoding, use one of: hex, base64 [encoding=hexx]
            SELECT decode(s, 'utf8') FROM t ~ unknown decode encoding, use one of: hex, base64 [encoding=utf8]
            SELECT convert_from(b, 'LATIN1') FROM t ~ unknown convert_from encoding, use one of: UTF8 [encoding=LATIN1]
            SELECT convert_to(s, 'hex') FROM t ~ unknown convert_to encoding, use one of: UTF8 [encoding=hex]
            SELECT encode(b, s) FROM t ~ argument must be a constant [function=encode]
            """)
    void aRefusalSaysWhy(final String sql, final String message) {
        assertThatThrownBy(() -> cdb.run(sql)).isInstanceOf(CdbException.class).hasMessageStartingWith(message);
        assertThat(texts("SELECT count()::VARCHAR FROM t")).containsExactly("3");
    }

    /// Casts, functions and conditionals, each beside its value in the text form.
    @ParameterizedTest
    @CsvSource(delimiter = '~', quoteCharacter = '`', nullValues = "NULL", textBlock = """
            b ~ \\xdead
            '\\xDEAD'::BINARY ~ \\xdead
            '\\x'::BINARY ~ \\x
            s::BINARY ~ \\xdead
            CAST(lower('dead') AS BYTEA) ~ NULL
            CAST(lower('') AS BYTEA) ~ NULL
            CAST(lower('\\xabc') AS BYTEA) ~ NULL
            CAST(lower('\\xag') AS BYTEA) ~ NULL
            CAST(upper('\\xdead') AS BYTEA) ~ NULL
            NULL::BINARY ~ NULL
            length(b) ~ 2
            length('\\x'::BINARY) ~ 0
            length(NULL::BINARY) ~ NULL
            length(convert_to('\u20ac', 'UTF8')) ~ 3
            b = '\\xDEAD'::BINARY ~ true
            b != '\\xdeae'::BINARY ~ true
            b = '\\xdeadbe'::BINARY ~ false
            encode(b, 'hex') ~ dead
            encode(b, 'BASE64') ~ 3q0=
            encode('\\x'::BINARY, 'hex') = '' ~ true
            decode('DEad', 'HEX') ~ \\xdead
            decode('3q0=', 'base64') ~ \\xdead
            decode('3q0', 'base64') ~ NULL
            decode('3q0==', 'base64') ~ NULL
            decode('dea', 'hex') ~ NULL
            decode('\\xdead', 'hex') ~ NULL
            decode('', 'hex') ~ \\x
            convert_from('\\x68c3a9'::BINARY, 'UTF8') ~ h\u00e9
            convert_from('\\xff'::BINARY, 'utf8') ~ NULL
            convert_from('\\xc3'::BINARY, 'UTF8') ~ NULL
            convert_from('\\xeda080'::BINARY, 'UTF8') ~ NULL
            convert_to('h\u00e9', 'UTF8') ~ \\x68c3a9
            convert_to(NULL::VARCHAR, 'UTF8') ~ NULL
            coalesce(NULL::BINARY, b) ~ \\xdead
            CASE WHEN n = 1 THEN b ELSE '\\x00'::BINARY END ~ \\xdead
            CASE WHEN n = 2 THEN b END ~ NULL
            b IS NULL ~ false
            b || '\\x00'::BINARY ~ \\xdead00
            '\\x01'::BINARY || b || '\\x'::BINARY ~ \\x01dead
            concat(b, NULL::BINARY, b) ~ \\xdeaddead
            convert_from('\\x68'::BINARY, 'UTF-8') ~ h
            """)
    void anExpressionAnswers(final String expression, final String expected) {
        final CdbResult rows = cdb.run("SELECT (" + expression + ")::VARCHAR FROM t WHERE n = 1");
        assertThat(rows.isNull(0, 0) ? null : rows.getText(0, 0)).isEqualTo(expected);
    }

    /// The values an aggregate or `LATEST ON` keeps count as query memory: a small budget refuses them, a large one
    /// ends empty.
    @ParameterizedTest
    @ValueSource(strings = {
            "first(b) a FROM wide GROUP BY n",
            "last(b) a FROM wide GROUP BY n",
            "b a FROM wide LATEST ON ts PARTITION BY n",
    })
    void keptValuesCountAsMemory(final String kept) {
        cdb.run("CREATE TABLE wide (ts TIMESTAMP, n LONG, b BINARY) TIMESTAMP(ts) PARTITION BY DAY");
        try (final CdbAppender appender = cdb.appender()) {
            for (int i = 0; i < WIDE_ROWS; i++) {
                appender.table("wide").longColumn("n", i).binaryColumn("b", new byte[WIDE_BYTES]).at(i);
            }
        }
        final String sql = "SELECT count() FROM (SELECT n, " + kept + ") WHERE a IS NOT NULL";
        final QueryMemory.Budget small = new QueryMemory.Budget(SMALL_BUDGET_BYTES);
        assertThatThrownBy(() -> QueryMemory.scoped(small, () -> cdb.run(sql)))
                .isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.isOverMemory()).isTrue());
        assertThat(small.usedBytes()).isZero();
        final QueryMemory.Budget large = new QueryMemory.Budget(LARGE_BUDGET_BYTES);
        assertThat(QueryMemory.scoped(large, () -> cdb.run(sql)).getLong(0, 0)).isEqualTo(WIDE_ROWS);
        assertThat(large.usedBytes()).isZero();
    }

    private List<String> texts(final String sql) {
        final CdbResult result = cdb.run(sql);
        final List<String> rows = new ArrayList<>(result.rowCount());
        for (int row = 0; row < result.rowCount(); row++) {
            final StringJoiner cells = new StringJoiner("|");
            for (int column = 0; column < result.columnCount(); column++) {
                cells.add(result.isNull(row, column) ? "NULL" : result.getText(row, column));
            }
            rows.add(cells.toString());
        }
        return rows;
    }

    private void assertDead(final String sql) {
        final CdbResult rows = cdb.run(sql);
        assertThat(rows.rowCount()).as(sql).isEqualTo(1);
        assertThat(rows.getBinary(0, 0)).as(sql).containsExactly(0xde, 0xad);
    }

    private void assertValues(final String table, final List<byte[]> values) {
        final CdbResult rows = cdb.run("SELECT b FROM " + table + " ORDER BY ts");
        assertThat(rows.rowCount()).isEqualTo(values.size());
        for (int i = 0; i < values.size(); i++) {
            // a failure prints the row's number, not a mebibyte
            assertThat(Arrays.equals(rows.getBinary(i, 0), values.get(i))).as("%s, row %d", table, i).isTrue();
            assertThat(rows.isNull(i, 0)).isEqualTo(values.get(i) == null);
        }
    }
}

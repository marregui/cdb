package dev.marregui.cdb.internal.planner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.plan.PlanText;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Field;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// `read_csv` and `read_parquet` as the planner sees them: which files make one table and which are refused, and that a
/// condition over a file answers as it does over a table of the same rows.
class FileSourcesTest {

    @TempDir
    private static Path root;
    private static Cdb db;

    /// A files folder, and a table `t` with the rows of its `rows.csv`.
    @BeforeAll
    static void open() throws IOException {
        final Path files = Files.createDirectories(root.resolve("files"));
        Files.writeString(files.resolve("rows.csv"), """
                x,d,s,ts
                1,1.5,a,2026-01-01T00:00:00Z
                2,-2.5,b,2026-01-02T00:00:00Z
                ,,,
                3,0.0,it's,2026-01-03T00:00:00Z
                -4,7.0,a,2026-01-04T00:00:00Z
                """);
        Files.writeString(files.resolve("ok.csv"), "a,b\n1,x\n");
        Files.writeString(files.resolve("twice.csv"), "a,A\n1,2\n");
        Files.writeString(files.resolve("wide.csv"), IntStream.rangeClosed(0, TableDef.MAX_COLUMNS)
                .mapToObj(i -> "c" + i).collect(Collectors.joining(",", "", "\n")));
        Files.createDirectories(files.resolve("same"));
        Files.writeString(files.resolve("same/1.csv"), "a,b\n1,x\n");
        Files.writeString(files.resolve("same/2.csv"), "B,A\ny,2\n");
        Files.createDirectories(files.resolve("less"));
        Files.writeString(files.resolve("less/1.csv"), "a,b\n1,x\n");
        Files.writeString(files.resolve("less/2.csv"), "a\n2\n");
        Files.createDirectories(files.resolve("more"));
        Files.writeString(files.resolve("more/1.csv"), "a\n1\n");
        Files.writeString(files.resolve("more/2.csv"), "a,c\n2,3\n");
        db = Cdb.open(root.resolve("db"), new CdbOptions(0L, 0L, files));
        db.run("create table t (x long, d double, s varchar, ts timestamp)");
        db.run("insert into t values (1, 1.5, 'a', '2026-01-01'), (2, -2.5, 'b', '2026-01-02'), "
                + "(null, null, null, null), (3, 0.0, 'it''s', '2026-01-03'), (-4, 7.0, 'a', '2026-01-04')");
    }

    /// The database is the class's own.
    @AfterAll
    static void close() {
        db.close();
    }

    /// Files that do not make one table, lists that name no column and arguments of another kind are refused.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            read_csv('wide.csv') | cannot read file with too many columns [file=wide.csv, columns=1025, limit=1024]
            read_csv('twice.csv') | cannot read file with two columns of one name [file=twice.csv, column=A]
            read_csv('less/*.csv') | cannot read files with different columns as one table [file=less/2.csv, column=b, \
            type=none, firstFile=less/1.csv, firstType=VARCHAR]
            read_csv('more/*.csv') | cannot read files with different columns as one table [file=more/2.csv, column=c, \
            type=VARCHAR, firstFile=more/1.csv, firstType=none]
            read_csv('ok.csv', 'zz long') | cannot find listed column in CSV header [file=ok.csv, column=zz]
            read_csv('ok.csv', '"a""q" long') | cannot find listed column in CSV header [file=ok.csv, column=a"q]
            read_csv('ok.csv', 'a long, A double') | cannot give column two types [column=A]
            read_csv('ok.csv', 'a') | cannot read column list; write it as 'name TYPE, name TYPE' [list=a]
            read_csv('ok.csv', 'a long,') | cannot read column list; write it as 'name TYPE, name TYPE' [list=a long,]
            read_csv('ok.csv', ', a long') | cannot read column list; write it as 'name TYPE, name TYPE' \
            [list=, a long]
            read_csv('ok.csv', '"a long') | cannot read column list; write it as 'name TYPE, name TYPE' \
            [list="a long]
            read_csv(upper('ok.csv')) | cannot call table function with an argument that is no text constant \
            [function=read_csv]
            read_csv('ok.csv', 'a foo') | cannot map unsupported type [type=foo]
            read_csv('ok.csv', 1) | cannot call table function with an argument that is no text constant \
            [function=read_csv]
            read_csv('a', 'b', 'c') | cannot call table function with wrong number of arguments [function=read_csv, \
            args=3, most=2]
            read_parquet() | cannot call table function with wrong number of arguments [function=read_parquet, \
            args=0, most=1]
            read_parquet('a', 'b') | cannot call table function with wrong number of arguments \
            [function=read_parquet, args=2, most=1]
            """)
    void aSourceThatIsNoTableIsRefused(final String source, final String message) {
        assertThatThrownBy(() -> db.explain("select * from " + source))
                .isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.position()).isEqualTo(14))
                .hasMessage(message);
    }

    /// Two files with the same columns in another order and case are one table, read by name.
    @Test
    void filesWithTheSameColumnsInAnotherOrderAreOneTable() {
        assertThat(rows("select a, b from read_csv('same/*.csv', 'a long') order by a"))
                .containsExactly("1 x", "2 y");
    }

    /// An archived file keeps its table's time order: it is a side of an ASOF join by that time and by no other, and
    /// its newest rows, all or one a key, are found as a table's are.
    @Test
    void anArchivedFileIsInTheOrderOfItsTime() throws IOException {
        db.run("create table days (ts timestamp, other timestamp, k varchar, v long) timestamp(ts) partition by day");
        db.run("insert into days values ('2026-06-01T01:00:00Z', '2026-06-01T09:00:00Z', 'a', 1), "
                + "('2026-06-01T02:00:00Z', '2026-06-01T08:00:00Z', 'b', 2), "
                + "('2026-06-01T03:00:00Z', '2026-06-01T07:00:00Z', 'a', 3)");
        db.run("alter table days detach partition list '2026-06-01' to parquet");
        final Path archived;
        try (final Stream<Path> found = Files.walk(root.resolve("db"))) {
            archived = found.filter(p -> p.toString().endsWith(".parquet")).findFirst().orElseThrow();
        }
        Files.copy(archived, root.resolve("files/days.parquet"));
        final String file = "read_parquet('days.parquet')";
        assertThat(rows("select a.v, b.k from " + file + " a asof join (select * from " + file + " where v != 2) b"))
                .containsExactly("1 a", "2 a", "3 a");
        assertThatThrownBy(() -> db.explain("select * from (select * from " + file
                + ") timestamp(other) a asof join " + file + " b")).isInstanceOf(CdbException.class)
                .hasMessageContaining("ASOF input requires an ascending designated timestamp [side=left]");
        assertThat(rows("select v, k from " + file + " order by ts desc limit 2")).containsExactly("3 a", "2 b");
        assertThat(rows("select v, k from " + file + " latest on ts partition by k"))
                .containsExactlyInAnyOrder("3 a", "2 b");
    }

    /// A number in GROUP BY is a position in the select list; a text is none, and is refused.
    @Test
    void aTextInGroupByIsNoPosition() {
        assertThatThrownBy(() -> rows("select count(*), 'z' from t group by 'z'")).isInstanceOf(CdbException.class)
                .hasMessage("cannot group by a text constant; name a column, or give its position [text=z]");
    }

    /// The terms a file scan is given leave out no row its filter keeps: bounds on each kind of column, either way
    /// round, with NULL, zero and text with a quote, answer as over a table of the same rows.
    @ParameterizedTest
    @ValueSource(strings = {
            "x > 1", "1 >= x", "x != 2", "x = 2.0", "x < 2.5", "x between 1 and 3", "x is null", "x in (1, 3)",
            "d > 0", "d = 0.0", "d >= -2.5", "d between -3 and 1", "d is not null",
            "s = 'a'", "s != 'a'", "s > 'a'", "'b' > s", "s >= 'it''s'", "s in ('b')", "s is null",
            "ts < '2026-01-03'", "ts between '2026-01-02' and '2026-01-03'", "ts in '2026-01-02'",
            "x > 0 and s = 'a'", "x > 2 or s = 'b'", "10 / x > 3",
    })
    void aConditionOverAFileAnswersAsOverATable(final String condition) {
        final String tail = " where " + condition + " order by x, s";
        final List<String> table = rows("select x, s from t" + tail);
        assertThat(table).isNotEmpty();
        assertThat(rows("select x, s from read_csv('rows.csv', 'x long, d double, ts timestamp')" + tail))
                .isEqualTo(table);
    }

    /// BETWEEN with its bounds the wrong way round holds for no row, of a table or of a file.
    @ParameterizedTest
    @ValueSource(strings = {"x between 3 and 1", "d between 1 and -3", "ts between '2026-01-03' and '2026-01-02'"})
    void aReversedBetweenHoldsForNoRow(final String condition) {
        assertThat(rows("select x from t where " + condition)).isEmpty();
        assertThat(rows("select x from read_csv('rows.csv', 'x long, d double, ts timestamp') where " + condition))
                .isEmpty();
    }

    /// Files in the order of their timestamp are given the bounds a condition puts on it, both or the one there is; the
    /// condition stays above. Files without a timestamp are given none.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            0 | >= | < | terms [$0 >= 1000, $0 < 2000, $1 = 'a']
            0 | >= | != | terms [$0 >= 1000, $0 != 2000, $1 = 'a']
            0 | != | < | terms [$0 < 2000, $0 != 1000, $1 = 'a']
            -1 | >= | < | terms [$0 >= 1000, $0 < 2000, $1 = 'a']
            """)
    void aTimeBoundIsATermOfFilesInTimeOrder(
            final int timestamp,
            final String low,
            final String high,
            final String terms
    ) {
        final List<Field> fields = List.of(new Field("ts", CdbType.TIMESTAMP), new Field("s", CdbType.VARCHAR));
        final Bound ts = new Bound.Column(0, CdbType.TIMESTAMP);
        final Bound predicate = Bound.and(List.of(
                new Bound.Call(low, List.of(ts, new Bound.Constant(1_000L, CdbType.TIMESTAMP)), CdbType.BOOLEAN),
                new Bound.Call(high, List.of(ts, new Bound.Constant(2_000L, CdbType.TIMESTAMP)), CdbType.BOOLEAN),
                new Bound.Call("=", List.of(new Bound.Column(1, CdbType.VARCHAR),
                        new Bound.Constant("a", CdbType.VARCHAR)), CdbType.BOOLEAN)));
        final Plan planned = Pushdown.filter(Planner.of(_ -> null, 0L, true),
                new Plan.FileScan("read_parquet", List.of(), timestamp, List.of(), fields), predicate, timestamp);
        assertThat(PlanText.of(planned)).isEqualTo("Filter " + PlanText.of(predicate)
                + "\n  FileScan read_parquet[] " + terms + '\n');
    }

    private static List<String> rows(final String sql) {
        final CdbResult result = db.run(sql);
        final List<String> rows = new ArrayList<>();
        for (int i = 0; i < result.rowCount(); i++) {
            rows.add((result.isNull(i, 0) ? "null" : result.getLong(i, 0)) + " "
                    + (result.isNull(i, 1) ? "null" : result.getText(i, 1)));
        }
        return rows;
    }
}

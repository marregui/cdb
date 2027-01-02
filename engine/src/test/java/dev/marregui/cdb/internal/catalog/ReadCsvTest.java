package dev.marregui.cdb.internal.catalog;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// `read_csv` reads what RFC 4180 allows, converts the listed columns as `CAST` does, and says where a file is wrong.
class ReadCsvTest {

    private static final int MANY = 10_000;

    @TempDir
    private Path dir;
    private Path files;
    private Cdb cdb;

    /// Opens a store with an empty files folder beside it.
    @BeforeEach
    void open() throws IOException {
        files = Files.createDirectory(dir.resolve("files"));
        cdb = Cdb.open(dir.resolve("root"), new CdbOptions(0L, 0L, files));
    }

    /// Closes the store.
    @AfterEach
    void close() {
        cdb.close();
    }

    /// Commas, line breaks and doubled quotes inside quotes are text; both line ends, a byte order mark and a last
    /// line without an end read the same.
    @ParameterizedTest
    @CsvSource({"false,false,false", "true,false,false", "false,true,true", "true,true,true"})
    void quotedFieldsAndLineEndsReadAsTheRfcSays(final boolean mark, final boolean crLf, final boolean lastEnd)
            throws IOException {
        final String end = crLf ? "\r\n" : "\n";
        write("a.csv", (mark ? "\ufeff" : "") + String.join(end, "id,\"the, text\",n",
                "1,\"a, b\",x", "2,\"say \"\"hi\"\"\",y", "3,\"two" + end + "lines\",", "4,caf\u00e9 \ud83d\ude00,\"\"")
                + (lastEnd ? end : ""));
        final CdbResult result = cdb.run("SELECT * FROM read_csv('a.csv')");
        assertThat(result.columnName(0)).isEqualTo("id");
        assertThat(result.columnName(1)).isEqualTo("the, text");
        assertThat(FileFixture.rows(result)).containsExactly("1|a, b|x", "2|say \"hi\"|y", "3|two" + end + "lines|null",
                "4|caf\u00e9 \ud83d\ude00|");
        assertThat(result.type(0)).isEqualTo(CdbType.VARCHAR);
        assertThat(result.isNull(2, 2)).isTrue();
        assertThat(result.isNull(3, 2)).isFalse();
    }

    /// Listed columns have the listed types, whatever the order and case of the list; the rest stay VARCHAR.
    @Test
    void listedColumnsHaveTheirTypes() throws IOException {
        write("t.csv", """
                ts,Price,qty,ok,doc,sym,ns,"odd ""name, x",rest
                2026-06-01T00:00:01Z,1.25,7,true,"{""a"": 1}",BTC,2026-06-01T00:00:01.000000001Z,9,007
                ,,,,,,,,
                """);
        final CdbResult result = cdb.run("SELECT * FROM read_csv('t.csv', 'qty LONG, price double, ts TIMESTAMP,"
                + " ok BOOLEAN, doc JSON, sym SYMBOL, ns TIMESTAMP_NS, \"odd \"\"name, x\" LONG')");
        assertThat(FileFixture.rows(result)).containsExactly(
                "1780272001000000|1.25|7|true|{\"a\": 1}|BTC|1780272001000000001|9|007",
                "null|null|null|null|null|null|null|null|null");
        assertThat(result.type(2)).isEqualTo(CdbType.LONG);
        assertThat(result.type(5)).isEqualTo(CdbType.SYMBOL);
        assertThat(result.type(8)).isEqualTo(CdbType.VARCHAR);
    }

    /// A missing BOOLEAN between true and false is NULL, which no comparison finds and `IS NOT TRUE` does.
    @Test
    void aMissingBooleanIsNull() throws IOException {
        write("b.csv", "id,ok\n1,true\n2,\n3,false\n4,\n");
        final String from = " FROM read_csv('b.csv', 'id LONG, ok BOOLEAN')";
        assertThat(FileFixture.rows(cdb.run("SELECT *" + from))).containsExactly("1|true", "2|null", "3|false",
                "4|null");
        assertThat(FileFixture.rows(cdb.run("SELECT id" + from + " WHERE ok IS NULL"))).containsExactly("2", "4");
        assertThat(FileFixture.rows(cdb.run("SELECT id" + from + " WHERE ok = false"))).containsExactly("3");
        assertThat(FileFixture.rows(cdb.run("SELECT id" + from + " WHERE ok != true"))).containsExactly("3");
        assertThat(FileFixture.rows(cdb.run("SELECT id" + from + " WHERE ok IS NOT TRUE")))
                .containsExactly("2", "3", "4");
        assertThat(FileFixture.rows(cdb.run("SELECT count(ok)" + from))).containsExactly("2");
    }

    /// Listed values convert exactly as CAST converts the same text.
    @Test
    void aValueConvertsAsCastConvertsIt() throws IOException {
        final List<String> texts = List.of("0", "-5", "9223372036854775807", "1.5", "1e3", "NaN", "2026-01-02",
                "2026-01-02T03:04:05.123456Z", "x1",
                "4F5A0B1C-2D3E-4F60-9a7b-8c9d0e1f2a3b", "4f5a0b1c2d3e4f609a7b8c9d0e1f2a3b");
        for (final String type : List.of("LONG", "DOUBLE", "TIMESTAMP", "TIMESTAMP_NS", "UUID")) {
            for (final String text : texts) {
                write("one.csv", "v\n" + text + '\n');
                final String read = "SELECT v FROM read_csv('one.csv', 'v " + type + "')";
                final String cast = cast(text, type);
                if (cast == null) {
                    assertThatThrownBy(() -> cdb.run(read)).as("%s as %s", text, type)
                            .isInstanceOf(CdbException.class).hasMessageContaining("cannot convert CSV value");
                } else {
                    assertThat(FileFixture.rows(cdb.run(read))).as("%s as %s", text, type).containsExactly(cast);
                }
            }
        }
    }

    /// A listed array column reads the text form of an array, as `CAST` does; another text ends the statement.
    @Test
    void anArrayColumnReadsTheTextForm() throws IOException {
        write("waves.csv", "d,l\n\"[1.5, null]\",\"[1,2]\"\n[],\n");
        final CdbResult result = cdb.run("SELECT d, l FROM read_csv('waves.csv', 'd DOUBLE[], l LONG[]')");
        assertThat(result.type(0)).isEqualTo(CdbType.DOUBLE_ARRAY);
        assertThat(result.getDoubleArray(0, 0)).containsExactly(1.5, Double.NaN);
        assertThat(result.getLongArray(0, 1)).containsExactly(1L, 2L);
        assertThat(result.getDoubleArray(1, 0)).isEmpty();
        assertThat(result.isNull(1, 1)).isTrue();
        write("bad.csv", "d\n[1;2]\n");
        assertThatThrownBy(() -> cdb.run("SELECT d FROM read_csv('bad.csv', 'd DOUBLE[]')"))
                .isInstanceOf(CdbException.class)
                .hasMessageContaining("[file=bad.csv, line=2, column=d, type=DOUBLE[], value=[1;2]]");
    }

    /// A value that does not convert ends the statement with its file, line and column; the line counts the line
    /// breaks inside quotes.
    @Test
    void aValueThatDoesNotConvertNamesItsPlace() throws IOException {
        write("bad.csv", "s,n\n\"two\nlines\",1\nx,2\ny,twelve\n");
        assertThatThrownBy(() -> cdb.run("SELECT sum(n) FROM read_csv('bad.csv', 'n LONG')"))
                .isInstanceOf(CdbException.class)
                .hasMessageContaining("[file=bad.csv, line=5, column=n, type=LONG, value=twelve]");
        assertThat(cdb.run("SELECT max(s) FROM read_csv('bad.csv', 'n LONG')").getText(0, 0)).isEqualTo("y");
    }

    /// What is no CSV record is refused with the file and the line it starts on.
    @ParameterizedTest
    @ValueSource(strings = {
            "a,b\n1,2\n3\n", "a,b\n1,2\n3,4,5\n", "a,b\n1,2\n\n", "a,b\n1,2\n3,\"4\"x\n", "a,b\n1,2\n3,4\"\n",
            "a,b\n1,2\n3,\"4\n", "a,b\n1,2\n3,4\r5,6\n",
    })
    void aMalformedRecordNamesItsLine(final String text) throws IOException {
        write("m.csv", text);
        assertThatThrownBy(() -> cdb.run("SELECT * FROM read_csv('m.csv')")).isInstanceOf(CdbException.class)
                .hasMessageContaining("cannot read CSV record").hasMessageContaining("file=m.csv, line=3");
    }

    /// A header is required, its names are not blank and differ whatever their case.
    @ParameterizedTest
    @ValueSource(strings = {"", "a,,c\n1,2,3\n", "a,A\n1,2\n"})
    void aFileWithoutAUsableHeaderIsRefused(final String text) throws IOException {
        write("h.csv", text);
        assertThatThrownBy(() -> cdb.run("SELECT count() FROM read_csv('h.csv')")).isInstanceOf(CdbException.class)
                .hasMessageContaining("file=h.csv");
    }

    /// A record as long as the bound reads; one byte more is refused, so an open quote cannot fill the heap.
    @Test
    void aRecordOverTheBoundIsRefused() throws IOException {
        final String field = "x".repeat(CsvRecords.MAX_RECORD_BYTES - 1);
        write("long.csv", "a\n" + field + '\n');
        assertThat(cdb.run("SELECT length(a) FROM read_csv('long.csv')").getLong(0, 0)).isEqualTo(field.length());
        write("long.csv", "a\n" + field + "x\n");
        assertThatThrownBy(() -> cdb.run("SELECT length(a) FROM read_csv('long.csv')"))
                .isInstanceOf(CdbException.class).hasMessageContaining("line=2, limitBytes=1048576");
    }

    /// Bytes that are no UTF-8, or no JSON in a JSON column, do not convert.
    @Test
    void textThatIsNotUtf8OrNotJsonIsRefused() throws IOException {
        Files.write(files.resolve("l.csv"), "a\ncaf\u00e9\n".getBytes(StandardCharsets.ISO_8859_1));
        write("j.csv", "a\n{\n");
        for (final String call : List.of("read_csv('l.csv')", "read_csv('j.csv', 'a JSON')")) {
            assertThatThrownBy(() -> cdb.run("SELECT * FROM " + call)).as(call).isInstanceOf(CdbException.class)
                    .hasMessageContaining("line=2, column=a");
        }
    }

    /// Several files are one table read by column name in name order; another column is refused by file and name.
    @Test
    void severalFilesAreOneTable() throws IOException {
        write("d2.csv", "n,s\n2,b\n");
        write("d1.csv", "s,n\na,1\n");
        write(".d0.csv", "other\n0\n");
        final String all = "SELECT * FROM read_csv('d*.csv', 'n LONG')";
        assertThat(FileFixture.rows(cdb.run(all))).containsExactly("a|1", "b|2");
        assertThat(cdb.run("SELECT count() FROM read_csv('*.csv')").getLong(0, 0)).isEqualTo(2L);
        write("d3.csv", "n,t\n3,c\n");
        assertThatThrownBy(() -> cdb.run(all)).isInstanceOf(CdbException.class)
                .hasMessageContaining("file=d3.csv, column=s, type=none");
    }

    /// A list that names no column of the file, repeats one or cannot be read is refused.
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
            "x LONG; column=x", "n; cannot read column list", "n LONG, n DOUBLE; two types", "n LONG,; column list",
            "n ENUM; ENUM",
    })
    void aWrongColumnListIsRefused(final String list, final String reason) throws IOException {
        write("n.csv", "n\n1\n");
        assertThatThrownBy(() -> cdb.run("SELECT * FROM read_csv('n.csv', '" + list + "')"))
                .isInstanceOf(CdbException.class).hasMessageContaining(reason);
    }

    /// A BINARY column reads the text form of its values; a text in another form is refused by its line.
    @Test
    void binaryReadsItsTextForm() throws IOException {
        write("b.csv", "n,b\n1,\\xdeAD\n2,\\x\n3,\n");
        final CdbResult rows = cdb.run("SELECT b FROM read_csv('b.csv', 'n LONG, b BINARY') ORDER BY n");
        assertThat(rows.getBinary(0, 0)).containsExactly(0xde, 0xad);
        assertThat(rows.getBinary(1, 0)).isEmpty();
        assertThat(rows.getBinary(2, 0)).isNull();
        write("c.csv", "b\ndead\n");
        assertThatThrownBy(() -> cdb.run("SELECT * FROM read_csv('c.csv', 'b BINARY')"))
                .isInstanceOf(CdbException.class).hasMessageContaining("line=2, column=b, type=BINARY, value=dead");
    }

    /// More rows than a page holds come back once each and in order, and filters, joins and INSERT see them all.
    @Test
    void manyRowsReadInOrder() throws IOException {
        final StringBuilder text = new StringBuilder("n,ts\n");
        for (int i = 0; i < MANY; i++) {
            text.append(i).append(',').append(Instant.ofEpochSecond(1_780_272_000L + i)).append('\n');
        }
        write("many.csv", text.toString());
        final String from = " FROM read_csv('many.csv', 'n LONG, ts TIMESTAMP')";
        final CdbResult all = cdb.run("SELECT n" + from);
        assertThat(all.rowCount()).isEqualTo(MANY);
        for (int i = 0; i < MANY; i++) {
            assertThat(all.getLong(i, 0)).isEqualTo(i);
        }
        assertThat(cdb.run("SELECT count()" + from + " WHERE n >= 9000").getLong(0, 0)).isEqualTo(1_000L);
        assertThat(cdb.run("SELECT count() FROM (SELECT ts, n" + from + " ORDER BY ts) SAMPLE BY 1d").getLong(0, 0))
                .isEqualTo(MANY);
        cdb.run("CREATE TABLE t (n LONG, ts TIMESTAMP) TIMESTAMP(ts) PARTITION BY DAY");
        assertThat(cdb.run("INSERT INTO t SELECT n, ts" + from).updateCount()).isEqualTo(MANY);
        assertThat(cdb.explain("SELECT n" + from + " WHERE n >= 9000")).contains("read_csv[many.csv]");
    }

    /// A file may have more columns than most, each still found by its name.
    @Test
    void aWideFileHasAllItsColumns() throws IOException {
        final StringBuilder names = new StringBuilder("c0");
        final StringBuilder values = new StringBuilder("0");
        for (int i = 1; i < 40; i++) {
            names.append(",c").append(i);
            values.append(',').append(i * i);
        }
        write("wide.csv", names + "\n" + values + "\n");

        assertThat(FileFixture.rows(cdb.run("SELECT c39, c16, c0 FROM read_csv('wide.csv', 'c39 LONG')")))
                .containsExactly("1521|256|0");
    }

    /// The message for a value that does not convert shows its first 64 characters, and bytes that are no UTF-8 as
    /// replacement characters.
    @Test
    void aValueThatDoesNotConvertIsShownShort() throws IOException {
        write("long.csv", "v\n" + "9".repeat(65) + '\n');
        assertThatThrownBy(() -> cdb.run("SELECT v FROM read_csv('long.csv', 'v LONG')"))
                .isInstanceOf(CdbException.class).hasMessage("cannot convert CSV value [file=long.csv, line=2,"
                        + " column=v, type=LONG, value=" + "9".repeat(64) + "...]");

        Files.write(files.resolve("bytes.csv"), new byte[] {'v', '\n', '1', (byte) 0xFF, '\n'});
        assertThatThrownBy(() -> cdb.run("SELECT v FROM read_csv('bytes.csv', 'v LONG')"))
                .isInstanceOf(CdbException.class).hasMessage("cannot convert CSV value [file=bytes.csv, line=2,"
                        + " column=v, type=LONG, value=1\ufffd]");
    }

    /// A carriage return that ends the file ends its last line, as one before a line feed does.
    @Test
    void aCarriageReturnEndsTheFile() throws IOException {
        write("end.csv", "n\r\n1\r\n2\r");

        assertThat(FileFixture.rows(cdb.run("SELECT n FROM read_csv('end.csv', 'n LONG')"))).containsExactly("1", "2");
    }

    /// Only the three bytes of the mark are skipped: a file shorter than it is read whole, and one that starts with
    /// part of it has no readable name there. A blank name is refused too.
    @Test
    void aHeaderIsReadFromTheFirstByteAfterTheMark() throws IOException {
        write("short.csv", "a");
        assertThat(cdb.run("SELECT * FROM read_csv('short.csv')").columnName(0)).isEqualTo("a");

        for (final byte[] start : new byte[][] {{(byte) 0xEF, 'a', 'b'}, {(byte) 0xEF, (byte) 0xBB, 'b'},
                {' ', ' ', ' '}}) {
            Files.write(files.resolve("name.csv"), start);
            assertThatThrownBy(() -> cdb.run("SELECT * FROM read_csv('name.csv')")).isInstanceOf(CdbException.class)
                    .hasMessage("cannot read CSV column without a readable name [file=name.csv, column=1]");
        }
    }

    // what CAST gives, null where it refuses the text or gives NULL for one that is no number and not NaN
    private String cast(final String text, final String type) {
        try {
            final CdbResult cast = cdb.run("SELECT CAST('" + text + "' AS " + type + ')');
            return cast.isNull(0, 0) && !("NaN".equals(text) && "DOUBLE".equals(type)) ? null
                    : FileFixture.rows(cast).getFirst();
        } catch (final CdbException _) {
            return null;
        }
    }

    private void write(final String name, final String text) throws IOException {
        Files.writeString(files.resolve(name), text);
    }
}

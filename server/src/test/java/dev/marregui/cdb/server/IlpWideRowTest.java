package dev.marregui.cdb.server;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.file.Path;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.server.wire.Limits;

import static org.assertj.core.api.Assertions.assertThat;

/// Rows of more fields than the parser's first arrays hold, over HTTP in a body of several regions, where a row is
/// kept apart until its line is whole: the field that makes those arrays grow keeps its value, whatever its type, and
/// a body refused later writes none of the rows before the refusal.
class IlpWideRowTest {

    private static final long FIRST_MICROS = 1_780_307_200_000_000L;

    /// Each type of field as the 17th and as the 33rd of its row: the row is written, with that field's value, and so
    /// are the rows before and after it.
    @ParameterizedTest
    @EnumSource
    void theFieldThatGrowsTheRowKeepsItsValue(final Kind kind, @TempDir final Path root) throws Exception {
        final InetSocketAddress loopback = new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0);
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, loopback);
             final Http http = new Http()) {
            for (final int field : new int[] {17, 33}) {
                final String table = "wide_" + field;
                final String body = "before_" + field + " v=7i " + FIRST_MICROS + '\n' + row(table, kind, field)
                        + filler("after_" + field);
                assertThat(body.length()).as("more than one region").isGreaterThan(Limits.BODY_CHUNK_BYTES);

                final HttpResponse<String> answer = http.post(server.port(), "/write?precision=u", body);

                assertThat(answer.statusCode()).as("field %d, tables written %s: %s", field, cdb.tables(),
                        answer.body()).isEqualTo(204);
                assertThat(cdb.run("SELECT v FROM before_" + field).getLong(0, 0)).isEqualTo(7L);
                assertThat(cdb.run("SELECT count() FROM after_" + field).getLong(0, 0)).isEqualTo(2L);
                final CdbResult wide = cdb.run("SELECT last, f1, f" + (field - 1) + " FROM " + table);
                assertThat(wide.rowCount()).isEqualTo(1);
                assertThat(wide.type(0)).isEqualTo(kind.type);
                assertThat(kind.read(wide)).as("field %d", field).isEqualTo(kind.expected);
                assertThat(wide.getText(0, 1)).isEqualTo("a1");
                assertThat(wide.getText(0, 2)).isEqualTo("a" + (field - 1));
            }
        }
    }

    /// A body whose last line is malformed is refused with that line, and none of its rows is written: not the wide
    /// one, which its own region parsed whole, nor the one before it.
    @ParameterizedTest
    @ValueSource(ints = {17, 33})
    void aLaterRefusalWritesNoRow(final int field, @TempDir final Path root) throws Exception {
        final InetSocketAddress loopback = new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0);
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, loopback);
             final Http http = new Http()) {
            final String body = "before v=7i " + FIRST_MICROS + '\n' + row("wide", Kind.LONG, field)
                    + filler("after") + "broken v=\n";

            final HttpResponse<String> answer = http.post(server.port(), "/write?precision=u", body);

            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(400);
            assertThat(answer.body()).contains("missing field value", "\"line\":5");
            assertThat(cdb.tables()).isEmpty();
        }
    }

    // a line of `table` whose field number `field` is `last`, of `kind`; the ones before it are symbols, which a line
    // names before its other fields
    private static String row(final String table, final Kind kind, final int field) {
        final StringBuilder line = new StringBuilder(table);
        for (int f = 1; f < field; f++) {
            line.append(",f").append(f).append("=a").append(f);
        }
        // a line has at least one field that is no symbol, here the one after
        line.append(kind == Kind.SYMBOL ? ",last=" + kind.text + " more=1i" : " last=" + kind.text);
        return line.append(' ').append(FIRST_MICROS).append('\n').toString();
    }

    // two rows, the first as long as a region
    private static String filler(final String table) {
        return table + " s=\"" + "x".repeat(Limits.BODY_CHUNK_BYTES) + "\" " + FIRST_MICROS + '\n'
                + table + " s=\"y\" " + (FIRST_MICROS + 1L) + '\n';
    }

    /// The types a line can write, each with a value as the line spells it and as the table answers it.
    private enum Kind {

        SYMBOL(CdbType.SYMBOL, "north", "north"),
        VARCHAR(CdbType.VARCHAR, "\"a b\"", "a b"),
        LONG(CdbType.LONG, "-42i", -42L),
        DOUBLE(CdbType.DOUBLE, "2.5", 2.5),
        BOOLEAN(CdbType.BOOLEAN, "true", true),
        TIMESTAMP(CdbType.TIMESTAMP, "1780307200000001t", 1_780_307_200_000_001L),
        TIMESTAMP_NS(CdbType.TIMESTAMP_NS, "1780307200000000001n", 1_780_307_200_000_000_001L),
        DOUBLE_ARRAY(CdbType.DOUBLE_ARRAY, "[1.5,-2.5]", new double[] {1.5, -2.5}),
        LONG_ARRAY(CdbType.LONG_ARRAY, "[7i,-8i]", new long[] {7L, -8L});

        private final CdbType type;
        private final String text;
        private final Object expected;

        Kind(final CdbType type, final String text, final Object expected) {
            this.type = type;
            this.text = text;
            this.expected = expected;
        }

        // the first column of the first row
        private Object read(final CdbResult result) {
            return switch (this) {
                case SYMBOL, VARCHAR -> result.getText(0, 0);
                case LONG, TIMESTAMP, TIMESTAMP_NS -> result.getLong(0, 0);
                case DOUBLE -> result.getDouble(0, 0);
                case BOOLEAN -> result.getBoolean(0, 0);
                case DOUBLE_ARRAY -> result.getDoubleArray(0, 0);
                case LONG_ARRAY -> result.getLongArray(0, 0);
            };
        }
    }
}

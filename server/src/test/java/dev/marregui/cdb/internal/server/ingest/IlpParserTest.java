package dev.marregui.cdb.internal.server.ingest;

import java.util.List;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.server.RecordingAppender;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/// Line protocol into a recording appender: every field type, every escape, each precision, and malformed lines
/// refused with their line and offset.
class IlpParserTest {

    private static final long NOW_MICROS = 1_763_117_385_000_000L;

    /// One row with a tag and a field of every type, its timestamp in nanoseconds by default.
    @Test
    void parsesEveryFieldType() {
        final RecordingAppender sink = new RecordingAppender();

        final int rows = IlpParser.parse("m,host=a i=-42i,d=1.5,e=-1e3,n=NaN,b=t,s=\"x y\",ts=5t 1000000000", sink,
                Precision.of(null), NOW_MICROS);

        assertThat(rows).isEqualTo(1);
        assertThat(sink.pending).containsExactly("table(m)", "symbol(host=a)", "long(i=-42)", "double(d=1.5)",
                "double(e=-1000.0)", "double(n=NaN)", "boolean(b=true)", "string(s=x y)", "timestamp(ts=5)",
                "at(1000000)");
    }

    /// The field suffixes are independent of the row timestamp precision.
    @Test
    void parsesNanosecondFields() {
        final RecordingAppender sink = new RecordingAppender();
        IlpParser.parse("m a=-17n,b=17t 2", sink, Precision.SECONDS, NOW_MICROS);
        assertThat(sink.pending).containsExactly("table(m)", "timestampNanos(a=-17)", "timestamp(b=17)", "at(2000000)");
    }

    /// Each spelling of a boolean QuestDB takes.
    @Test
    void parsesEveryBooleanSpelling() {
        for (final String word : List.of("t", "T", "true", "True", "TRUE")) {
            final RecordingAppender sink = new RecordingAppender();
            IlpParser.parse("m b=" + word + " 1", sink, Precision.MICROS, NOW_MICROS);
            assertThat(sink.pending).as(word).containsExactly("table(m)", "boolean(b=true)", "at(1)");
        }
        for (final String word : List.of("f", "F", "false", "False", "FALSE")) {
            final RecordingAppender sink = new RecordingAppender();
            IlpParser.parse("m b=" + word + " 1", sink, Precision.MICROS, NOW_MICROS);
            assertThat(sink.pending).as(word).containsExactly("table(m)", "boolean(b=false)", "at(1)");
        }
    }

    /// A backslash takes a space, a comma or an equals sign literally in names and tags, and a quote or a backslash
    /// in a quoted string.
    @Test
    void unescapesNamesTagsAndStrings() {
        final RecordingAppender sink = new RecordingAppender();

        IlpParser.parse("my\\ table,ta\\,g\\=1=v\\ a\\,b f\\=x=\"q\\\"u\\\\o\" 1", sink, Precision.MICROS,
                NOW_MICROS);

        assertThat(sink.pending).containsExactly("table(my table)", "symbol(ta,g=1=v a,b)", "string(f=x=q\"u\\o)",
                "at(1)");
    }

    /// A quoted string holds a line break, raw or escaped, without ending the row.
    @Test
    void quotedStringHoldsLineBreaks() {
        final RecordingAppender sink = new RecordingAppender();

        final int rows = IlpParser.parse("m s=\"a\\\nb\",r=\"c\nd\" 1\nm f=1i 2", sink, Precision.MICROS,
                NOW_MICROS);

        assertThat(rows).isEqualTo(2);
        assertThat(sink.pending).containsExactly("table(m)", "string(s=a\nb)", "string(r=c\nd)", "at(1)",
                "table(m)", "long(f=1)", "at(2)");
    }

    /// The row timestamp in each precision, nanoseconds rounding down, also before the epoch.
    @Test
    void convertsEachPrecisionToMicros() {
        assertThat(atOf("1500", Precision.of("n"))).isEqualTo(1L);
        assertThat(atOf("-1", Precision.of("n"))).isEqualTo(-1L);
        assertThat(atOf("1500", Precision.of("u"))).isEqualTo(1_500L);
        assertThat(atOf("2", Precision.of("ms"))).isEqualTo(2_000L);
        assertThat(atOf("3", Precision.of("s"))).isEqualTo(3_000_000L);
        assertThat(atOf("7000", Precision.of(null))).isEqualTo(7L);
    }

    /// The range-checked conversions agree with `Math.multiplyExact` at either edge of each factor's range: the
    /// product where it fits, NULL where it would throw.
    @Test
    void rangeCheckedConversionsMatchExactMultiplication() {
        final long[] factors = {1_000L, 1_000_000L, 1_000_000_000L};
        final Precision[] nanos = {Precision.MICROS, Precision.MILLIS, Precision.SECONDS};
        final Precision[] micros = {Precision.MILLIS, Precision.SECONDS};
        for (int f = 0; f < factors.length; f++) {
            for (final long value : edges(factors[f])) {
                assertThat(nanos[f].toNanosOrNull(value)).as(nanos[f] + " " + value)
                        .isEqualTo(exactOrNull(value, factors[f]));
                if (f < micros.length) {
                    assertThat(micros[f].toMicrosOrNull(value)).as(micros[f] + " " + value)
                            .isEqualTo(exactOrNull(value, factors[f]));
                }
            }
        }
        assertThat(Precision.NANOS.toNanosOrNull(Long.MAX_VALUE)).isEqualTo(Long.MAX_VALUE);
        assertThat(Precision.NANOS.toMicrosOrNull(-1L)).isEqualTo(-1L);
        assertThat(Precision.MICROS.toMicrosOrNull(Long.MAX_VALUE)).isEqualTo(Long.MAX_VALUE);
    }

    /// A precision QuestDB does not name is refused.
    @Test
    void refusesAnUnknownPrecision() {
        assertThatThrownBy(() -> Precision.of("us")).isInstanceOf(IllegalArgumentException.class);
    }

    /// A row without a timestamp takes the request's time.
    @Test
    void rowWithoutTimestampTakesNow() {
        final RecordingAppender sink = new RecordingAppender();

        IlpParser.parse("m f=1i", sink, Precision.NANOS, NOW_MICROS);

        assertThat(sink.pending).containsExactly("table(m)", "long(f=1)", "at(" + NOW_MICROS + ')');
    }

    /// CRLF ends a line as LF does; blank lines are skipped and counted.
    @Test
    void skipsBlankLinesAndTakesCrLf() {
        final RecordingAppender sink = new RecordingAppender();

        final int rows = IlpParser.parse("a f=1i 1\r\n\r\nb f=2i 2\n\n", sink, Precision.MICROS, NOW_MICROS);

        assertThat(rows).isEqualTo(2);
        assertThat(sink.pending).containsExactly("table(a)", "long(f=1)", "at(1)", "table(b)", "long(f=2)", "at(2)");
        assertThat(refusal("a f=1i 1\r\n\r\nb f=x 2").line()).isEqualTo(3);
    }

    /// A field value that is no number, on the second line.
    @Test
    void refusesABadFieldValueWithItsLineAndOffset() {
        final IlpException e = refusal("t f=1i 1\nt f=abc 2");

        assertThat(e.line()).isEqualTo(2);
        assertThat(e.offset()).isEqualTo(4);
    }

    /// A tag without its equals sign.
    @Test
    void refusesATagWithoutEquals() {
        final IlpException e = refusal("t,tag f=1i");

        assertThat(e.line()).isEqualTo(1);
        assertThat(e.offset()).isEqualTo(5);
    }

    /// A string that never closes, at its opening quote.
    @Test
    void refusesAnUnclosedString() {
        final IlpException e = refusal("t f=1i 1\nt f=\"open");

        assertThat(e.line()).isEqualTo(2);
        assertThat(e.offset()).isEqualTo(4);
    }

    /// An array of numbers is a `DOUBLE[]`, of numbers with an `i` a `LONG[]`; one with no number in it is its text,
    /// which a column of either type takes.
    @Test
    void parsesArrays() {
        final RecordingAppender sink = new RecordingAppender();

        IlpParser.parse("m d=[1.5,null,-2e3,1e999],l=[1i,null,-9223372036854775807i],b=t 1", sink, Precision.MICROS,
                NOW_MICROS);

        assertThat(sink.pending).containsExactly("table(m)", "doubleArray(d=[1.5, NaN, -2000.0, Infinity])",
                "longArray(l=[1, " + Long.MIN_VALUE + ", -9223372036854775807])", "boolean(b=true)", "at(1)");
    }

    /// The NULLs before an array's first number are NULLs of the type that number gives it.
    @Test
    void parsesNullsBeforeTheFirstNumberOfAnArray() {
        final RecordingAppender sink = new RecordingAppender();

        IlpParser.parse("m d=[null,null,1.5],l=[null,null,1i] 1", sink, Precision.MICROS, NOW_MICROS);

        assertThat(sink.pending).containsExactly("table(m)", "doubleArray(d=[NaN, NaN, 1.5])",
                "longArray(l=[" + Long.MIN_VALUE + ", " + Long.MIN_VALUE + ", 1])", "at(1)");
    }

    /// Each malformed array, by its message and at the element that breaks it, or at its bracket when it never closes.
    @Test
    void refusesEachMalformedArrayAtItsOffset() {
        assertRefusal("t f=[1.5,2i]", "refuse array of both integer and float elements [field=f, index=1]", 9);
        assertRefusal("t f=[2i,null,1.5]", "refuse array of both integer and float elements [field=f, index=2]", 13);
        assertRefusal("t f=[1.5, 2]", "refuse space in array", 9);
        assertRefusal("t f=[1.5,x]", "could not parse array element [field=f, index=1]", 9);
        assertRefusal("t f=[1.5,1xi]", "could not parse integer array element [field=f, index=1]", 9);
        assertRefusal("t f=[1.5,]", "missing array element [field=f, index=1]", 9);
        assertRefusal("t f=[,1]", "missing array element [field=f, index=0]", 5);
        assertRefusal("t f=[[1]]", "refuse array of more than one dimension [field=f, index=0]", 5);
        assertRefusal("t f=[1.5", "unclosed array", 4);
        assertRefusal("t f==\u0010", "refuse binary field value, write its text such as 1.5 or [1.5,2.5]", 4);
        assertThat(offsetOf("t f=[1]x 1")).as("after array").isEqualTo(7);
    }

    /// Every other malformed shape, each at the character that breaks it.
    @Test
    void refusesEachMalformedShapeAtItsOffset() {
        assertThat(offsetOf("t f=1i 12x")).as("timestamp").isEqualTo(7);
        assertThat(offsetOf("t")).as("no fields").isEqualTo(1);
        assertThat(offsetOf(",a=b f=1i")).as("no table").isEqualTo(0);
        assertThat(offsetOf("t,a= f=1i")).as("empty tag value").isEqualTo(4);
        assertThat(offsetOf("t f=1.5i")).as("integer").isEqualTo(4);
        assertThat(offsetOf("t f=1.5t")).as("timestamp field").isEqualTo(4);
        assertThat(offsetOf("t f=1i 1 x")).as("after timestamp").isEqualTo(8);
        assertThat(offsetOf("t s=\"a\"x 1")).as("after field").isEqualTo(7);
        assertThat(offsetOf("t f=1i,")).as("no field name").isEqualTo(7);
        assertThat(offsetOf("t f=")).as("no field value").isEqualTo(4);
        assertThat(offsetOf("t f")).as("no equals").isEqualTo(3);
        assertThat(offsetOf("t,a=b\\")).as("unfinished escape").isEqualTo(5);
        assertThat(offsetOf("t f=1d")).as("java-only double").isEqualTo(4);
        assertThat(offsetOf("t f=0x1p3")).as("hex double").isEqualTo(4);
        assertThat(offsetOf("t f=tRuE")).as("mixed-case boolean").isEqualTo(4);
    }

    /// A timestamp whose conversion to micros overflows.
    @Test
    void refusesATimestampOutOfRange() {
        final IlpException e = catchThrowableOfType(IlpException.class,
                () -> IlpParser.parse("t f=1i 9223372036854775807", new RecordingAppender(), Precision.SECONDS,
                        NOW_MICROS));

        assertThat(e.offset()).isEqualTo(7);
    }

    /// A row the sink refuses stops the parse at its line, with the sink's exception as the cause and the rows
    /// before it already in the sink.
    @Test
    void sinkRefusalCarriesItsLine() {
        final RecordingAppender sink = new RecordingAppender(2);

        final IlpException e = catchThrowableOfType(IlpException.class,
                () -> IlpParser.parse("a f=1i 1\nb f=2i 2\nc f=3i 3", sink, Precision.MICROS, NOW_MICROS));

        assertThat(e.line()).isEqualTo(2);
        assertThat(e.offset()).isEqualTo(-1);
        assertThat(e.getCause()).isInstanceOf(CdbException.class);
        assertThat(sink.pending).startsWith("table(a)", "long(f=1)", "at(1)");
    }

    private static long atOf(final String timestamp, final Precision precision) {
        final RecordingAppender sink = new RecordingAppender();
        IlpParser.parse("m f=1i " + timestamp, sink, precision, NOW_MICROS);
        return Long.parseLong(sink.pending.getLast().substring(3, sink.pending.getLast().length() - 1));
    }

    private static IlpException refusal(final String body) {
        return catchThrowableOfType(IlpException.class,
                () -> IlpParser.parse(body, new RecordingAppender(), Precision.MICROS, NOW_MICROS));
    }

    private static void assertRefusal(final String line, final String message, final int offset) {
        assertThat(offsetOf(line)).as(line).isEqualTo(offset);
        assertThat(refusal(line)).hasMessageStartingWith(message);
    }

    private static int offsetOf(final String line) {
        final IlpException e = refusal(line);
        assertThat(e).as(line).isNotNull();
        assertThat(e.line()).as(line).isEqualTo(1);
        return e.offset();
    }

    // the last values on either side of the range Math.multiplyExact accepts for factor, and the long extremes
    private static long[] edges(final long factor) {
        final long top = Long.MAX_VALUE / factor;
        final long bottom = Long.MIN_VALUE / factor;
        return new long[] {top, top + 1, bottom, bottom - 1, 0L, Long.MAX_VALUE, Long.MIN_VALUE};
    }

    private static long exactOrNull(final long value, final long factor) {
        try {
            return Math.multiplyExact(value, factor);
        } catch (final ArithmeticException _) {
            return Long.MIN_VALUE;
        }
    }
}

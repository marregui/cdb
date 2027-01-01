package dev.marregui.cdb;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What an appender that knows only microseconds and the older types does with the others.
class CdbAppenderTest {

    /// Nanoseconds round down, before 1970 too, and NULL stays NULL.
    @Test
    void nanosecondsRoundDownToMicroseconds() {
        try (final Recorder appender = new Recorder()) {
            appender.timestampNanosColumn("n", 1_999L).timestampNanosColumn("n", -1L)
                    .timestampNanosColumn("n", Long.MIN_VALUE).atNanos(2_001L);

            assertThat(appender.calls).containsExactly("n=1", "n=-1", "n=" + Long.MIN_VALUE, "at 2");
        }
    }

    /// A UUID is set as its text, and a NULL one is not set.
    @Test
    void aUuidIsItsText() {
        final String text = "4f5a0b1c-2d3e-4f60-9a7b-8c9d0e1f2a3b";
        try (final Recorder appender = new Recorder()) {
            appender.uuidColumn("u", UUID.fromString(text)).uuidColumn("u", null);

            assertThat(appender.calls).containsExactly("u=" + text);
        }
    }

    /// Arrays and BINARY have no form in the older types: refused, naming the column.
    @Test
    void arraysAndBinaryAreRefused() {
        try (final Recorder appender = new Recorder()) {
            assertThatThrownBy(() -> appender.doubleArrayColumn("d", new double[0])).isInstanceOf(CdbException.class)
                    .hasMessage("refuse DOUBLE[] column, unsupported by this appender [column=d]");
            assertThatThrownBy(() -> appender.longArrayColumn("l", new long[0])).isInstanceOf(CdbException.class)
                    .hasMessage("refuse LONG[] column, unsupported by this appender [column=l]");
            assertThatThrownBy(() -> appender.binaryColumn("b", new byte[0])).isInstanceOf(CdbException.class)
                    .hasMessage("refuse BINARY column, unsupported by this appender [column=b]");
            assertThat(appender.calls).isEmpty();
        }
    }

    /// Implements only what an appender has to, and writes down each value it is given.
    private static final class Recorder implements CdbAppender {

        private final List<String> calls = new ArrayList<>();

        @Override
        public void at(final long micros) {
            calls.add("at " + micros);
        }

        @Override
        public boolean awaitDurable(final long timeoutMillis) {
            return true;
        }

        @Override
        public CdbAppender booleanColumn(final String column, final boolean value) {
            return set(column, value);
        }

        @Override
        public void close() {
            // holds nothing
        }

        @Override
        public void discard() {
            calls.clear();
        }

        @Override
        public CdbAppender doubleColumn(final String column, final double value) {
            return set(column, value);
        }

        @Override
        public void flush() {
            // writes nowhere
        }

        @Override
        public CdbAppender longColumn(final String column, final long value) {
            return set(column, value);
        }

        @Override
        public CdbAppender stringColumn(final String column, final String value) {
            return set(column, value);
        }

        @Override
        public CdbAppender symbol(final String column, final String value) {
            return set(column, value);
        }

        @Override
        public CdbAppender table(final String table) {
            return this;
        }

        @Override
        public CdbAppender timestampColumn(final String column, final long micros) {
            return set(column, micros);
        }

        private CdbAppender set(final String column, final Object value) {
            calls.add(column + '=' + value);
            return this;
        }
    }
}

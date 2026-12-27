package dev.marregui.cdb;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What a result refuses instead of answering wrong: a read of a column as another type, and more rows than it counts.
class CdbResultTypeTest {

    private static final Set<CdbType> LONGS = Set.of(CdbType.LONG, CdbType.TIMESTAMP, CdbType.TIMESTAMP_NS);
    private static final Set<CdbType> TEXTS = Set.of(CdbType.SYMBOL, CdbType.VARCHAR, CdbType.JSON);

    /// Every accessor over a column of every type: one of its own types is read, any other refused by the column's name
    /// and type, never answered with what lies in the column nor failed on a field of the engine.
    @Test
    void eachAccessorReadsItsOwnTypesAlone(@TempDir final Path root) {
        final Map<CdbType, String> values = new EnumMap<>(CdbType.class);
        values.put(CdbType.BOOLEAN, "x > 1");
        values.put(CdbType.LONG, "x");
        values.put(CdbType.DOUBLE, "x::DOUBLE");
        values.put(CdbType.TIMESTAMP, "x::TIMESTAMP");
        values.put(CdbType.SYMBOL, "'a'::SYMBOL");
        values.put(CdbType.VARCHAR, "'a'::VARCHAR");
        values.put(CdbType.JSON, "'[1]'::JSON");
        values.put(CdbType.TIMESTAMP_NS, "x::TIMESTAMP::TIMESTAMP_NS");
        values.put(CdbType.UUID, "rnd_uuid4()");
        values.put(CdbType.DOUBLE_ARRAY, "ARRAY[1.5, 2.5]");
        values.put(CdbType.LONG_ARRAY, "ARRAY[1, 2]");
        values.put(CdbType.BINARY, "'\\x01'::BINARY");
        assertThat(values).containsOnlyKeys(CdbType.values());
        try (final Cdb cdb = Cdb.open(root)) {
            for (final Map.Entry<CdbType, String> value : values.entrySet()) {
                final CdbType type = value.getKey();
                final CdbResult result = cdb.run("SELECT " + value.getValue() + " AS v FROM long_sequence(2)");
                assertThat(result.type(0)).isEqualTo(type);
                for (final Map.Entry<Read, Set<CdbType>> read : reads().entrySet()) {
                    if (read.getValue().contains(type)) {
                        assertThatCode(() -> read.getKey().read(result)).as("%s", type).doesNotThrowAnyException();
                    } else {
                        assertThatThrownBy(() -> read.getKey().read(result)).as("%s", type)
                                .isInstanceOf(CdbException.class)
                                .hasMessageContaining("[column=v, type=" + type + ", accessor=");
                    }
                }
            }
        }
    }

    /// A drain of one row more than an int counts is refused; one of as many as it counts is kept. The pages have no
    /// columns, so two million of them take little.
    @Test
    void aResultOverTheRowCountIsRefused() {
        final int whole = Integer.MAX_VALUE / Page.CAPACITY;
        final int rest = Integer.MAX_VALUE % Page.CAPACITY;

        assertThat(CdbResult.drain(new Empty(whole, rest), 0L, 0, null).rowCount()).isEqualTo(Integer.MAX_VALUE);
        assertThatThrownBy(() -> CdbResult.drain(new Empty(whole, rest + 1), 0L, 0, null))
                .isInstanceOf(CdbException.class)
                .hasMessageContaining("refuse result over capacity");
    }

    private static Map<Read, Set<CdbType>> reads() {
        final Map<Read, Set<CdbType>> reads = new LinkedHashMap<>();
        reads.put(r -> r.getLong(1, 0), LONGS);
        reads.put(r -> r.getDouble(1, 0), Set.of(CdbType.DOUBLE));
        reads.put(r -> r.getBoolean(1, 0), Set.of(CdbType.BOOLEAN));
        reads.put(r -> r.getUuid(1, 0), Set.of(CdbType.UUID));
        reads.put(r -> r.getUuidHigh(1, 0), Set.of(CdbType.UUID));
        reads.put(r -> r.getUuidLow(1, 0), Set.of(CdbType.UUID));
        reads.put(r -> r.getBinary(1, 0), Set.of(CdbType.BINARY));
        reads.put(r -> r.getDoubleArray(1, 0), Set.of(CdbType.DOUBLE_ARRAY));
        reads.put(r -> r.getLongArray(1, 0), Set.of(CdbType.LONG_ARRAY));
        reads.put(r -> r.getText(1, 0), TEXTS);
        reads.put(r -> r.writeText(1, 0, new ByteArrayOutputStream()), TEXTS);
        return reads;
    }

    /// One accessor, called on the second row.
    @FunctionalInterface
    private interface Read {

        void read(CdbResult result) throws IOException;
    }

    /// Pages without columns: `whole` full ones, then one of `rest` rows.
    private static final class Empty implements Cursor {

        private final int rest;
        private int whole;
        private boolean ended;

        private Empty(final int whole, final int rest) {
            this.whole = whole;
            this.rest = rest;
        }

        @Override
        public List<Field> fields() {
            return List.of();
        }

        @Override
        public Page next() {
            if (whole > 0) {
                whole--;
                return new Page(new Vector[0], Page.CAPACITY);
            }
            if (ended) {
                return null;
            }
            ended = true;
            return new Page(new Vector[0], rest);
        }

        @Override
        public void close() {
        }
    }
}

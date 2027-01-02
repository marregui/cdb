package dev.marregui.cdb.internal.store.partition;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.Consumer;
import java.util.function.IntUnaryOperator;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.Compare;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/// The compressed file of one column: each kind of values takes the form it should and comes back bit for bit, in
/// bulk, one by one and as plain files again, and a damaged file is refused rather than read. Seed in the output;
/// replay with `-Dcdb.store.seed=<seed>`.
class PackedColumnTest {

    // two whole blocks and part of a third
    private static final int ROWS = 2 * ZoneMap.BLOCK_ROWS + 1_000;
    private static final int NULLS = PackedColumn.NULLS;

    @TempDir
    private Path dir;
    private Random random;

    @BeforeEach
    void seed(final TestInfo test) {
        final long seed = Long.getLong("cdb.store.seed", System.nanoTime());
        System.out.println(test.getDisplayName() + " seed=" + seed);
        random = new Random(seed);
    }

    static Stream<Arguments> longs() {
        return Stream.of(
                arguments("one value", PackedColumn.SAME, longs((r, i) -> 42L)),
                arguments("all NULL", PackedColumn.SAME | NULLS, longs((r, i) -> Long.MIN_VALUE)),
                arguments("small", PackedColumn.BYTE, longs((r, i) -> i % 256 - 7L)),
                arguments("small with NULL", PackedColumn.BYTE | NULLS,
                        longs((r, i) -> i % 5 == 0 ? Long.MIN_VALUE : i % 255)),
                arguments("one past a byte with NULL", PackedColumn.SHORT | NULLS,
                        longs((r, i) -> i % 257 == 256 ? Long.MIN_VALUE : i % 257)),
                arguments("steps of a second", PackedColumn.SHORT, longs((r, i) -> 1_800_000_000_000_000L
                        + 1_000_000L * i)),
                arguments("two bytes full", PackedColumn.SHORT, longs((r, i) -> i % 2 == 0 ? 0L : 65_535L - i % 3)),
                arguments("four bytes", PackedColumn.INT, longs((r, i) -> i % 2 == 0 ? r.nextInt() : 1L)),
                arguments("four bytes full", PackedColumn.INT, longs((r, i) -> i % 2 == 0 ? 0L : 0xFFFF_FFFFL - i % 5)),
                arguments("four bytes with NULL", PackedColumn.INT | NULLS, longs((r, i) -> switch (i % 3) {
                    case 0 -> Long.MIN_VALUE;
                    case 1 -> 0L;
                    default -> 0xFFFF_FFF0L - i % 5;
                })),
                arguments("any beside small", -1, longs((r, i) -> i < ZoneMap.BLOCK_ROWS ? r.nextLong() | 1L : i % 9)),
                arguments("one past four bytes", PackedColumn.PLAIN,
                        longs((r, i) -> i % 2 == 0 ? 0L : 0x1_0000_0000L - i % 5)),
                arguments("any", PackedColumn.PLAIN, longs((r, i) -> r.nextLong() | 1L)),
                arguments("extremes", PackedColumn.PLAIN | NULLS, longs((r, i) -> switch (i % 4) {
                    case 0 -> Long.MIN_VALUE;
                    case 1 -> Long.MIN_VALUE + 1L;
                    case 2 -> Long.MAX_VALUE;
                    default -> i;
                })),
                arguments("the largest with NULL", PackedColumn.PLAIN | NULLS, longs((r, i) -> switch (i % 3) {
                    case 0 -> Long.MIN_VALUE;
                    case 1 -> Long.MAX_VALUE;
                    default -> i % 2;
                })),
                arguments("NULL beside the smallest", PackedColumn.BYTE | NULLS, longs((r, i) -> i % 2 == 0
                        ? Long.MIN_VALUE : Long.MIN_VALUE + 1L + i % 3)),
                arguments("a step under the smallest", PackedColumn.PLAIN | NULLS, longs((r, i) -> i % 2 == 0
                        ? Long.MIN_VALUE : Long.MIN_VALUE + 1L + i % 3 * 2L)));
    }

    static Stream<Arguments> doubles() {
        final double otherNaN = Double.longBitsToDouble(0x7FF8_0000_0000_0001L);
        return Stream.of(
                arguments("one value", PackedColumn.SAME, doubles((r, i) -> 0.1)),
                arguments("all NULL", PackedColumn.SAME | NULLS, doubles((r, i) -> Double.NaN)),
                arguments("tenths", PackedColumn.BYTE, doubles((r, i) -> (i % 200 - 100) / 10.0)),
                arguments("hundredths with NULL", PackedColumn.SHORT | NULLS,
                        doubles((r, i) -> i % 7 == 0 ? Double.NaN : r.nextInt(60_000) / 100.0)),
                arguments("ten places", PackedColumn.INT, doubles((r, i) -> r.nextInt(1 << 30) / 1e10)),
                arguments("floats", PackedColumn.FLOAT, doubles((r, i) -> r.nextFloat())),
                arguments("any beside tenths", -1,
                        doubles((r, i) -> i < ZoneMap.BLOCK_ROWS ? r.nextGaussian() : i % 9 / 10.0)),
                arguments("minus zero", PackedColumn.FLOAT, doubles((r, i) -> i % 2 == 0 ? -0.0 : 0.0)),
                arguments("infinities", PackedColumn.FLOAT | NULLS, doubles((r, i) -> switch (i % 3) {
                    case 0 -> Double.NaN;
                    case 1 -> Double.POSITIVE_INFINITY;
                    default -> Double.NEGATIVE_INFINITY;
                })),
                arguments("any", PackedColumn.PLAIN, doubles((r, i) -> r.nextGaussian())),
                arguments("any with NULL", PackedColumn.PLAIN | NULLS,
                        doubles((r, i) -> i % 3 == 0 ? Double.NaN : r.nextGaussian())),
                arguments("another NaN", PackedColumn.PLAIN | NULLS,
                        doubles((r, i) -> i % 3 == 0 ? otherNaN : i / 10.0)),
                arguments("extremes", PackedColumn.PLAIN, doubles((r, i) -> i % 2 == 0 ? Double.MIN_VALUE
                        : -Double.MAX_VALUE)),
                arguments("whole numbers too large for the tenths beside them", PackedColumn.PLAIN,
                        doubles((r, i) -> i % ZoneMap.BLOCK_ROWS == 0 ? 0x1p51 + 1.0 : i % 9 / 10.0)),
                arguments("whole numbers past 2^52", PackedColumn.PLAIN,
                        doubles((r, i) -> 0x1p53 + 2.0 * r.nextInt(1 << 30) + 2.0)));
    }

    static Stream<Arguments> keys() {
        return Stream.of(
                arguments("one value", PackedColumn.SAME, 1, 0),
                arguments("a few with NULL", PackedColumn.BYTE, 9, 4),
                arguments("a byte full", PackedColumn.BYTE, 256, 0),
                arguments("one past a byte", PackedColumn.SHORT, 257, 0),
                arguments("thousands with NULL", PackedColumn.SHORT, 9_000, 9));
    }

    /// A LONG column's blocks take the narrowest form that holds their values, and every value comes back.
    @ParameterizedTest(name = "{0}")
    @MethodSource("longs")
    void longsComeBack(final String name, final int form, final Longs values) throws IOException {
        final long[] expected = new long[ROWS];
        final ByteBuffer file = buffer(ROWS * Long.BYTES);
        for (int i = 0; i < ROWS; i++) {
            expected[i] = values.at(random, i);
            file.putLong(expected[i]);
        }
        final TableDef def = def(CdbType.LONG);
        try (final Pair pair = pair(def, file, symbols(), form)) {
            final long[] read = new long[ROWS];
            pair.packed.longs(0, 0L, ROWS, read);
            assertThat(read).containsExactly(expected);
            final int[] some = some();
            final long[] gathered = new long[some.length];
            pair.packed.longsAt(0, 0L, some, some.length, gathered);
            for (int i = 0; i < some.length; i++) {
                assertThat(gathered[i]).as("row %d", some[i]).isEqualTo(expected[some[i]]);
            }
            for (final int row : some) {
                for (final boolean nulls : new boolean[] {true, false}) {
                    sameRefine(pair, (v, from, n, sel, count, op) -> v.refineLong(0, from, n, sel, count, op,
                            expected[row] - row % 2, nulls));
                }
            }
        }
    }

    /// A DOUBLE column's blocks take the narrowest form that gives back every bit, else the values themselves.
    @ParameterizedTest(name = "{0}")
    @MethodSource("doubles")
    void doublesComeBack(final String name, final int form, final Doubles values) throws IOException {
        final double[] expected = new double[ROWS];
        final ByteBuffer file = buffer(ROWS * Double.BYTES);
        for (int i = 0; i < ROWS; i++) {
            expected[i] = values.at(random, i);
            file.putLong(Double.doubleToRawLongBits(expected[i]));
        }
        final TableDef def = def(CdbType.DOUBLE);
        try (final Pair pair = pair(def, file, symbols(), form)) {
            final double[] read = new double[ROWS];
            pair.packed.doubles(0, 0L, ROWS, read);
            final int[] some = some();
            final double[] gathered = new double[some.length];
            pair.packed.doublesAt(0, 0L, some, some.length, gathered);
            for (int i = 0; i < ROWS; i++) {
                assertThat(Double.doubleToRawLongBits(read[i])).as("row %d", i)
                        .isEqualTo(Double.doubleToRawLongBits(expected[i]));
            }
            for (int i = 0; i < some.length; i++) {
                assertThat(Double.doubleToRawLongBits(gathered[i])).as("row %d", some[i])
                        .isEqualTo(Double.doubleToRawLongBits(expected[some[i]]));
            }
            for (final int row : some) {
                for (final boolean nulls : new boolean[] {true, false}) {
                    sameRefine(pair, (v, from, n, sel, count, op) -> v.refineDouble(0, from, n, sel, count, op,
                            row % 2 == 0 ? expected[row] : Math.nextUp(expected[row]), nulls));
                }
            }
        }
    }

    /// A SYMBOL column's blocks hold keys in one or two bytes counted from the smallest, NULL among them.
    @ParameterizedTest(name = "{0}")
    @MethodSource("keys")
    void keysComeBack(final String name, final int form, final int distinct, final int nullEvery) throws IOException {
        try (final Pair pair = keyPair(distinct, i -> nullEvery > 0 && i % nullEvery == 0 ? -1 : i % distinct, form)) {
            final String[] read = new String[ROWS];
            pair.packed.texts(0, 0L, ROWS, read);
            for (int i = 0; i < ROWS; i++) {
                assertThat(read[i]).as("row %d", i)
                        .isEqualTo(nullEvery > 0 && i % nullEvery == 0 ? null : "s" + i % distinct);
            }
            assertThat(pair.packed.mayHoldNull(0)).isEqualTo(nullEvery > 0);
            for (final String constant : new String[] {"s0", "s1", "s" + (distinct - 1), "absent", null}) {
                sameRefine(pair, (v, from, n, sel, count, op) -> v.refineText(0, from, n, sel, count, op, constant));
            }
        }
    }

    /// Keys further apart than two bytes reach are kept as they are, in a block between two that pack.
    @Test
    void keysFarApartStayWhole() throws IOException {
        final IntUnaryOperator keys = i -> i >> ZoneMap.BLOCK_SHIFT == 1 ? (i % 2) * 70_000 : i % 3;
        try (final Pair pair = keyPair(70_001, keys, PackedColumn.BYTE)) {
            assertThat(forms(pair.dir.resolve("c.z"))).containsExactly(PackedColumn.BYTE, PackedColumn.PLAIN,
                    PackedColumn.BYTE);
            final String[] read = new String[ROWS];
            pair.packed.texts(0, 0L, ROWS, read);
            for (int i = 0; i < ROWS; i++) {
                assertThat(read[i]).isEqualTo("s" + keys.applyAsInt(i));
            }
            for (final String constant : new String[] {"s0", "s2", "s70000", "s500"}) {
                sameRefine(pair, (v, from, n, sel, count, op) -> v.refineText(0, from, n, sel, count, op, constant));
            }
        }
    }

    /// A vector filled from a packed column equals the one filled from the plain file, whatever its first index, in
    /// bulk and by row number.
    @ParameterizedTest
    @ValueSource(strings = {"LONG", "TIMESTAMP_NS", "DOUBLE", "SYMBOL"})
    void vectorsEqualThePlainOnes(final String typeName) throws IOException {
        final CdbType type = CdbType.valueOf(typeName);
        final ByteBuffer file = buffer(ROWS * (type == CdbType.SYMBOL ? Integer.BYTES : Long.BYTES));
        final List<SymbolTable> symbols = type == CdbType.SYMBOL ? dictionary(5) : symbols();
        for (int i = 0; i < ROWS; i++) {
            switch (type) {
                case SYMBOL -> file.putInt(random.nextInt(6) - 1);
                case DOUBLE -> file.putLong(Double.doubleToRawLongBits(random.nextInt(5) == 0 ? Double.NaN : i / 4.0));
                default -> file.putLong(random.nextInt(5) == 0 ? Long.MIN_VALUE : i);
            }
        }
        try (final Pair pair = pair(def(type), file, symbols, -1)) {
            final int n = 3_000;
            final long[] rows = new long[n];
            for (int i = 0; i < n; i++) {
                rows[i] = random.nextInt(ROWS);
            }
            final Vector packed = Vector.of(type, 2 * n + 10);
            final Vector plain = Vector.of(type, 2 * n + 10);
            for (final long from : new long[] {0L, ZoneMap.BLOCK_ROWS - 100L, ROWS - n}) {
                pair.packed.read(0, from, n, packed, 10);
                pair.plain.read(0, from, n, plain, 10);
                pair.packed.fetch(0, rows, 0, n, packed, n + 10);
                pair.plain.fetch(0, rows, 0, n, plain, n + 10);
                for (int i = 10; i < 2 * n + 10; i++) {
                    assertThat(text(packed, i)).as("from=%d index=%d", from, i).isEqualTo(text(plain, i));
                }
            }
        }
    }

    /// Packing leaves a column alone when it would hardly shrink, and a column of a type it has no form for.
    @Test
    void aColumnNotWorthPackingKeepsItsFile() throws IOException {
        final ByteBuffer file = buffer(ROWS * Long.BYTES);
        for (int i = 0; i < ROWS; i++) {
            file.putLong(random.nextLong());
        }
        final Path plainDir = write("plain", file);
        final TableDef def = def(CdbType.LONG);
        final Version plain = Version.open(plainDir, def, ROWS, symbols());
        final Path packedDir = Files.createDirectory(dir.resolve("packed"));
        try {
            ColumnPacker.compress(packedDir, def, plain);
        } finally {
            plain.unmap();
        }
        assertThat(packedDir.resolve("c.d")).hasSameBinaryContentAs(plainDir.resolve("c.d"));
        assertThat(packedDir.resolve("c.z")).doesNotExist();
    }

    /// A packed file cut short, or with a byte of its header or directory changed, is refused when the version opens;
    /// one of another row count too.
    @Test
    void aDamagedFileIsRefused() throws IOException {
        final ByteBuffer file = buffer(ROWS * Long.BYTES);
        for (int i = 0; i < ROWS; i++) {
            file.putLong(i % 1_000);
        }
        final TableDef def = def(CdbType.LONG);
        final Path packed;
        try (final Pair pair = pair(def, file, symbols(), PackedColumn.SHORT)) {
            packed = pair.dir;
        }
        final Path z = packed.resolve("c.z");
        final byte[] sound = Files.readAllBytes(z);
        final int head = PackedColumn.HEADER + 3 * PackedColumn.ENTRY;
        for (int at = 0; at < head; at++) {
            if (at >= PackedColumn.CRC_AT + Integer.BYTES && at < PackedColumn.HEADER) {
                continue; // the word no one reads
            }
            final byte[] damaged = sound.clone();
            damaged[at] ^= (byte) (1 << random.nextInt(8));
            Files.write(z, damaged);
            refused(packed, def, ROWS);
        }
        for (final int size : new int[] {0, 10, head - 1, head, sound.length - 1}) {
            Files.write(z, Arrays.copyOf(sound, size));
            refused(packed, def, ROWS);
        }
        Files.write(z, sound);
        refused(packed, def, ROWS - 1);
        refused(packed, def, ROWS + ZoneMap.BLOCK_ROWS);
    }

    /// A header or a directory that says what no packing writes is refused though its CRC holds: another kind, other
    /// counts of rows, a form its kind has not, a block over the header or past the end.
    @Test
    void aHeaderNoPackingWritesIsRefused() throws IOException {
        final ByteBuffer file = buffer(ROWS * Long.BYTES);
        for (int i = 0; i < ROWS; i++) {
            file.putLong(i % 1_000);
        }
        final TableDef def = def(CdbType.LONG);
        final Path packed;
        try (final Pair pair = pair(def, file, symbols(), PackedColumn.SHORT)) {
            packed = pair.dir;
        }
        final Path z = packed.resolve("c.z");
        final byte[] sound = Files.readAllBytes(z);
        final int entry = PackedColumn.HEADER + 24;
        final long first = ByteBuffer.wrap(sound).order(ByteOrder.LITTLE_ENDIAN).getLong(entry);
        refusedWith(z, sound, b -> b.putInt(8, PackedColumn.kind(CdbType.DOUBLE)), def);
        refusedWith(z, sound, b -> b.putInt(12, ZoneMap.BLOCK_ROWS / 2), def);
        refusedWith(z, sound, b -> b.putLong(16, ROWS - 1L), def);
        refusedWith(z, sound, b -> b.putLong(entry, first & ~0xFFL | PackedColumn.FLOAT), def);
        refusedWith(z, sound, b -> b.putLong(entry, first - (1L << Byte.SIZE)), def);
        refusedWith(z, sound, b -> b.putLong(entry, (long) sound.length << Byte.SIZE | first & 0xFFL), def);
        Files.write(z, sound);
        Version.openPacked(packed, def, ROWS, symbols(), -1, new Mappings()).unmap();
        refused(packed, def(CdbType.DOUBLE), ROWS);
    }

    /// A block of doubles is refused in a form past the last, or with decimal places no packing writes: fewer than
    /// none, or more than the most.
    @Test
    void aBlockOfDoublesNoPackingWritesIsRefused() throws IOException {
        final ByteBuffer file = buffer(ROWS * Double.BYTES);
        for (int i = 0; i < ROWS; i++) {
            file.putDouble(i % 200);
        }
        final TableDef def = def(CdbType.DOUBLE);
        final Path z;
        try (final Pair pair = pair(def, file, symbols(), PackedColumn.BYTE)) {
            z = pair.dir.resolve("c.z");
        }
        final byte[] sound = Files.readAllBytes(z);
        final int places = PackedColumn.HEADER + 8;
        final int form = PackedColumn.HEADER + 24;
        final long first = ByteBuffer.wrap(sound).order(ByteOrder.LITTLE_ENDIAN).getLong(form);
        refusedWith(z, sound, b -> b.putLong(places, -1L), def);
        refusedWith(z, sound, b -> b.putLong(places, PackedColumn.MAX_PLACES + 1L), def);
        refusedWith(z, sound, b -> b.putLong(form, first & ~0xFFL | PackedColumn.FLOAT + 1L), def);
    }

    /// The keys of a packed SYMBOL column are those of the plain one, from within a block to within the next; a block
    /// of keys in a form wider than a key's is refused.
    @Test
    void keysOfAPackedColumnAreThePlainOnes() throws IOException {
        final Path z;
        final int from = ZoneMap.BLOCK_ROWS - 100;
        final int[] packed = new int[300];
        final int[] plain = new int[packed.length];
        try (final Pair pair = keyPair(5, i -> i % 7 == 0 ? -1 : i % 5, PackedColumn.BYTE)) {
            pair.packed.keys(0, from, packed.length, packed);
            pair.plain.keys(0, from, plain.length, plain);
            z = pair.dir.resolve("c.z");
        }
        assertThat(packed).isEqualTo(plain).contains(-1, 0, 4);
        final byte[] sound = Files.readAllBytes(z);
        final int form = PackedColumn.HEADER + 24;
        final long first = ByteBuffer.wrap(sound).order(ByteOrder.LITTLE_ENDIAN).getLong(form);
        refusedWith(z, sound, b -> b.putLong(form, first & ~0xFFL | PackedColumn.INT), def(CdbType.SYMBOL));
    }

    /// A pack asked to stop ends before its next block and says so; one never asked ends whole.
    @Test
    void aPackStopsBetweenBlocks() throws IOException {
        final ByteBuffer file = buffer(ROWS * Long.BYTES);
        final TableDef def = def(CdbType.LONG);
        final Version plain = Version.open(write("plain", file), def, ROWS, symbols());
        try {
            final int[] asked = new int[1];
            assertThat(ColumnPacker.compress(Files.createDirectory(dir.resolve("stopped")), def, plain,
                    () -> ++asked[0] == 2)).isFalse();
            assertThat(asked[0]).isEqualTo(2);
            assertThat(ColumnPacker.compress(Files.createDirectory(dir.resolve("whole")), def, plain, () -> false))
                    .isTrue();
        } finally {
            plain.unmap();
        }
    }

    /// A copy of a packed column's bytes takes whole values, and is refused where it begins or ends within one.
    @Test
    void aCopyOfPartOfAPackedValueIsRefused() throws IOException {
        final ByteBuffer file = buffer(ROWS * Long.BYTES);
        for (int i = 0; i < ROWS; i++) {
            file.putLong(i % 200);
        }
        try (final Pair pair = pair(def(CdbType.LONG), file, symbols(), PackedColumn.BYTE)) {
            final byte[] copied = new byte[2 * Long.BYTES];
            pair.packed.copyData(0, CdbType.LONG, 8L, copied, 0, copied.length);
            assertThat(copied).isEqualTo(Arrays.copyOfRange(file.array(), 8, 24));
            assertThatThrownBy(() -> pair.packed.copyData(0, CdbType.LONG, 4L, copied, 0, 8))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("from=4, bytes=8");
            assertThatThrownBy(() -> pair.packed.copyData(0, CdbType.LONG, 8L, copied, 0, 4))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("from=8, bytes=4");
        }
    }

    /// Only the types with a form have a kind.
    @ParameterizedTest
    @ValueSource(strings = {"BOOLEAN", "UUID", "VARCHAR", "JSON", "DOUBLE_ARRAY", "LONG_ARRAY", "BINARY"})
    void aTypeWithoutAFormIsRefused(final String type) {
        assertThat(PackedColumn.packs(CdbType.valueOf(type))).isFalse();
        assertThatThrownBy(() -> PackedColumn.kind(CdbType.valueOf(type)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("type=" + CdbType.valueOf(type));
    }

    /// A key damaged into one the dictionary never gave is refused by a read, a fetch, a filter and a copy, by its
    /// row.
    @Test
    void aDamagedKeyIsRefused() throws IOException {
        try (final Pair pair = keyPair(5, i -> i % 5, PackedColumn.BYTE)) {
            final Path z = pair.dir.resolve("c.z");
            final byte[] bytes = Files.readAllBytes(z);
            final int row = ZoneMap.BLOCK_ROWS + 77;
            bytes[bytes.length - ROWS + row] = (byte) 200;
            final Path damaged = Files.createDirectory(dir.resolve("damaged"));
            Files.write(damaged.resolve("c.z"), bytes);
            final Version v = Version.openPacked(damaged, def(CdbType.SYMBOL), ROWS, pair.symbols, -1, new Mappings());
            final String named = "row=" + row + ", key=200, keys=5";
            assertThatThrownBy(() -> v.texts(0, 0L, ROWS, new String[ROWS])).hasMessageContaining(named);
            assertThatThrownBy(() -> v.read(0, 4_096L, 100, Vector.of(CdbType.SYMBOL, 100), 0))
                    .hasMessageContaining(named);
            assertThatThrownBy(() -> v.fetch(0, new long[] {row}, 0, 1, Vector.of(CdbType.SYMBOL, 1), 0))
                    .hasMessageContaining(named);
            assertThatThrownBy(() -> v.refineText(0, 0L, 10, new int[10], 10, Compare.EQ, "s1"))
                    .hasMessageContaining(named);
            assertThatThrownBy(() -> v.copyKeys(0, 0L, ROWS, new byte[ROWS * 4], 0)).hasMessageContaining(named);
            v.unmap();
        }
    }

    /// A folder with a packed file read as one of plain files is refused by its missing file: only the table's
    /// transaction file says that a partition is compressed.
    @Test
    void aPackedFileIsNotLookedForUnasked() throws IOException {
        final ByteBuffer file = buffer(ROWS * Long.BYTES);
        for (int i = 0; i < ROWS; i++) {
            file.putLong(i);
        }
        try (final Pair pair = pair(def(CdbType.LONG), file, symbols(), PackedColumn.SHORT)) {
            assertThatThrownBy(() -> Version.open(pair.dir, def(CdbType.LONG), ROWS, symbols()))
                    .isInstanceOf(CdbException.class).hasMessageContaining("missing file");
        }
    }

    /// A key damaged into a NULL, in a block that holds keys whole, is not denied: what stops at the last key of a
    /// column without NULL would miss a sound one.
    @Test
    void aKeyDamagedIntoNullIsNotDenied() throws IOException {
        final IntUnaryOperator keys = i -> i >> ZoneMap.BLOCK_SHIFT == 1 ? (i % 2) * 70_000 : i % 3;
        try (final Pair pair = keyPair(70_001, keys, PackedColumn.BYTE)) {
            assertThat(pair.packed.mayHoldNull(0)).isFalse();
            final byte[] bytes = Files.readAllBytes(pair.dir.resolve("c.z"));
            final int at = (int) (ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                    .getLong(PackedColumn.HEADER + PackedColumn.ENTRY + 24) >>> Byte.SIZE);
            Arrays.fill(bytes, at + 40, at + 44, (byte) 0xFF);
            final Path damaged = Files.createDirectory(dir.resolve("damaged"));
            Files.write(damaged.resolve("c.z"), bytes);
            final Version v = Version.openPacked(damaged, def(CdbType.SYMBOL), ROWS, pair.symbols, -1, new Mappings());
            assertThat(v.mayHoldNull(0)).isTrue();
            v.unmap();
        }
    }

    // sound with one change, its CRC made to hold, is refused
    private static void refusedWith(final Path file, final byte[] sound, final Consumer<ByteBuffer> change,
            final TableDef def) throws IOException {
        final byte[] changed = sound.clone();
        final ByteBuffer head = ByteBuffer.wrap(changed, 0, PackedColumn.HEADER + 3 * PackedColumn.ENTRY)
                .order(ByteOrder.LITTLE_ENDIAN);
        change.accept(head);
        head.putInt(PackedColumn.CRC_AT, PackedColumn.crc(head));
        Files.write(file, changed);
        refused(file.getParent(), def, ROWS);
    }

    private static void refused(final Path folder, final TableDef def, final int rows) {
        assertThatThrownBy(() -> Version.openPacked(folder, def, rows, symbols(), -1, new Mappings()))
                .isInstanceOf(CdbException.class);
    }

    /// The refine keeps the same rows of the packed column as of the plain one, for every comparison, over every row
    /// of a chunk and over some.
    private void sameRefine(final Pair pair, final Refine refine) {
        for (final Compare op : Compare.values()) {
            for (final int from : new int[] {0, ZoneMap.BLOCK_ROWS - 500}) {
                final int n = 5_000;
                final int[] packed = new int[n];
                final int[] plain = new int[n];
                assertThat(Arrays.copyOf(packed, refine.apply(pair.packed, from, n, packed, n, op)))
                        .as("%s from=%d", op, from)
                        .containsExactly(Arrays.copyOf(plain,
                                refine.apply(pair.plain, from, n, plain, n, op)));
                int count = 0;
                for (int i = 0; i < n; i++) {
                    if (random.nextInt(4) == 0) {
                        packed[count] = i;
                        plain[count++] = i;
                    }
                }
                assertThat(Arrays.copyOf(packed, refine.apply(pair.packed, from, n, packed, count, op)))
                        .as("%s survivors from=%d", op, from)
                        .containsExactly(Arrays.copyOf(plain,
                                refine.apply(pair.plain, from, n, plain, count, op)));
            }
        }
    }

    // the column of file, plain and packed, every whole block in form (-1: any), and unpacked again as it was
    private Pair pair(final TableDef def, final ByteBuffer file, final List<SymbolTable> symbols, final int form)
            throws IOException {
        final Path plainDir = write("plain", file);
        final Version plain = Version.open(plainDir, def, ROWS, symbols);
        final Path packedDir = Files.createDirectory(dir.resolve("packed"));
        ColumnPacker.compress(packedDir, def, plain);
        if (form >= 0 && (form & ~NULLS) != PackedColumn.PLAIN) {
            assertThat(forms(packedDir.resolve("c.z"))[0]).as("form").isEqualTo(form);
        } else if (form >= 0) {
            // blocks of whole values alone are not worth a packed file
            assertThat(packedDir.resolve("c.z")).doesNotExist();
        }
        final Version packed = Version.openPacked(packedDir, def, ROWS, symbols, -1, new Mappings());
        final Path backDir = Files.createDirectory(dir.resolve("back"));
        ColumnPacker.decompress(backDir, def, packed);
        assertThat(backDir.resolve("c.d")).hasSameBinaryContentAs(plainDir.resolve("c.d"));
        assertThat(packed.plainBytes()).isEqualTo(plain.mappedBytes());
        return new Pair(packedDir, plain, packed, symbols);
    }

    private Pair keyPair(final int distinct, final IntUnaryOperator keys, final int form) throws IOException {
        final ByteBuffer file = buffer(ROWS * Integer.BYTES);
        for (int i = 0; i < ROWS; i++) {
            file.putInt(keys.applyAsInt(i));
        }
        return pair(def(CdbType.SYMBOL), file, dictionary(distinct), form);
    }

    private Path write(final String folder, final ByteBuffer file) throws IOException {
        final Path target = Files.createDirectory(dir.resolve(folder));
        Files.write(target.resolve("c.d"), file.array());
        return target;
    }

    private static int[] forms(final Path file) throws IOException {
        final ByteBuffer in = ByteBuffer.wrap(Files.readAllBytes(file)).order(ByteOrder.LITTLE_ENDIAN);
        final int[] forms = new int[PackedColumn.blocks(in.getLong(16))];
        for (int b = 0; b < forms.length; b++) {
            forms[b] = (int) (in.getLong(PackedColumn.HEADER + b * PackedColumn.ENTRY + 24) & 0xFF);
        }
        return forms;
    }

    private List<SymbolTable> dictionary(final int values) {
        final SymbolTable table = SymbolTable.open(dir.resolve("c.sym"));
        for (int i = 0; i < values; i++) {
            table.intern("s" + i);
        }
        return List.of(table);
    }

    // of a table without a SYMBOL column
    private static List<SymbolTable> symbols() {
        final List<SymbolTable> none = new ArrayList<>();
        none.add(null);
        return none;
    }

    private static TableDef def(final CdbType type) {
        return new TableDef("t", List.of(new ColumnDef("c", type)), -1, PartitionBy.NONE, List.of(), 0L);
    }

    // a few rows, ascending, the first and the last among them
    private int[] some() {
        final int[] rows = random.ints(10, 1, ROWS - 1).distinct().sorted().toArray();
        final int[] some = new int[rows.length + 2];
        System.arraycopy(rows, 0, some, 1, rows.length);
        some[some.length - 1] = ROWS - 1;
        return some;
    }

    private static String text(final Vector v, final int i) {
        return switch (v.type) {
            case SYMBOL -> v.textAt(i) + '/' + v.symbolKey(i);
            case DOUBLE -> Long.toHexString(Double.doubleToRawLongBits(v.getDouble(i)));
            default -> Long.toString(v.getLong(i));
        };
    }

    private static ByteBuffer buffer(final int bytes) {
        return ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static Longs longs(final Longs values) {
        return values;
    }

    private static Doubles doubles(final Doubles values) {
        return values;
    }

    /// The LONG of a row.
    @FunctionalInterface
    interface Longs {

        long at(Random random, int row);
    }

    /// The DOUBLE of a row.
    @FunctionalInterface
    interface Doubles {

        double at(Random random, int row);
    }

    /// One pre-filter with its constant.
    @FunctionalInterface
    private interface Refine {

        int apply(Version version, long from, int n, int[] sel, int count, Compare op);
    }

    /// One column plain and packed.
    private record Pair(Path dir, Version plain, Version packed, List<SymbolTable> symbols) implements AutoCloseable {

        @Override
        public void close() {
            plain.unmap();
            packed.unmap();
        }
    }
}

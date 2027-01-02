package dev.marregui.cdb.internal.store.partition;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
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

/// Each read [Version] overrides gives what the interface's default body gives over the same version, read through an
/// adapter that overrides nothing: random data with NULLs, NaN, -0.0, empty and multi-byte text, across block
/// boundaries and partial last blocks. Seed in the output; replay with `-Dcdb.store.seed=<seed>`, or for the tests
/// tagged `refine`, `-Dcdb.refine.seed=<seed>`.
class VersionKernelsTest {

    private static final int TS = 0;
    private static final int L = 1;
    private static final int D = 2;
    private static final int B = 3;
    private static final int S = 4;
    private static final int V = 5;
    private static final int LATE_L = 6;
    private static final int LATE_D = 7;
    private static final int LATE_B = 8;
    private static final int LATE_S = 9;
    private static final int LATE_V = 10;
    /// A late BOOLEAN that keeps false for a missing value.
    private static final int LATE_OLD = 11;
    /// A column past the version's definition, added after the version was opened.
    private static final int BEYOND = 12;
    private static final int[] ROWS = {0, 1, 4_095, 4_096, 4_097, 9_000};
    private static final String[] WORDS = {"ok", "warning", "error", "", "ñandú", "日本語", "😀 emoji", "€"};
    /// The tag of the refine kernels' tests, whose seed replays through its own property.
    private static final String REFINE = "refine";
    /// A row in the middle of the second block: a constant taken there splits the null-free first and third blocks to
    /// either side of it, ruled out or in whole, and leaves the second one to compare row by row.
    private static final int MID_BLOCK_1 = ZoneMap.BLOCK_ROWS + ZoneMap.BLOCK_ROWS / 2;
    private static final TableDef DEF = new TableDef("t", List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("l", CdbType.LONG),
            new ColumnDef("d", CdbType.DOUBLE),
            new ColumnDef("b", CdbType.BOOLEAN),
            new ColumnDef("s", CdbType.SYMBOL),
            new ColumnDef("v", CdbType.VARCHAR),
            new ColumnDef("late_l", CdbType.LONG),
            new ColumnDef("late_d", CdbType.DOUBLE),
            new ColumnDef("late_b", CdbType.BOOLEAN),
            new ColumnDef("late_s", CdbType.SYMBOL),
            new ColumnDef("late_v", CdbType.VARCHAR),
            new ColumnDef("late_old", CdbType.BOOLEAN).asNullAsFalse()), TS, PartitionBy.DAY, List.of(), 0L);

    @TempDir
    private Path dir;
    Random random;

    /// A fresh generator per test, from the replay seed or a new one, printed.
    @BeforeEach
    void seed(final TestInfo test) {
        final String property = test.getTags().contains(REFINE) ? "cdb.refine.seed" : "cdb.store.seed";
        final long seed = Long.getLong(property, System.nanoTime());
        System.out.println(test.getDisplayName() + " seed=" + seed);
        random = new Random(seed);
    }

    /// `longs`, `doubles` and `booleans`, one bulk copy each, equal the values the default reads give row by row.
    @Test
    void fixedWidthReadsEqualTheDefault() throws IOException {
        for (final int rows : ROWS) {
            try (final Fixture f = fixture(rows, 0, false)) {
                for (final long[] w : windows(rows)) {
                    final int n = (int) w[1];
                    for (final int c : new int[] {TS, L, LATE_L, BEYOND}) {
                        final long[] actual = new long[n];
                        f.version.longs(c, w[0], n, actual);
                        assertThat(actual).containsExactly(f.expectedLongs(c, w[0], n));
                    }
                    for (final int c : new int[] {D, LATE_D, BEYOND}) {
                        final double[] actual = new double[n];
                        f.version.doubles(c, w[0], n, actual);
                        assertThat(bits(actual)).containsExactly(bits(f.expectedDoubles(c, w[0], n)));
                    }
                    for (final int c : new int[] {B, LATE_B, LATE_OLD, BEYOND}) {
                        final byte[] actual = new byte[n];
                        f.version.booleans(c, w[0], n, actual);
                        assertThat(actual).containsExactly(f.expectedBooleans(c, w[0], n));
                    }
                }
            }
        }
    }

    /// `texts` of a SYMBOL and a VARCHAR column, NULLs, empty and multi-byte values among them, equal the expected.
    @Test
    void textReadsEqualTheExpectedValues() throws IOException {
        for (final int rows : ROWS) {
            try (final Fixture f = fixture(rows, 0, false)) {
                for (final long[] w : windows(rows)) {
                    final int n = (int) w[1];
                    for (final int c : new int[] {S, V, LATE_S, LATE_V, BEYOND}) {
                        final String[] actual = new String[n];
                        f.version.texts(c, w[0], n, actual);
                        assertThat(actual).containsExactly(f.expectedTexts(c, w[0], n));
                    }
                }
            }
        }
    }

    /// The binary search over the mapped timestamps finds the row the default's search finds, for present values,
    /// values between and beyond them, and the extremes.
    @Test
    void rowAtOrAfterEqualsTheDefault() throws IOException {
        for (final int rows : ROWS) {
            try (final Fixture f = fixture(rows, 0, false)) {
                for (final long micros : f.longConstants(TS)) {
                    for (final int c : new int[] {TS, LATE_L, BEYOND}) {
                        assertThat(f.version.rowAtOrAfter(c, micros))
                                .as("rows=%d column=%d micros=%d", rows, c, micros)
                                .isEqualTo(f.defaults.rowAtOrAfter(c, micros));
                    }
                }
            }
        }
    }

    /// `refineLong` over every row of a window keeps the rows the default keeps, for every comparison, over zone-mapped
    /// blocks, those with NULLs and those without, and over LONG and TIMESTAMP columns alike; neither reads the offsets
    /// it was handed, which hold no row of the window.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void refineLongOverEveryRowEqualsTheDefault(final boolean nulls) throws IOException {
        for (final int rows : ROWS) {
            try (final Fixture f = fixture(rows, 0, false)) {
                for (final int c : new int[] {TS, L, LATE_L, BEYOND}) {
                    for (final long constant : f.longConstants(c == TS ? TS : L)) {
                        for (final Compare op : Compare.values()) {
                            for (final long[] w : windows(rows)) {
                                final int n = (int) w[1];
                                final int[] actual = unwritten(n);
                                final int[] expected = unwritten(n);
                                final int count = f.version.refineLong(c, w[0], n, actual, n, op, constant, nulls);
                                final int want = f.defaults.refineLong(c, w[0], n, expected, n, op, constant, nulls);
                                assertThat(Arrays.copyOf(actual, count))
                                        .as("rows=%d column=%d %s %d from=%d n=%d", rows, c, op, constant, w[0], n)
                                        .containsExactly(Arrays.copyOf(expected, want));
                            }
                        }
                    }
                }
            }
        }
    }

    /// `refineDouble` over every row of a window keeps the rows the default keeps, `Double.compare` deciding: -0.0
    /// below 0.0, NaN rows kept or dropped, a NaN constant above every value; neither reads the offsets it was handed.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void refineDoubleOverEveryRowEqualsTheDefault(final boolean nulls) throws IOException {
        for (final int rows : ROWS) {
            try (final Fixture f = fixture(rows, 0, false)) {
                for (final int c : new int[] {D, LATE_D, BEYOND}) {
                    for (final double constant : f.doubleConstants()) {
                        for (final Compare op : Compare.values()) {
                            for (final long[] w : windows(rows)) {
                                final int n = (int) w[1];
                                final int[] actual = unwritten(n);
                                final int[] expected = unwritten(n);
                                final int count = f.version.refineDouble(c, w[0], n, actual, n, op, constant, nulls);
                                final int want = f.defaults.refineDouble(c, w[0], n, expected, n, op, constant, nulls);
                                assertThat(Arrays.copyOf(actual, count))
                                        .as("rows=%d column=%d %s %s from=%d n=%d", rows, c, op, constant, w[0], n)
                                        .containsExactly(Arrays.copyOf(expected, want));
                            }
                        }
                    }
                }
            }
        }
    }

    /// `refineText` over every row of a VARCHAR window keeps the rows the default keeps: byte comparison of the
    /// constant's UTF-8, NULLs dropped, a null or absent constant equal to no value; neither reads the offsets it was
    /// handed.
    @Test
    void refineTextOnVarcharOverEveryRowEqualsTheDefault() throws IOException {
        assertRefineTextOverEveryRowEqualsTheDefault(V);
    }

    /// `refineText` over every row of a SYMBOL window keeps the rows the default keeps: the constant's key compared, a
    /// constant absent from the dictionary keeping nothing under EQ and every value under NE; neither reads the
    /// offsets it was handed.
    @Test
    void refineTextOnSymbolOverEveryRowEqualsTheDefault() throws IOException {
        assertRefineTextOverEveryRowEqualsTheDefault(S);
    }

    /// A value that one row holds is found wherever the row lies in a group of keys read at once, and wherever the
    /// chunk starts and ends; a group without the value, and one of NULLs, keeps nothing.
    @Test
    void refineTextFindsASymbolThatOneRowHolds() throws IOException {
        final int rows = 1_024;
        final int[] places = {0, 1, 63, 64, 126, 127, 128, 129, 255, 256, 511, 512, 895, 896, 1_022, 1_023};
        final TableDef def = new TableDef("t", List.of(new ColumnDef("s", CdbType.SYMBOL)), -1, PartitionBy.NONE,
                List.of(), 0L);
        final Path folder = Files.createDirectories(dir.resolve("rare"));
        final SymbolTable symbols = SymbolTable.open(folder.resolve("s.sym"));
        final ByteBuffer keys = buffer(rows * Integer.BYTES);
        for (int r = 0; r < rows; r++) {
            final boolean rare = Arrays.binarySearch(places, r) >= 0;
            keys.putInt(symbols.intern(rare ? "row " + r : r % 3 == 0 ? null : "common"));
        }
        write(folder.resolve("s.d"), keys.array(), 0);
        final Version version = open(folder, def, rows, List.of(symbols));
        try {
            for (final int place : places) {
                for (final int from : new int[] {0, 1, 64, 127, 128}) {
                    for (int n = 0; n <= rows - from; n++) {
                        final int[] sel = unwritten(n);
                        final int kept = version.refineText(0, from, n, sel, n, Compare.EQ, "row " + place);
                        final boolean inside = place >= from && place < from + n;
                        assertThat(kept).as("row %d from=%d n=%d", place, from, n).isEqualTo(inside ? 1 : 0);
                        if (inside) {
                            assertThat(sel[0]).as("row %d from=%d n=%d", place, from, n).isEqualTo(place - from);
                        }
                    }
                }
            }
        } finally {
            version.unmap();
        }
    }

    /// `refineLong`, the override and the default, keeps of a survivor set exactly the offsets the default keeps of
    /// every row of the window that are in the set, for every comparison: constants that make the zone map rule blocks
    /// out (NONE), in (ALL) and neither (SOME), NULL rows, and survivor sets that cross block borders.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @Tag(REFINE)
    void refineLongEqualsTheWholeWindowWithinTheSurvivors(final boolean nulls) throws IOException {
        for (final int rows : ROWS) {
            try (final Fixture f = fixture(rows, 0, false)) {
                for (final int c : new int[] {TS, L, LATE_L, BEYOND}) {
                    final List<Long> constants = f.longConstants(c == TS ? TS : L);
                    if (rows > MID_BLOCK_1) {
                        constants.add(c == TS ? f.data.ts[MID_BLOCK_1] : f.data.l[MID_BLOCK_1]);
                    }
                    for (final long constant : constants) {
                        for (final Compare op : Compare.values()) {
                            assertRefineEqualsTheWholeWindow(f, rows,
                                    (r, from, n, sel, count) -> r.refineLong(c, from, n, sel, count, op, constant,
                                            nulls),
                                    "column=" + c + ' ' + op + ' ' + constant);
                        }
                    }
                }
            }
        }
    }

    /// `refineDouble` keeps of a survivor set exactly what the default keeps of every row of the window there: NaN
    /// rows kept, -0.0 below 0.0, a NaN constant above every value, zone-map blocks ruled out, in and neither.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @Tag(REFINE)
    void refineDoubleEqualsTheWholeWindowWithinTheSurvivors(final boolean nulls) throws IOException {
        for (final int rows : ROWS) {
            try (final Fixture f = fixture(rows, 0, false)) {
                final List<Double> constants = f.doubleConstants();
                if (rows > MID_BLOCK_1) {
                    constants.add(f.data.d[MID_BLOCK_1]);
                }
                for (final int c : new int[] {D, LATE_D, BEYOND}) {
                    for (final double constant : constants) {
                        for (final Compare op : Compare.values()) {
                            assertRefineEqualsTheWholeWindow(f, rows,
                                    (r, from, n, sel, count) -> r.refineDouble(c, from, n, sel, count, op, constant,
                                            nulls),
                                    "column=" + c + ' ' + op + ' ' + constant);
                        }
                    }
                }
            }
        }
    }

    /// `refineText` over SYMBOL and VARCHAR columns keeps of a survivor set exactly what the default keeps of every row
    /// of the window there: no NULL, a null or absent constant equal to no value.
    @Test
    @Tag(REFINE)
    void refineTextEqualsTheWholeWindowWithinTheSurvivors() throws IOException {
        for (final int rows : ROWS) {
            try (final Fixture f = fixture(rows, 0, false)) {
                for (final int c : new int[] {S, V, LATE_S, LATE_V, BEYOND}) {
                    for (final String constant : f.textConstants(c == S || c == LATE_S ? S : V)) {
                        for (final Compare op : Compare.values()) {
                            assertRefineEqualsTheWholeWindow(f, rows,
                                    (r, from, n, sel, count) -> r.refineText(c, from, n, sel, count, op, constant),
                                    "column=" + c + ' ' + op + " '" + constant + '\'');
                        }
                    }
                }
            }
        }
    }

    /// `refineText` keeps the values that are the constant or are not it, and no NULL, of every row and of every second
    /// one; of a column added after the partition it keeps nothing.
    @Test
    @Tag(REFINE)
    void refineTextKeepsTheValuesTheComparisonHoldsForAndNoNull() throws IOException {
        for (final int rows : ROWS) {
            try (final Fixture f = fixture(rows, 0, false)) {
                for (final int c : new int[] {S, V}) {
                    final String[] values = c == S ? f.data.s : f.data.v;
                    for (final String constant : List.of(WORDS[0], WORDS[1], "absent")) {
                        for (final Compare op : List.of(Compare.EQ, Compare.NE)) {
                            for (final int step : new int[] {1, 2}) {
                                final int[] sel = IntStream.range(0, rows).filter(r -> r % step == 0).toArray();
                                final int[] expected = Arrays.stream(sel).filter(r -> values[r] != null
                                        && values[r].equals(constant) == (op == Compare.EQ)).toArray();
                                final int[] offsets = Arrays.copyOf(sel, rows);
                                final int kept = f.version.refineText(c, 0L, rows, offsets, sel.length, op, constant);
                                assertThat(Arrays.copyOf(offsets, kept)).as("rows=%d column=%d %s '%s' step=%d", rows,
                                        c, op, constant, step).containsExactly(expected);
                            }
                        }
                    }
                }
                for (final int c : new int[] {LATE_S, LATE_V, BEYOND}) {
                    assertThat(f.version.refineText(c, 0L, rows, every(rows), rows, Compare.NE, "a")).isZero();
                }
            }
        }
    }

    /// A refine alone consults the zone map: the blocks its survivors meet are built, the others not.
    @Test
    @Tag(REFINE)
    void refineReadsTheZoneMapOfTheBlocksItMeets() throws IOException {
        try (final Fixture f = fixture(9_000, 0, false)) {
            final int[] sel = {1, ZoneMap.BLOCK_ROWS * 2 + 5};
            f.version.refineLong(L, 0L, 9_000, sel, sel.length, Compare.GT, 0L);
            assertThat(f.version.zoneBlocksBuilt(L)).isEqualTo(2);
        }
    }

    private void assertRefineEqualsTheWholeWindow(final Fixture f, final int rows, final Refine refine,
            final String what) {
        for (final long[] w : windows(rows)) {
            final int n = (int) w[1];
            final int[] selected = every(n);
            final int[] kept = Arrays.copyOf(selected, refine.apply(f.defaults, w[0], n, selected, n));
            for (final int[] survivors : survivorSets(w[0], n)) {
                final int[] expected = Arrays.stream(survivors).filter(o -> Arrays.binarySearch(kept, o) >= 0)
                        .toArray();
                for (final PartitionReader reader : new PartitionReader[] {f.version, f.defaults}) {
                    final int[] sel = survivors.clone();
                    final int count = refine.apply(reader, w[0], n, sel, survivors.length);
                    assertThat(Arrays.copyOf(sel, count))
                            .as("rows=%d %s from=%d n=%d survivors=%d %s", rows, what, w[0], n, survivors.length,
                                    reader == f.version ? "override" : "default")
                            .containsExactly(expected);
                }
            }
        }
    }

    /// Ascending survivor sets of a window of `n` rows from `from`: all of them, a random one, dense or sparse, and the
    /// rows next to a block border on either side, so a set crosses each border the window does (the empty windows
    /// give empty sets).
    private List<int[]> survivorSets(final long from, final int n) {
        final List<int[]> sets = new ArrayList<>();
        sets.add(every(n));
        final int oneIn = new int[] {2, 16, 200}[random.nextInt(3)];
        final int[] some = new int[n];
        int kept = 0;
        for (int i = 0; i < n; i++) {
            if (random.nextInt(oneIn) == 0) {
                some[kept++] = i;
            }
        }
        sets.add(Arrays.copyOf(some, kept));
        final int[] borders = new int[n];
        int count = 0;
        for (int i = 0; i < n; i++) {
            final long inBlock = (from + i) & (ZoneMap.BLOCK_ROWS - 1);
            if (inBlock < 2 || inBlock >= ZoneMap.BLOCK_ROWS - 2) {
                borders[count++] = i;
            }
        }
        sets.add(Arrays.copyOf(borders, count));
        return sets;
    }

    /// `longsAt`, `doublesAt` and `booleansAt` gather the selected rows as the default does, one row at a time.
    @Test
    void fixedWidthGathersEqualTheDefault() throws IOException {
        for (final int rows : ROWS) {
            try (final Fixture f = fixture(rows, 0, false)) {
                for (final long[] w : windows(rows)) {
                    final int[] sel = selection((int) w[1]);
                    final int count = sel.length;
                    for (final int c : new int[] {TS, L, LATE_L, BEYOND}) {
                        final long[] actual = new long[count];
                        final long[] expected = new long[count];
                        f.version.longsAt(c, w[0], sel, count, actual);
                        f.defaults.longsAt(c, w[0], sel, count, expected);
                        assertThat(actual).containsExactly(expected);
                    }
                    for (final int c : new int[] {D, LATE_D, BEYOND}) {
                        final double[] actual = new double[count];
                        final double[] expected = new double[count];
                        f.version.doublesAt(c, w[0], sel, count, actual);
                        f.defaults.doublesAt(c, w[0], sel, count, expected);
                        assertThat(bits(actual)).containsExactly(bits(expected));
                    }
                    for (final int c : new int[] {B, LATE_B, LATE_OLD, BEYOND}) {
                        final byte[] actual = new byte[count];
                        final byte[] expected = new byte[count];
                        f.version.booleansAt(c, w[0], sel, count, actual);
                        f.defaults.booleansAt(c, w[0], sel, count, expected);
                        assertThat(actual).containsExactly(expected);
                    }
                }
            }
        }
    }

    /// `textsAt` gathers the selected SYMBOL and VARCHAR rows as the default does.
    @Test
    void textGathersEqualTheDefault() throws IOException {
        for (final int rows : ROWS) {
            try (final Fixture f = fixture(rows, 0, false)) {
                for (final long[] w : windows(rows)) {
                    final int[] sel = selection((int) w[1]);
                    for (final int c : new int[] {S, V, LATE_S, LATE_V, BEYOND}) {
                        final String[] actual = new String[sel.length];
                        final String[] expected = new String[sel.length];
                        f.version.textsAt(c, w[0], sel, sel.length, actual);
                        f.defaults.textsAt(c, w[0], sel, sel.length, expected);
                        assertThat(actual).containsExactly(expected);
                    }
                }
            }
        }
    }

    /// Files longer than the committed rows need, bytes past the end as an append that failed leaves them, open and
    /// read exactly as the same version without those bytes.
    @Test
    void aFileLongerThanItsRowsReadsByTheRowCount() throws IOException {
        for (final int rows : ROWS) {
            try (final Fixture f = fixture(rows, 1 + random.nextInt(4_096), false)) {
                for (final long[] w : windows(rows)) {
                    final int n = (int) w[1];
                    final long[] longs = new long[n];
                    f.version.longs(L, w[0], n, longs);
                    assertThat(longs).containsExactly(f.expectedLongs(L, w[0], n));
                    final String[] texts = new String[n];
                    f.version.texts(V, w[0], n, texts);
                    assertThat(texts).containsExactly(f.expectedTexts(V, w[0], n));
                    final int[] sel = every(n);
                    final int[] want = every(n);
                    assertThat(f.version.refineLong(L, w[0], n, sel, n, Compare.GE, Long.MIN_VALUE + 1L))
                            .isEqualTo(f.defaults.refineLong(L, w[0], n, want, n, Compare.GE, Long.MIN_VALUE + 1L));
                }
                assertThat(f.version.rowAtOrAfter(TS, Long.MAX_VALUE)).isEqualTo(rows);
            }
        }
    }

    /// A column file shorter than its committed rows need is refused when the version opens.
    @Test
    void aFileShorterThanItsRowsIsRefused() throws IOException {
        final Path folder = dir.resolve("short");
        writeVersion(folder, 100, 0, false, new ArrayList<>(), new Data(100));
        final Path file = folder.resolve("l.d");
        final byte[] bytes = Files.readAllBytes(file);
        Files.write(file, Arrays.copyOf(bytes, bytes.length - 1));

        assertThatThrownBy(() -> Version.open(folder, DEF, 100, symbolTables(folder)))
                .isInstanceOf(CdbException.class);
    }

    /// A low-cardinality VARCHAR column reads each distinct value as one shared String, across calls and gathers;
    /// SYMBOL values are the dictionary's own Strings.
    @Test
    void lowCardinalityTextIsShared() throws IOException {
        try (final Fixture f = fixture(9_000, 0, false)) {
            final String[] first = new String[9_000];
            final String[] second = new String[9_000];
            f.version.texts(V, 0L, 9_000, first);
            f.version.texts(V, 0L, 9_000, second);
            for (int i = 0; i < 9_000; i++) {
                if (first[i] != null && first[i].getBytes(StandardCharsets.UTF_8).length <= TextCache.MAX_BYTES) {
                    assertThat(second[i]).isSameAs(first[i]);
                }
            }
            final String[] symbols = new String[9_000];
            f.version.texts(S, 0L, 9_000, symbols);
            final String[] dictionary = f.symbols.get(S).values();
            for (final String value : symbols) {
                if (value != null) {
                    assertThat(value).isSameAs(dictionary[f.symbols.get(S).keyOf(value)]);
                }
            }
        }
    }

    /// A VARCHAR column of more distinct values than the cache keeps, some longer than it keeps, still reads and
    /// refines as the default does past the bound.
    @Test
    void highCardinalityTextEqualsTheDefaultPastTheBound() throws IOException {
        try (final Fixture f = fixture(9_000, 0, true)) {
            final String[] actual = new String[9_000];
            f.version.texts(V, 0L, 9_000, actual);
            assertThat(actual).containsExactly(f.expectedTexts(V, 0L, 9_000));
            final String[] again = new String[9_000];
            f.version.texts(V, 0L, 9_000, again);
            assertThat(again).containsExactly(actual);
            for (final String constant : f.textConstants(V)) {
                final int[] sel = every(9_000);
                final int[] want = every(9_000);
                final int count = f.version.refineText(V, 0L, 9_000, sel, 9_000, Compare.EQ, constant);
                final int expected = f.defaults.refineText(V, 0L, 9_000, want, 9_000, Compare.EQ, constant);
                assertThat(Arrays.copyOf(sel, count)).containsExactly(Arrays.copyOf(want, expected));
            }
        }
    }

    /// A read of a column as another type is refused by an override as by the default.
    @Test
    void aReadAsAnotherTypeIsRefusedAsByTheDefault() throws IOException {
        try (final Fixture f = fixture(10, 0, false)) {
            final int[] sel = every(10);
            assertThatThrownBy(() -> f.version.refineLong(D, 0L, 10, sel, 10, Compare.EQ, 1L))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> f.defaults.refineLong(D, 0L, 10, sel, 10, Compare.EQ, 1L))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> f.version.refineText(L, 0L, 10, sel, 10, Compare.EQ, "x"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> f.defaults.refineText(L, 0L, 10, sel, 10, Compare.EQ, "x"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> f.version.doublesAt(L, 0L, sel, 1, new double[1]))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> f.defaults.doublesAt(L, 0L, sel, 1, new double[1]))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    /// The sum of a range of a DOUBLE column has the bits `Vector.sum` of the values read has, or is no finite number.
    @Test
    void sumEqualsTheSumOfTheValuesRead() throws IOException {
        for (final int rows : ROWS) {
            try (final Fixture f = fixture(rows, 0, false)) {
                for (final long[] w : windows(rows)) {
                    final int n = (int) w[1];
                    for (final int c : new int[] {D, LATE_D, BEYOND}) {
                        final Vector values = Vector.of(CdbType.DOUBLE, Math.max(n, 1));
                        f.version.read(c, w[0], n, values, 0);
                        final double sum = f.version.sum(c, w[0], n);
                        if (Double.isFinite(sum)) {
                            assertThat(Double.doubleToRawLongBits(sum)).as("rows=%d from=%d n=%d", rows, w[0], n)
                                    .isEqualTo(Double.doubleToRawLongBits(values.sum(0, n)));
                        }
                        assertThat(f.defaults.sum(c, w[0], n)).isNaN();
                    }
                }
            }
        }
    }

    /// Two terms counted together keep as many rows as one refined by the other, for every pair of comparisons and of
    /// LONG, TIMESTAMP and DOUBLE columns, NULL and NaN among the values and the constants, over the blocks a bound
    /// rules out and those it does not; or they are not counted.
    @Test
    @Tag(REFINE)
    void countBothEqualsTwoRefines() throws IOException {
        for (final int rows : new int[] {1, 4_097, 9_000}) {
            try (final Fixture f = fixture(rows, 0, false)) {
                for (int round = 0; round < 3_000; round++) {
                    final PartitionReader.NumberTerm a = term(f);
                    final PartitionReader.NumberTerm b = term(f);
                    final int from = random.nextInt(rows);
                    final int n = random.nextInt(Math.min(rows - from, 2_048) + 1);
                    final int count = f.version.countBoth(a, b, from, n);
                    assertThat(f.defaults.countBoth(a, b, from, n)).isEqualTo(PartitionReader.NOT_COUNTED);
                    if (count != PartitionReader.NOT_COUNTED) {
                        final int[] sel = every(n);
                        assertThat(count).as("rows=%d %s %s from=%d n=%d", rows, a, b, from, n)
                                .isEqualTo(refine(f.defaults, b, from, n, sel, refine(f.defaults, a, from, n, sel, n)));
                    }
                }
            }
        }
    }

    /// Terms whose ranges are short within a block are counted once both columns are mapped, over each pair of types;
    /// a NE, and a range of doubles from far below 0 to far above it, are not. A range without a NULL is summed.
    @Test
    void countBothCountsWhatItCan() throws IOException {
        final int rows = 5_000;
        final Path folder = dir.resolve("counted");
        final List<SymbolTable> symbols = new ArrayList<>();
        final Data data = new Data(rows);
        writeVersion(folder, rows, 0, false, symbols, data);
        final ByteBuffer longs = buffer(rows * Long.BYTES);
        final ByteBuffer doubles = buffer(rows * Double.BYTES);
        for (int r = 0; r < rows; r++) {
            longs.putLong(r % 90 == 7 ? Long.MIN_VALUE : 3L * r);
            doubles.putDouble(r % 70 == 7 ? Double.NaN : r % 500 - 250.0);
        }
        Files.write(folder.resolve("l.d"), longs.array());
        Files.write(folder.resolve("d.d"), doubles.array());
        final Version version = Version.open(folder, DEF, rows, symbols);
        try {
            final PartitionReader.NumberTerm l = new PartitionReader.NumberTerm(L, false, Compare.GE, 9_000L, 0.0);
            final PartitionReader.NumberTerm ts = new PartitionReader.NumberTerm(TS, false, Compare.LE,
                    data.ts[3_500], 0.0);
            final PartitionReader.NumberTerm d = new PartitionReader.NumberTerm(D, true, Compare.GT, 0L, 1.0);
            final PartitionReader.NumberTerm low = new PartitionReader.NumberTerm(D, true, Compare.LT, 0L, 1e9);
            assertThat(version.countBoth(l, d, 0L, 1_024)).isEqualTo(PartitionReader.NOT_COUNTED);
            for (final PartitionReader.NumberTerm[] pair : new PartitionReader.NumberTerm[][] {
                    {l, d}, {d, l}, {l, ts}, {d, d}}) {
                version.countBoth(pair[0], pair[1], 0L, 1);
                final int[] sel = every(rows);
                final int want = refine(version, pair[1], 0L, rows, sel, refine(version, pair[0], 0L, rows, sel, rows));
                assertThat(version.countBoth(pair[0], pair[1], 0L, rows)).as("%s %s", pair[0], pair[1])
                        .isPositive().isEqualTo(want);
            }
            final PartitionReader.NumberTerm other = new PartitionReader.NumberTerm(L, false, Compare.NE, 7L, 0.0);
            assertThat(version.countBoth(other, d, 0L, rows)).isEqualTo(PartitionReader.NOT_COUNTED);
            assertThat(version.countBoth(d, other, 0L, rows)).isEqualTo(PartitionReader.NOT_COUNTED);
            assertThat(version.countBoth(l, low, 0L, rows)).isEqualTo(PartitionReader.NOT_COUNTED);
            final PartitionReader.NumberTerm late = new PartitionReader.NumberTerm(LATE_D, true, Compare.GT, 0L, 1.0);
            assertThat(version.countBoth(l, late, 0L, rows)).isZero();
            assertThat(version.countBoth(late, late, 0L, rows)).isZero();
            // the rows 8 to 76 hold no NULL, and each is its row less 250
            assertThat(version.sum(D, 8L, 69)).isEqualTo(69 * (42.0 - 250.0));
            assertThat(version.sum(D, 8L, 70)).isNaN();
            assertThat(version.sum(LATE_D, 8L, 69)).isNaN();
        } finally {
            version.unmap();
        }
    }

    /// A block of NULLs alone keeps no row, also of a comparison that holds for every value of the type.
    @Test
    void countBothKeepsNoNull() throws IOException {
        final int rows = ZoneMap.BLOCK_ROWS + 10;
        final Path folder = dir.resolve("nulls");
        final List<SymbolTable> symbols = new ArrayList<>();
        writeVersion(folder, rows, 0, false, symbols, new Data(rows));
        final ByteBuffer longs = buffer(rows * Long.BYTES);
        final ByteBuffer doubles = buffer(rows * Double.BYTES);
        for (int r = 0; r < rows; r++) {
            longs.putLong(r < ZoneMap.BLOCK_ROWS ? Long.MIN_VALUE : r);
            doubles.putDouble(r < ZoneMap.BLOCK_ROWS ? Double.NaN : 2.0);
        }
        Files.write(folder.resolve("l.d"), longs.array());
        Files.write(folder.resolve("d.d"), doubles.array());
        final Version version = Version.open(folder, DEF, rows, symbols);
        try {
            final PartitionReader.NumberTerm l = new PartitionReader.NumberTerm(L, false, Compare.LE, Long.MAX_VALUE,
                    0.0);
            final PartitionReader.NumberTerm d = new PartitionReader.NumberTerm(D, true, Compare.LT, 0L, Double.NaN);
            version.countBoth(l, d, 0L, 1);
            assertThat(version.countBoth(l, d, 0L, rows)).isEqualTo(10);
            assertThat(version.countBoth(l, l, 0L, rows)).isEqualTo(10);
            assertThat(version.countBoth(d, d, 0L, rows)).isEqualTo(10);
        } finally {
            version.unmap();
        }
    }

    private PartitionReader.NumberTerm term(final Fixture f) {
        final Compare op = Compare.values()[random.nextInt(Compare.values().length)];
        final int column = new int[] {TS, L, D, LATE_L, LATE_D}[random.nextInt(5)];
        if (column == D || column == LATE_D) {
            final List<Double> constants = f.doubleConstants();
            final double constant = constants.get(random.nextInt(constants.size()));
            return new PartitionReader.NumberTerm(column, true, op, 0L, constant);
        }
        final List<Long> constants = f.longConstants(column == TS ? TS : L);
        return new PartitionReader.NumberTerm(column, false, op, constants.get(random.nextInt(constants.size())), 0.0);
    }

    private static int refine(final PartitionReader reader, final PartitionReader.NumberTerm term, final long from,
            final int n, final int[] sel, final int count) {
        return term.doubles()
                ? reader.refineDouble(term.column(), from, n, sel, count, term.op(), term.doubleValue(), false)
                : reader.refineLong(term.column(), from, n, sel, count, term.op(), term.longValue(), false);
    }

    private void assertRefineTextOverEveryRowEqualsTheDefault(final int column) throws IOException {
        for (final int rows : ROWS) {
            try (final Fixture f = fixture(rows, 0, false)) {
                for (final int c : new int[] {column, column == S ? LATE_S : LATE_V, BEYOND}) {
                    for (final String constant : f.textConstants(column)) {
                        for (final Compare op : Compare.values()) {
                            for (final long[] w : windows(rows)) {
                                final int n = (int) w[1];
                                final int[] actual = unwritten(n);
                                final int[] expected = unwritten(n);
                                final int count = f.version.refineText(c, w[0], n, actual, n, op, constant);
                                final int want = f.defaults.refineText(c, w[0], n, expected, n, op, constant);
                                assertThat(Arrays.copyOf(actual, count))
                                        .as("rows=%d column=%d %s '%s' from=%d n=%d", rows, c, op, constant, w[0], n)
                                        .containsExactly(Arrays.copyOf(expected, want));
                            }
                        }
                    }
                }
            }
        }
    }

    /// Windows `{from, n}` over `rows`: the whole, empty ones at both ends, block edges, the last partial block and
    /// random ones.
    private List<long[]> windows(final int rows) {
        final List<long[]> windows = new ArrayList<>();
        windows.add(new long[] {0L, rows});
        windows.add(new long[] {0L, 0L});
        windows.add(new long[] {rows, 0L});
        final int block = ZoneMap.BLOCK_ROWS;
        if (rows > block) {
            windows.add(new long[] {block - 3L, Math.min(7L, rows - (block - 3L))});
            windows.add(new long[] {block - 1L, 1L});
            windows.add(new long[] {block, rows - block});
        }
        if (rows % block != 0) {
            windows.add(new long[] {rows - rows % block, rows % block});
        }
        for (int i = 0; i < 6 && rows > 0; i++) {
            final int from = random.nextInt(rows);
            windows.add(new long[] {from, random.nextInt(Math.min(rows - from, 2_048) + 1)});
        }
        return windows;
    }

    /// Every offset below `n`, ascending: the selection a chunk's first term refines.
    private static int[] every(final int n) {
        final int[] sel = new int[n];
        Arrays.setAll(sel, i -> i);
        return sel;
    }

    /// Offsets a refine offered every row of a chunk must not read: none of them is a row of the chunk.
    private static int[] unwritten(final int n) {
        final int[] sel = new int[n];
        Arrays.fill(sel, -1);
        return sel;
    }

    /// Ascending random offsets below `n`, some of them.
    private int[] selection(final int n) {
        final int[] sel = new int[n];
        int count = 0;
        for (int i = 0; i < n; i++) {
            if (random.nextInt(3) == 0) {
                sel[count++] = i;
            }
        }
        return Arrays.copyOf(sel, count);
    }

    Fixture fixture(final int rows, final int junk, final boolean highCardinality) throws IOException {
        final Path folder = dir.resolve("v" + rows + '_' + junk + '_' + highCardinality);
        final Data data = new Data(rows);
        final List<SymbolTable> symbols = new ArrayList<>();
        writeVersion(folder, rows, junk, highCardinality, symbols, data);
        final Version version = open(folder, DEF, rows, symbols);
        return new Fixture(version, new Defaults(version), data, symbols, random);
    }

    /// The version of the files just written into `folder`: a subclass reads the same values from other files.
    Version open(final Path folder, final TableDef def, final int rows, final List<SymbolTable> symbols)
            throws IOException {
        return Version.open(folder, def, rows, symbols);
    }

    private void writeVersion(final Path folder, final int rows, final int junk, final boolean highCardinality,
            final List<SymbolTable> symbols, final Data data) throws IOException {
        Files.createDirectories(folder);
        symbols.clear();
        for (int c = 0; c < DEF.columns().size(); c++) {
            symbols.add(SymbolTable.open(folder.resolve(DEF.columns().get(c).name() + ".sym")));
        }
        long ts = 1_700_000_000_000_000L;
        for (int r = 0; r < rows; r++) {
            ts += random.nextInt(4);
            data.ts[r] = ts;
            final boolean nullable = (r >> ZoneMap.BLOCK_SHIFT) % 2 == 1;
            data.l[r] = nullable && random.nextInt(30) == 0 ? Long.MIN_VALUE : longValue(r);
            data.d[r] = nullable && random.nextInt(30) == 0 ? Double.NaN : doubleValue(r);
            data.b[r] = random.nextBoolean();
            data.s[r] = random.nextInt(20) == 0 ? null : WORDS[random.nextInt(WORDS.length)];
            data.v[r] = random.nextInt(20) == 0 ? null : text(highCardinality);
        }
        final ByteBuffer ts8 = buffer(rows * 8);
        final ByteBuffer l8 = buffer(rows * 8);
        final ByteBuffer d8 = buffer(rows * 8);
        final ByteBuffer b1 = buffer(rows);
        final ByteBuffer s4 = buffer(rows * 4);
        final ByteBuffer vi = buffer(rows * 8);
        final ByteArrayOutputStream vd = new ByteArrayOutputStream();
        for (int r = 0; r < rows; r++) {
            ts8.putLong(data.ts[r]);
            l8.putLong(data.l[r]);
            d8.putLong(Double.doubleToRawLongBits(data.d[r]));
            b1.put((byte) (data.b[r] ? 1 : 0));
            s4.putInt(symbols.get(S).intern(data.s[r]));
            if (data.v[r] != null) {
                vd.writeBytes(data.v[r].getBytes(StandardCharsets.UTF_8));
                vi.putLong(vd.size());
            } else {
                vi.putLong(~(long) vd.size());
            }
        }
        write(folder.resolve("ts.d"), ts8.array(), junk);
        write(folder.resolve("l.d"), l8.array(), junk);
        write(folder.resolve("d.d"), d8.array(), junk);
        write(folder.resolve("b.d"), b1.array(), junk);
        write(folder.resolve("s.d"), s4.array(), junk);
        write(folder.resolve("v.i"), vi.array(), junk);
        write(folder.resolve("v.d"), vd.toByteArray(), junk);
    }

    long longValue(final int row) {
        return switch (random.nextInt(500)) {
            case 0 -> Long.MAX_VALUE;
            case 1 -> Long.MIN_VALUE + 1L;
            default -> row * 3L + random.nextInt(7) - 3L;
        };
    }

    double doubleValue(final int row) {
        return switch (random.nextInt(200)) {
            case 0 -> -0.0;
            case 1 -> 0.0;
            case 2 -> Double.POSITIVE_INFINITY;
            case 3 -> Double.NEGATIVE_INFINITY;
            default -> (row / 7) * 0.5 - 100.0;
        };
    }

    private String text(final boolean highCardinality) {
        if (highCardinality) {
            final int kind = random.nextInt(10);
            if (kind == 0) {
                return "€".repeat(TextCache.MAX_BYTES / 3 + random.nextInt(20)) + random.nextInt(1_000);
            }
            return "v" + random.nextInt(5_000) + (kind == 1 ? "日本" : "");
        }
        return WORDS[random.nextInt(WORDS.length)];
    }

    private void write(final Path file, final byte[] bytes, final int junk) throws IOException {
        Files.write(file, bytes);
        if (junk > 0) {
            final byte[] tail = new byte[junk];
            random.nextBytes(tail);
            Files.write(file, tail, StandardOpenOption.APPEND);
        }
    }

    private static List<SymbolTable> symbolTables(final Path folder) {
        final List<SymbolTable> symbols = new ArrayList<>();
        for (final ColumnDef column : DEF.columns()) {
            symbols.add(SymbolTable.open(folder.resolve(column.name() + ".sym")));
        }
        return symbols;
    }

    private static ByteBuffer buffer(final int bytes) {
        return ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static long[] bits(final double[] values) {
        final long[] bits = new long[values.length];
        for (int i = 0; i < values.length; i++) {
            bits[i] = Double.doubleToRawLongBits(values[i]);
        }
        return bits;
    }

    /// The values written, by column.
    static final class Data {

        final long[] ts;
        final long[] l;
        final double[] d;
        final boolean[] b;
        final String[] s;
        final String[] v;

        Data(final int rows) {
            ts = new long[rows];
            l = new long[rows];
            d = new double[rows];
            b = new boolean[rows];
            s = new String[rows];
            v = new String[rows];
        }
    }

    /// A version, the default-only adapter over it and the data both must read back.
    record Fixture(Version version, Defaults defaults, Data data, List<SymbolTable> symbols, Random random)
            implements AutoCloseable {

        long[] expectedLongs(final int column, final long from, final int n) {
            final long[] values = new long[n];
            for (int i = 0; i < n; i++) {
                values[i] = switch (column) {
                    case TS -> data.ts[(int) from + i];
                    case L -> data.l[(int) from + i];
                    default -> Long.MIN_VALUE;
                };
            }
            return values;
        }

        double[] expectedDoubles(final int column, final long from, final int n) {
            final double[] values = new double[n];
            for (int i = 0; i < n; i++) {
                values[i] = column == D ? data.d[(int) from + i] : Double.NaN;
            }
            return values;
        }

        byte[] expectedBooleans(final int column, final long from, final int n) {
            final byte[] values = new byte[n];
            for (int i = 0; i < n; i++) {
                values[i] = switch (column) {
                    case B -> data.b[(int) from + i] ? (byte) 1 : (byte) 0;
                    case LATE_OLD -> (byte) 0;
                    default -> Vector.NULL_BOOLEAN;
                };
            }
            return values;
        }

        String[] expectedTexts(final int column, final long from, final int n) {
            final String[] values = new String[n];
            for (int i = 0; i < n; i++) {
                values[i] = switch (column) {
                    case S -> data.s[(int) from + i];
                    case V -> data.v[(int) from + i];
                    default -> null;
                };
            }
            return values;
        }

        /// Constants for a comparison with the column `column` holds: present values, their neighbours, the extremes.
        List<Long> longConstants(final int column) {
            final long[] values = column == TS ? data.ts : data.l;
            final List<Long> constants = new ArrayList<>(List.of(Long.MIN_VALUE, Long.MIN_VALUE + 1L, Long.MAX_VALUE,
                    0L, -1L));
            for (int i = 0; i < 4 && values.length > 0; i++) {
                final long value = values[random.nextInt(values.length)];
                constants.add(value);
                constants.add(value + 1L);
                constants.add(value - 1L);
            }
            if (values.length > 0) {
                constants.add(values[0]);
                constants.add(values[values.length - 1]);
            }
            return constants;
        }

        List<Double> doubleConstants() {
            final List<Double> constants = new ArrayList<>(List.of(Double.NaN, -0.0, 0.0, Double.POSITIVE_INFINITY,
                    Double.NEGATIVE_INFINITY, -100.0, 1e300));
            for (int i = 0; i < 4 && data.d.length > 0; i++) {
                final double value = data.d[random.nextInt(data.d.length)];
                constants.add(value);
                constants.add(Math.nextUp(value));
            }
            return constants;
        }

        List<String> textConstants(final int column) {
            final String[] values = column == S ? data.s : data.v;
            final List<String> constants = new ArrayList<>(Arrays.asList(WORDS));
            constants.add(null);
            constants.add("absent");
            constants.add("o");
            for (int i = 0; i < 4 && values.length > 0; i++) {
                constants.add(values[random.nextInt(values.length)]);
            }
            return constants;
        }

        @Override
        public void close() {
            version.unmap();
        }
    }

    /// One column's refine kernel under one comparison and constant.
    @FunctionalInterface
    private interface Refine {

        int apply(PartitionReader reader, long from, int n, int[] sel, int count);
    }

    /// Reads through the version's four column reads only, so every other method runs the interface's default body.
    record Defaults(PartitionReader reader) implements PartitionReader {

        @Override
        public long lowerBound() {
            return reader.lowerBound();
        }

        @Override
        public long minTimestamp() {
            return reader.minTimestamp();
        }

        @Override
        public long maxTimestamp() {
            return reader.maxTimestamp();
        }

        @Override
        public long rowCount() {
            return reader.rowCount();
        }

        @Override
        public void longs(final int column, final long from, final int n, final long[] dst) {
            reader.longs(column, from, n, dst);
        }

        @Override
        public void doubles(final int column, final long from, final int n, final double[] dst) {
            reader.doubles(column, from, n, dst);
        }

        @Override
        public void booleans(final int column, final long from, final int n, final byte[] dst) {
            reader.booleans(column, from, n, dst);
        }

        @Override
        public void texts(final int column, final long from, final int n, final String[] dst) {
            reader.texts(column, from, n, dst);
        }
    }
}

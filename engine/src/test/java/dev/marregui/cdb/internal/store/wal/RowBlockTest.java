package dev.marregui.cdb.internal.store.wal;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.vector.NumberedDictionary;
import dev.marregui.cdb.internal.vector.SymbolDictionary;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A row block holds its columns in native memory: every type reads back what was set, NULL text included, text grows
/// past its first segment, close frees every byte once, and a read after close throws.
class RowBlockTest {

    private static final List<ColumnDef> COLUMNS = List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("n", CdbType.LONG),
            new ColumnDef("d", CdbType.DOUBLE),
            new ColumnDef("b", CdbType.BOOLEAN),
            new ColumnDef("s", CdbType.SYMBOL),
            new ColumnDef("v", CdbType.VARCHAR));
    private static final int TS = 0;
    private static final int N = 1;
    private static final int D = 2;
    private static final int B = 3;
    private static final int S = 4;
    private static final int V = 5;

    /// The longest array takes 2 GiB less 8 bytes, the most whole elements a Java byte array holds; an array of one
    /// element more is refused with its length and the limit. The sizes are computed, no such array is made.
    @Test
    void anArrayPastTheLongestIsRefused() {
        assertThat(RowBlock.arrayBytes(268_435_454)).isEqualTo(268_435_454 * 8);
        assertThatThrownBy(() -> RowBlock.arrayBytes(268_435_455)).isInstanceOf(CdbException.class)
                .hasMessageContaining("elements=268435455, limit=268435454");
    }

    /// Rows copied together read as they did, wherever their bytes lie in the source: one after another, out of order
    /// after a value set twice, apart with bytes between, empty and NULL; the target's other rows keep theirs, and a
    /// value set after the copy does not write over it.
    @Test
    void rowsCopiedTogetherReadAsTheyDid() {
        try (final RowBlock source = new RowBlock("t", COLUMNS, 6);
                final RowBlock target = new RowBlock("t", COLUMNS, 9)) {
            final String[] values = {"zero", "one", "dos \u00e9\ud83d\ude00", null, "", "five"};
            for (int r = 0; r < values.length; r++) {
                source.setLong(TS, r, r);
                source.setText(V, r, "first " + r);
                source.setText(S, r, values[r]);
            }
            source.setText(V, 4, "set again");
            source.setText(V, 1, "set again, later");
            source.setText(V, 3, null);
            target.setText(S, 0, "kept");
            target.setText(S, 7, "written over");
            target.setText(S, 5, "written over by NULL");
            target.copyRows(source, 1, 3, 5);
            target.setText(S, 8, "after");
            assertThat(target.textAt(S, 0)).isEqualTo("kept");
            assertThat(target.textAt(S, 8)).isEqualTo("after");
            for (int r = 1; r < values.length; r++) {
                assertThat(target.getLong(TS, r + 2)).isEqualTo(r);
                assertThat(target.textAt(S, r + 2)).isEqualTo(values[r]);
                assertThat(target.textAt(V, r + 2)).isEqualTo(source.textAt(V, r));
            }
        }
    }

    /// Rows of one value by its number hold its text once, also when another page repeats it, and copies of the rows,
    /// together or picked, hold it once too; a value set over a shared one leaves the other rows' alone.
    @Test
    void rowsOfOneValueShareItsText() {
        final int rows = 1_000;
        final int distinct = 10;
        final int pages = 4;
        // 200 characters and a number: 200 kB a page if each row held its own
        final SymbolDictionary dictionary = new NumberedDictionary("x".repeat(200), distinct);
        final Vector page = Vector.ofKeyed(CdbType.VARCHAR, rows);
        for (int r = 0; r < rows; r++) {
            page.setSymbol(r, dictionary, r % distinct);
        }
        try (final RowBlock block = new RowBlock("t", COLUMNS, pages * rows)) {
            assertThat(block.takesTexts(V, page, rows)).isTrue();
            for (int p = 0; p < pages; p++) {
                block.setColumn(V, p * rows, page, rows);
            }
            block.size = pages * rows;
            block.setText(V, distinct, "its own");
            final int[] picked = new int[rows];
            for (int i = 0; i < rows; i++) {
                picked[i] = (rows - i) * pages - 1;
            }
            try (final RowBlock whole = block.copyOf(new int[] {V}, null);
                    final RowBlock some = new RowBlock("t", List.of(new ColumnDef("v", CdbType.VARCHAR)), rows);
                    final RowBlock source =
                            new RowBlock("t", List.of(new ColumnDef("v", CdbType.VARCHAR)), pages * rows)) {
                // a row's start, length and characters are under 32 bytes, the ten values 2 kB
                assertThat(whole.bytes()).isLessThan(pages * rows * 32L);
                assertThat(source.takesTexts(0, page, rows)).isTrue();
                for (int p = 0; p < pages; p++) {
                    source.setColumn(0, p * rows, page, rows);
                }
                some.copyRows(source, picked, rows);
                for (int r = 0; r < pages * rows; r++) {
                    final String value = r == distinct ? "its own" : dictionary.valueOf(r % distinct);
                    assertThat(block.textAt(V, r)).isEqualTo(value);
                    assertThat(whole.textAt(V, r)).isEqualTo(value);
                    if (r != distinct) {
                        assertThat(block.isShared(V, r)).isTrue();
                        assertThat(block.valueStart(V, r)).isEqualTo(block.valueStart(V, distinct * 2 + r % distinct));
                    }
                }
                for (int i = 0; i < rows; i++) {
                    assertThat(some.textAt(0, i)).isEqualTo(source.textAt(0, picked[i]));
                    // the picked rows' values repeat every five
                    assertThat(some.valueStart(0, i)).isEqualTo(some.valueStart(0, i % 5));
                }
            }
        }
    }

    /// Every type reads back the value set, NULL sentinels and NaN bits included; a text row never set reads NULL.
    @Test
    void everyTypeReadsBackWhatWasSet() {
        try (final RowBlock block = new RowBlock("t", COLUMNS, 4)) {
            block.setLong(TS, 0, 1_700_000_000_000_000L);
            block.setLong(N, 0, Long.MIN_VALUE);
            block.setLong(N, 1, -7L);
            block.setDouble(D, 0, Double.NaN);
            block.setDouble(D, 1, -0.0);
            block.setBoolean(B, 0, true);
            block.setBoolean(B, 1, false);
            block.setText(S, 0, "sensor-1");
            block.setText(S, 1, null);
            block.setText(V, 0, "");
            block.setText(V, 1, "plain");
            assertThat(block.getLong(TS, 0)).isEqualTo(1_700_000_000_000_000L);
            assertThat(block.getLong(N, 0)).isEqualTo(Long.MIN_VALUE);
            assertThat(block.getLong(N, 1)).isEqualTo(-7L);
            assertThat(Double.doubleToRawLongBits(block.getDouble(D, 0)))
                    .isEqualTo(Double.doubleToRawLongBits(Double.NaN));
            assertThat(Double.doubleToRawLongBits(block.getDouble(D, 1))).isEqualTo(Double.doubleToRawLongBits(-0.0));
            assertThat(block.getBoolean(B, 0)).isTrue();
            assertThat(block.getBoolean(B, 1)).isFalse();
            assertThat(block.textAt(S, 0)).isEqualTo("sensor-1");
            assertThat(block.textAt(S, 1)).isNull();
            assertThat(block.valueLength(S, 1)).isEqualTo(-1);
            assertThat(block.textAt(V, 0)).isEmpty();
            assertThat(block.valueLength(V, 0)).isZero();
            assertThat(block.textAt(V, 1)).isEqualTo("plain");
            assertThat(block.textAt(V, 3)).isNull();
        }
    }

    /// Non-ASCII text, a supplementary character and a char of U+E000..U+FFFF among them, reads back equal, with its
    /// UTF-8 and UTF-16 lengths; equal values compare equal and hash alike, others do not compare equal.
    @Test
    void nonAsciiTextReadsBackWithItsLengths() {
        final String[] values = {"é", "日本語", "😀 smile",
                String.valueOf((char) 0xE000), "a" + (char) 0x2028 + "b"};
        try (final RowBlock block = new RowBlock("t", COLUMNS, values.length + 1)) {
            for (int r = 0; r < values.length; r++) {
                block.setText(V, r, values[r]);
            }
            block.setText(V, values.length, "日本語");
            for (int r = 0; r < values.length; r++) {
                assertThat(block.textAt(V, r)).isEqualTo(values[r]);
                assertThat(block.textChars(V, r)).isEqualTo(values[r].length());
                assertThat(block.valueLength(V, r)).isEqualTo(values[r].getBytes(StandardCharsets.UTF_8).length);
            }
            assertThat(block.textEquals(V, 1, values.length)).isTrue();
            assertThat(block.textHash(V, 1)).isEqualTo(block.textHash(V, values.length));
            assertThat(block.textEquals(V, 0, 1)).isFalse();
        }
    }

    /// Copies of some columns outlive their source and hold only those columns' bytes, all in one arena that closes
    /// with the last of them; a column left out throws when touched.
    @Test
    void aCopyHoldsOnlyItsColumns() {
        final long before = RowBlock.liveBytes();
        final long shared = BlockArenas.shared().openArenas();
        final RowBlock copy;
        final RowBlock second;
        try (final RowBlock block = new RowBlock("t", COLUMNS, 4)) {
            block.setText(S, 0, "kept");
            block.setText(S, 1, null);
            block.setLong(N, 0, 7L);
            block.setLong(N, 1, 8L);
            block.setText(V, 0, "x".repeat(100_000));
            block.size = 2;
            copy = block.copyOf(new int[]{N, S}, null);
            second = block.copyOf(new int[]{N}, copy);
        }
        assertThat(BlockArenas.kept().openArenas()).isOne();
        assertThat(second.getLong(N, 0)).isEqualTo(7L);
        second.close();
        second.close();
        assertThat(BlockArenas.kept().openArenas()).isOne();
        try (copy) {
            assertThat(copy.size).isEqualTo(2);
            assertThat(copy.getLong(N, 1)).isEqualTo(8L);
            assertThat(copy.textAt(S, 0)).isEqualTo("kept");
            assertThat(copy.textAt(S, 1)).isNull();
            assertThat(copy.bytes()).isLessThan(100L);
            assertThat(RowBlock.liveBytes()).isEqualTo(before + copy.bytes());
            assertThatThrownBy(() -> copy.textAt(V, 0)).isInstanceOfAny(IllegalStateException.class,
                    IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> copy.getLong(TS, 1)).isInstanceOfAny(IllegalStateException.class,
                    IndexOutOfBoundsException.class);
            BlockArenas.shared().sweep();
            assertThat(BlockArenas.shared().openArenas()).isLessThanOrEqualTo(shared + 1L);
        }
        assertThat(RowBlock.liveBytes()).isEqualTo(before);
        assertThat(BlockArenas.kept().openArenas()).isZero();
    }

    /// Text past the first segment grows it by doubling: ten thousand values of growing length all read back, and the
    /// block's byte count grows with them.
    @Test
    void textGrowsPastItsFirstSegment() {
        final int rows = 10_000;
        try (final RowBlock block = new RowBlock("t", COLUMNS, rows)) {
            final long initial = block.bytes();
            for (int r = 0; r < rows; r++) {
                block.setText(V, r, "value-" + r + "-" + "x".repeat(r % 97));
            }
            for (int r = 0; r < rows; r++) {
                assertThat(block.textAt(V, r)).isEqualTo("value-" + r + "-" + "x".repeat(r % 97));
            }
            assertThat(block.bytes()).isGreaterThan(initial);
        }
    }

    /// Rows copied from another block, of fewer columns, read as in the source; the column the source lacks stays as
    /// it was.
    @Test
    void copyRowsCopiesTheSourceColumns() {
        final List<ColumnDef> fewer = COLUMNS.subList(0, V);
        try (final RowBlock source = new RowBlock("t", fewer, 3);
             final RowBlock target = new RowBlock("t", COLUMNS, 8)) {
            for (int r = 0; r < 3; r++) {
                source.setLong(TS, r, r);
                source.setLong(N, r, 10L * r);
                source.setDouble(D, r, r / 2.0);
                source.setBoolean(B, r, r % 2 == 0);
                source.setText(S, r, r == 1 ? null : "s" + r);
            }
            target.copyRows(source, 0, 5, 3);
            for (int r = 0; r < 3; r++) {
                assertThat(target.getLong(TS, 5 + r)).isEqualTo(r);
                assertThat(target.getLong(N, 5 + r)).isEqualTo(10L * r);
                assertThat(target.getDouble(D, 5 + r)).isEqualTo(r / 2.0);
                assertThat(target.getBoolean(B, 5 + r)).isEqualTo(r % 2 == 0);
                assertThat(target.textAt(S, 5 + r)).isEqualTo(r == 1 ? null : "s" + r);
                assertThat(target.textAt(V, 5 + r)).isNull();
            }
        }
    }

    /// A block that took over less than all the bytes of another stores the texts of a dictionary again, as they do
    /// not lie where the other had them.
    @Test
    void aBlockThatCopiedLessThanAllStoresItsTextsAgain() {
        final List<ColumnDef> text = COLUMNS.subList(V, V + 1);
        final Vector page = Vector.ofKeyed(CdbType.VARCHAR, 2);
        final SymbolDictionary names = new NumberedDictionary("name-", 2);
        page.setSymbol(0, names, 0);
        page.setSymbol(1, names, 1);
        try (final RowBlock old = new RowBlock("t", text, 3); final RowBlock block = new RowBlock("t", text, 5)) {
            old.setText(0, 0, "a text to be set again, longer than the others");
            old.setText(0, 0, "x");
            assertThat(old.takesTexts(0, page, 2)).isTrue();
            old.setColumn(0, 1, page, 2);
            old.size = 3;
            block.copyRows(old, 0, 0, 3);
            block.takeStored(old);
            assertThat(block.takesTexts(0, page, 2)).isTrue();
            block.setColumn(0, 3, page, 2);
            assertThat(block.textAt(0, 3)).isEqualTo("name-0");
            assertThat(block.textAt(0, 4)).isEqualTo("name-1");
        }
    }

    /// Of a block with one short and one long text, a copy of the short one's row does not take the long one's bytes.
    @Test
    void copiedRowsLeaveTheOtherRowsBytes() {
        try (final RowBlock source = new RowBlock("t", COLUMNS, 2);
             final RowBlock target = new RowBlock("t", COLUMNS, 2)) {
            source.setText(V, 0, "x".repeat(1_000_000));
            source.setText(V, 1, "short");
            source.setText(S, 1, null);
            source.size = 2;
            target.copyRows(source, new int[] {1}, 1);
            assertThat(target.textAt(V, 0)).isEqualTo("short");
            assertThat(target.bytes()).isLessThan(100_000L);
        }
    }

    /// Close frees the block's bytes from the live count once; a second close changes nothing.
    @Test
    void closeTwiceFreesOnce() {
        final long before = RowBlock.liveBytes();
        final RowBlock block = new RowBlock("t", COLUMNS, 1024);
        final long held = block.bytes();
        assertThat(held).isPositive();
        assertThat(RowBlock.liveBytes()).isEqualTo(before + held);
        block.close();
        assertThat(RowBlock.liveBytes()).isEqualTo(before);
        assertThat(block.bytes()).isZero();
        block.close();
        assertThat(RowBlock.liveBytes()).isEqualTo(before);
    }

    /// Every read and write after close throws instead of reaching the bytes the block gave back to its epoch, whose
    /// arena may still be open: the columns point at a segment of a closed arena (`IllegalStateException`, or
    /// `IndexOutOfBoundsException` for an offset past its one byte), and a text write is refused before it grows.
    @Test
    void readAfterCloseThrows() {
        final RowBlock block = new RowBlock("t", COLUMNS, 4);
        block.setLong(N, 0, 1L);
        block.setText(V, 0, "kept");
        block.close();
        assertThatThrownBy(() -> block.getLong(N, 0)).isInstanceOfAny(IllegalStateException.class,
                IndexOutOfBoundsException.class);
        assertThatThrownBy(() -> block.getDouble(D, 0)).isInstanceOfAny(IllegalStateException.class,
                IndexOutOfBoundsException.class);
        assertThatThrownBy(() -> block.getBoolean(B, 0)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> block.textAt(V, 0)).isInstanceOfAny(IllegalStateException.class,
                IndexOutOfBoundsException.class);
        assertThatThrownBy(() -> block.setText(V, 1, "late")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> block.setText(V, 1, null)).isInstanceOfAny(IllegalStateException.class,
                IndexOutOfBoundsException.class);
        assertThatThrownBy(() -> block.setLong(N, 1, 2L)).isInstanceOfAny(IllegalStateException.class,
                IndexOutOfBoundsException.class);
    }

    /// A read after close throws `IllegalStateException` on a thread other than the one that loaded the class too:
    /// the closed segment's arena is shared, not confined.
    @Test
    void readAfterCloseThrowsOnAnyThread() throws InterruptedException {
        final RowBlock block = new RowBlock("t", COLUMNS, 4);
        block.close();
        final AtomicReference<Throwable> thrown = new AtomicReference<>();
        final Thread reader = Thread.ofPlatform().name("row-block-test-reader").start(() -> {
            try {
                block.getBoolean(B, 0);
            } catch (final Throwable e) {
                thrown.set(e);
            }
        });
        reader.join(10_000L);
        assertThat(thrown.get()).isInstanceOf(IllegalStateException.class);
    }

    /// A block open across an epoch's rotation keeps its values while blocks opened after it come and go.
    @Test
    void aBlockKeepsItsValuesWhileOthersComeAndGo() throws InterruptedException {
        try (final RowBlock held = new RowBlock("t", COLUMNS, 2)) {
            held.setLong(N, 0, 7L);
            held.setText(V, 0, "held");
            final long until = System.nanoTime() + 3L * BlockArenas.ROTATE_NANOS;
            while (System.nanoTime() - until < 0L) {
                try (final RowBlock other = new RowBlock("t", COLUMNS, 2)) {
                    other.setText(V, 0, "other");
                }
                Thread.sleep(5L);
            }
            assertThat(held.getLong(N, 0)).isEqualTo(7L);
            assertThat(held.textAt(V, 0)).isEqualTo("held");
        }
    }
}

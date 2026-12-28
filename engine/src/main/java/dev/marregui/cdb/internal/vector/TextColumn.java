package dev.marregui.cdb.internal.vector;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * The text values of one {@link Vector}, SYMBOL or VARCHAR: UTF-8 bytes (an unpaired surrogate as the 3 bytes of its
 * code unit) held as {@link VariableColumn} holds them, and for SYMBOL a dictionary key per value, with no bytes. The
 * first {@link #setSymbol} binds the column's one {@link SymbolDictionary}; a value of another dictionary, or one set
 * as text, is held as bytes with {@link Vector#NO_KEY}.
 * Order is {@link String#compareTo}'s: UTF-8 byte order is code point order, which differs from UTF-16 order only
 * between a char of U+E000 to U+FFFF and a supplementary char. The hash is {@link Hashing}'s of the bytes, or of the
 * bytes the dictionary's text would take.
 */
final class TextColumn extends VariableColumn {

    // a text set at this length or over is compared with the one before it and shares its bytes when they are equal, so
    // a function of a document that json_each repeats writes its answer once. A page of shorter ones takes at most
    // 4 MiB.
    private static final int REPEAT_BYTES = 4096;
    private static final ValueLayout.OfInt INT_LE = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    private SymbolDictionary dictionary;
    private int[] keys; // null for a column that takes no dictionary keys: VARCHAR, unless Vector.ofKeyed made it

    TextColumn(final int capacity, final boolean symbol) {
        this(capacity, symbol, false, false);
    }

    /** {@code full}: the per-value arrays sized for every value at once, for a column that is filled. */
    TextColumn(final int capacity, final boolean symbol, final boolean full, final boolean kept) {
        super(capacity, full, kept);
        if (symbol) {
            keys = new int[lengths.length];
            Arrays.fill(keys, Vector.NO_KEY);
        } else {
            keys = null;
        }
    }

    /** Empties the column for a refill: the bytes let go, the dictionary unbound, every value NULL, the arrays kept. */
    @Override
    void clear() {
        super.clear();
        dictionary = null;
        if (keys != null) {
            Arrays.fill(keys, Vector.NO_KEY);
        }
    }

    /**
     * What {@link #copy} of {@code n} values of {@code source}, another column, adds to {@link #writtenBytes}, when
     * value {@code last} of {@code source} was copied just before them; {@code last} is negative when none was.
     */
    long copyBytes(final TextColumn source, final int last, final int from, final int n) {
        final boolean keeps = keys != null && (dictionary == null || dictionary == source.dictionary);
        if (keeps && source.writtenBytes() == 0L) {
            return 0L;
        }
        long total = 0L;
        int before = last;
        for (int i = from, end = Math.min(from + n, source.lengths.length); i < end; i++) {
            final int key = source.keyAt(i);
            if (key == Vector.NO_KEY) {
                total += copyBytes(source, before, i);
            } else if (!keeps) {
                total += utf8Length(source.dictionary.valueOf(key));
            }
            before = i;
        }
        return total;
    }

    /**
     * No copy of {@code n} values of {@code source}, another column, adds more to {@link #writtenBytes}: known without
     * a look at them. {@link Long#MAX_VALUE} when they may be keys of a dictionary this column does not take.
     */
    long mostCopyBytes(final TextColumn source, final int n) {
        return source.dictionary == null || keys != null && (dictionary == null || dictionary == source.dictionary)
                ? (long) n * source.longestValue() : Long.MAX_VALUE;
    }

    /** The most bytes a copy of value {@code i} adds to another column: a dictionary's value counts, copied or not. */
    long mostBytes(final int i) {
        if (isNull(i)) {
            return 0L;
        }
        final int key = keyAt(i);
        // 3 bytes at most for a char in UTF-8
        return key == Vector.NO_KEY ? lengths[i] : 3L * dictionary.valueOf(key).length();
    }

    @Override
    void copy(final VariableColumn source, final int from, final int to) {
        final TextColumn texts = (TextColumn) source;
        final int key = texts.keyAt(from);
        if (texts == this) {
            super.copy(texts, from, to);
            if (keys != null) {
                keys[to] = key;
            }
        } else if (key != Vector.NO_KEY) {
            setSymbol(to, texts.dictionary, key);
        } else {
            super.copy(texts, from, to);
        }
    }

    @Override
    void copyWithin(final int from, final int to, final int n) {
        super.copyWithin(from, to, n);
        if (keys != null) {
            System.arraycopy(keys, from, keys, to, n);
        }
    }

    @Override
    void ensure(final int i) {
        super.ensure(i);
        if (keys != null && keys.length < lengths.length) {
            final int had = keys.length;
            keys = Arrays.copyOf(keys, lengths.length);
            Arrays.fill(keys, had, keys.length, Vector.NO_KEY);
        }
    }

    @Override
    int intsPerValue() {
        return keys == null ? 2 : 3;
    }

    /** Overwrites values {@code 0} to {@code n - 1} with a SYMBOL key past any dictionary, or a VARCHAR of no bytes. */
    @Override
    void poison(final int n) {
        super.poison(n);
        if (keys != null) {
            Arrays.fill(keys, 0, n, Integer.MAX_VALUE);
        }
    }

    @Override
    void setNull(final int i) {
        super.setNull(i);
        if (keys != null) {
            keys[i] = Vector.NO_KEY;
        }
    }

    @Override
    void swap(final int i, final int j) {
        super.swap(i, j);
        if (keys != null) {
            final int key = keys[i];
            keys[i] = keys[j];
            keys[j] = key;
        }
    }

    /**
     * Sets value {@code i} to {@code key} of {@code symbols}; held as the key when this is a SYMBOL column whose
     * dictionary is {@code symbols} or not yet bound (then it binds), else as the value's bytes.
     */
    void setSymbol(final int i, final SymbolDictionary symbols, final int key) {
        assert key >= 0 : "a dictionary key is never negative";
        if (keys != null && (dictionary == null || dictionary == symbols)) {
            ensure(i);
            dictionary = symbols;
            keys[i] = key;
            starts[i] = 0;
            lengths[i] = 0;
        } else {
            setText(i, symbols.valueOf(key));
        }
    }

    /** Sets value {@code i}; null sets NULL. */
    void setText(final int i, final String value) {
        setNull(i);
        if (value == null) {
            return;
        }
        final int length = utf8Length(value);
        if (length >= REPEAT_BYTES && i > 0 && lengths[i - 1] == length && textEquals(i - 1, value)) {
            copy(this, i - 1, i);
            repeated += length;
            return;
        }
        final int at = reserve(length);
        encode(value, bytes, at);
        starts[i] = at;
        lengths[i] = length;
    }

    /** {@link Vector#readSymbols}. */
    boolean readSymbols(
            final int at,
            final MemorySegment src,
            final long offset,
            final int n,
            final SymbolDictionary symbols,
            final int size
    ) {
        if (n <= 0) {
            return true;
        }
        final int lastRank = SymbolDictionary.lastRank(size);
        if (keys == null || dictionary != null && dictionary != symbols) {
            for (int k = 0; k < n; k++) {
                final int key = src.get(INT_LE, offset + (long) k * Integer.BYTES);
                if (SymbolDictionary.rank(key) > lastRank) {
                    return false;
                }
                if (key < 0) {
                    setNull(at + k);
                } else {
                    setSymbol(at + k, symbols, key);
                }
            }
            return true;
        }
        ensure(at + n - 1);
        dictionary = symbols;
        MemorySegment.copy(src, INT_LE, offset, keys, at, n);
        return settle(at, n, lastRank);
    }

    /** {@link Vector#readSymbols(int, ColumnSource, long, int, SymbolDictionary, int)}. */
    boolean readSymbols(
            final int at,
            final ColumnSource src,
            final long from,
            final int n,
            final SymbolDictionary symbols,
            final int size
    ) {
        if (n <= 0) {
            return true;
        }
        final int lastRank = SymbolDictionary.lastRank(size);
        if (keys == null || dictionary != null && dictionary != symbols) {
            final int[] read = new int[n];
            src.keys(from, n, read, 0);
            for (int k = 0; k < n; k++) {
                if (SymbolDictionary.rank(read[k]) > lastRank) {
                    return false;
                }
                if (read[k] < 0) {
                    setNull(at + k);
                } else {
                    setSymbol(at + k, symbols, read[k]);
                }
            }
            return true;
        }
        ensure(at + n - 1);
        dictionary = symbols;
        src.keys(from, n, keys, at);
        return settle(at, n, lastRank);
    }

    // values [at, at + n), whose keys were just written: held as keys, a negative one as NULL; false when one of them
    // ranks above lastRank
    private boolean settle(final int at, final int n, final int lastRank) {
        int most = Integer.MIN_VALUE;
        for (int i = at, end = at + n; i < end; i++) {
            final int key = keys[i];
            most = Math.max(most, SymbolDictionary.rank(key));
            final boolean isNull = key < 0;
            if (isNull) {
                keys[i] = Vector.NO_KEY;
            }
            starts[i] = 0;
            lengths[i] = isNull ? NULL_LENGTH : 0;
        }
        return most <= lastRank;
    }

    /** The dictionary of {@link #symbolKey}'s keys, null until the first keyed {@link #setSymbol}. */
    SymbolDictionary symbolDictionary() {
        return dictionary;
    }

    int symbolKey(final int i) {
        return keyAt(i);
    }

    /** The array holding value {@code i}'s UTF-8 bytes; null when it is NULL or held as a dictionary key. */
    byte[] utf8(final int i) {
        return isNull(i) || keyAt(i) != Vector.NO_KEY ? null : bytes;
    }

    /** The offset of value {@code i}'s bytes in {@link #utf8}. */
    int utf8Start(final int i) {
        return starts[i];
    }

    /** The length of value {@code i}'s bytes in {@link #utf8}. */
    int utf8Length(final int i) {
        return lengths[i];
    }

    /** Sets value {@code i} to a copy of the {@code length} UTF-8 bytes of {@code data} at {@code start}. */
    void setText(final int i, final byte[] data, final int start, final int length) {
        setNull(i);
        if (length >= REPEAT_BYTES && i > 0 && lengths[i - 1] == length
                && Arrays.equals(bytes, starts[i - 1], starts[i - 1] + length, data, start, start + length)) {
            copy(this, i - 1, i);
            repeated += length;
            return;
        }
        setBytes(i, data, start, length);
    }

    /** Value {@code i} as a String, null when NULL; decodes, so call it at output. */
    String textAt(final int i) {
        if (isNull(i)) {
            return null;
        }
        final int length = lengths[i];
        final int key = keyAt(i);
        if (key != Vector.NO_KEY) {
            return dictionary.valueOf(key);
        }
        // the one empty String, not a new one a value: whoever keeps it adds no heap
        return length == 0 ? "" : decodeString(bytes, starts[i], length);
    }

    /** The sign of {@link String#compareTo} of the non-NULL values {@code i} and {@code j} of {@code other}. */
    int textCompare(final int i, final TextColumn other, final int j) {
        final int a = keyAt(i);
        final int b = other.keyAt(j);
        if (a != Vector.NO_KEY && b != Vector.NO_KEY) {
            if (a == b && dictionary == other.dictionary) {
                return 0;
            }
            return Integer.signum(dictionary.valueOf(a).compareTo(other.dictionary.valueOf(b)));
        }
        if (a != Vector.NO_KEY) {
            return -compare(other.bytes, other.starts[j], other.lengths[j], dictionary.valueOf(a));
        }
        if (b != Vector.NO_KEY) {
            return compare(bytes, starts[i], lengths[i], other.dictionary.valueOf(b));
        }
        return compare(bytes, starts[i], lengths[i], other.bytes, other.starts[j], other.lengths[j]);
    }

    /** The sign of {@link String#compareTo} of the non-NULL value {@code i} and the non-null {@code value}. */
    int textCompare(final int i, final String value) {
        final int key = keyAt(i);
        if (key != Vector.NO_KEY) {
            return Integer.signum(dictionary.valueOf(key).compareTo(value));
        }
        return compare(bytes, starts[i], lengths[i], value);
    }

    /** True when the non-NULL values {@code i} and {@code j} of {@code other} are equal; by key in one dictionary. */
    boolean textEquals(final int i, final TextColumn other, final int j) {
        final int a = keyAt(i);
        final int b = other.keyAt(j);
        if (a != Vector.NO_KEY && b != Vector.NO_KEY) {
            return dictionary == other.dictionary ? a == b : dictionary.valueOf(a).equals(other.dictionary.valueOf(b));
        }
        if (a != Vector.NO_KEY) {
            return other.textEquals(j, dictionary.valueOf(a));
        }
        if (b != Vector.NO_KEY) {
            return textEquals(i, other.dictionary.valueOf(b));
        }
        final int length = lengths[i];
        final int start = starts[i];
        final int otherStart = other.starts[j];
        return length == other.lengths[j]
            && Arrays.equals(bytes, start, start + length, other.bytes, otherStart, otherStart + length);
    }

    /** True when the non-NULL value {@code i} equals the non-null {@code value}. */
    boolean textEquals(final int i, final String value) {
        final int key = keyAt(i);
        if (key != Vector.NO_KEY) {
            return dictionary.valueOf(key).equals(value);
        }
        // every UTF-16 char takes at least one UTF-8 byte, and at most three
        final int length = lengths[i];
        final int chars = value.length();
        return length >= chars && length <= 3L * chars && compare(bytes, starts[i], length, value) == 0;
    }

    /** The hash of the non-NULL value {@code i}, the same however the value is held; allocates nothing. */
    long textHash(final int i) {
        final int key = keyAt(i);
        return key == Vector.NO_KEY
            ? Hashing.text(bytes, starts[i], lengths[i])
            : dictionary.hashOf(key);
    }

    /** The sign of {@link String#compareTo} of two UTF-8 byte ranges, with a byte-wise fast path. */
    private static int compare(
        final byte[] a,
        final int aStart,
        final int aLength,
        final byte[] b,
        final int bStart,
        final int bLength
    ) {
        final int m = Arrays.mismatch(a, aStart, aStart + aLength, b, bStart, bStart + bLength);
        if (m < 0) {
            return 0;
        }
        if (m == aLength || m == bLength) {
            // a byte prefix is a char prefix: the shorter is smaller
            return m == aLength ? -1 : 1;
        }
        final int x = a[aStart + m] & 0xFF;
        final int y = b[bStart + m] & 0xFF;
        if (x < 0x80 && y < 0x80) {
            return x < y ? -1 : 1;
        }
        // the bytes before m are equal, so both code points that differ start at the same offset
        int p = m;
        while (p > 0 && (a[aStart + p] & 0xC0) == 0x80) {
            p--;
        }
        final int cx = decode(a, aStart + p);
        final int cy = decode(b, bStart + p);
        final int order = utf16Compare(cx, cy);
        if (order != 0) {
            return order;
        }
        // an unpaired high surrogate, three bytes, against the pair it starts
        return Character.isBmpCodePoint(cx)
            ? -pairAgainstUnpaired(cy, firstUnit(a, aStart + p + 3, aStart + aLength))
            : pairAgainstUnpaired(cx, firstUnit(b, bStart + p + 3, bStart + bLength));
    }

    /** The sign of {@link String#compareTo} of a UTF-8 byte range and {@code s}, with an ASCII fast path. */
    private static int compare(final byte[] a, final int start, final int length, final String s) {
        final int end = start + length;
        final int chars = s.length();
        int p = start;
        int q = 0;
        while (p < end && q < chars) {
            final int lead = a[p] & 0xFF;
            final char c = s.charAt(q);
            if (lead < 0x80 && c < 0x80) {
                if (lead != c) {
                    return lead < c ? -1 : 1;
                }
                p++;
                q++;
                continue;
            }
            final int x = decode(a, p);
            final int y = s.codePointAt(q);
            if (x != y) {
                final int order = utf16Compare(x, y);
                if (order != 0) {
                    return order;
                }
                return Character.isBmpCodePoint(x)
                    ? -pairAgainstUnpaired(y, firstUnit(a, p + 3, end))
                    : pairAgainstUnpaired(x, q + 1 < chars ? s.charAt(q + 1) : -1);
            }
            p += width(lead);
            q += Character.charCount(y);
        }
        return Integer.compare(p < end ? 1 : 0, q < chars ? 1 : 0);
    }

    // the bytes of an unpaired surrogate (0xED then 0xA0 to 0xBF) are not UTF-8, which the JDK's decoder replaces
    private static String decodeString(final byte[] a, final int start, final int length) {
        final int end = start + length;
        boolean surrogate = false;
        for (int p = start; p + 1 < end; p++) {
            if (a[p] == (byte) 0xED && (a[p + 1] & 0xFF) >= 0xA0) {
                surrogate = true;
                break;
            }
        }
        if (!surrogate) {
            return new String(a, start, length, StandardCharsets.UTF_8);
        }
        final StringBuilder out = new StringBuilder(length);
        for (int p = start; p < end; p += width(a[p] & 0xFF)) {
            out.appendCodePoint(decode(a, p));
        }
        return out.toString();
    }

    private static int decode(final byte[] a, final int p) {
        final int lead = a[p] & 0xFF;
        if (lead < 0x80) {
            return lead;
        }
        if (lead < 0xE0) {
            return (lead & 0x1F) << 6 | a[p + 1] & 0x3F;
        }
        if (lead < 0xF0) {
            return (lead & 0x0F) << 12 | (a[p + 1] & 0x3F) << 6 | a[p + 2] & 0x3F;
        }
        return (lead & 0x07) << 18 | (a[p + 1] & 0x3F) << 12 | (a[p + 2] & 0x3F) << 6 | a[p + 3] & 0x3F;
    }

    /**
     * Writes {@code value} as UTF-8, an unpaired surrogate as the three bytes of its code unit (as CESU-8 and WTF-8
     * do), so a value split inside a pair (a {@code substring}) keeps its chars and joins back whole.
     */
    private static void encode(final String value, final byte[] a, final int at) {
        final int chars = value.length();
        int p = at;
        for (int q = 0; q < chars; q++) {
            final char c = value.charAt(q);
            if (c < 0x80) {
                a[p++] = (byte) c;
            } else if (c < 0x800) {
                a[p++] = (byte) (0xC0 | c >> 6);
                a[p++] = (byte) (0x80 | c & 0x3F);
            } else if (Character.isSurrogate(c)) {
                if (startsPair(value, q)) {
                    final int cp = Character.toCodePoint(c, value.charAt(++q));
                    a[p++] = (byte) (0xF0 | cp >> 18);
                    a[p++] = (byte) (0x80 | cp >> 12 & 0x3F);
                    a[p++] = (byte) (0x80 | cp >> 6 & 0x3F);
                    a[p++] = (byte) (0x80 | cp & 0x3F);
                } else {
                    a[p++] = (byte) (0xE0 | c >> 12);
                    a[p++] = (byte) (0x80 | c >> 6 & 0x3F);
                    a[p++] = (byte) (0x80 | c & 0x3F);
                }
            } else {
                a[p++] = (byte) (0xE0 | c >> 12);
                a[p++] = (byte) (0x80 | c >> 6 & 0x3F);
                a[p++] = (byte) (0x80 | c & 0x3F);
            }
        }
    }

    /**
     * Compares code points {@code x != y} in UTF-16 order by their first units: a supplementary char's is a high
     * surrogate, which sorts before U+E000 to U+FFFF. 0 when they are equal, an unpaired high surrogate against a pair
     * it starts, which the unit after the unpaired one decides ({@link #pairAgainstUnpaired}).
     */
    private static int utf16Compare(final int x, final int y) {
        final boolean xSupplementary = !Character.isBmpCodePoint(x);
        if (xSupplementary == !Character.isBmpCodePoint(y)) {
            return x < y ? -1 : 1;
        }
        final int ux = xSupplementary ? Character.highSurrogate(x) : x;
        final int uy = xSupplementary ? y : Character.highSurrogate(y);
        return Integer.compare(ux, uy);
    }

    /**
     * The sign of supplementary code point {@code pair} against an unpaired high surrogate equal to its first unit and
     * followed by unit {@code next}, -1 at the end of its value: the pair's low unit against {@code next}. Never equal,
     * as a low surrogate written right after a high one is a pair.
     */
    private static int pairAgainstUnpaired(final int pair, final int next) {
        return next < Character.lowSurrogate(pair) ? 1 : -1;
    }

    /** The first UTF-16 unit of the code point at byte {@code p}, -1 at {@code end}. */
    private static int firstUnit(final byte[] a, final int p, final int end) {
        if (p >= end) {
            return -1;
        }
        final int cp = decode(a, p);
        return Character.isBmpCodePoint(cp) ? cp : Character.highSurrogate(cp);
    }

    /** True when chars {@code q} and {@code q + 1} of {@code value} are a surrogate pair. */
    static boolean startsPair(final String value, final int q) {
        return Character.isHighSurrogate(value.charAt(q))
            && q + 1 < value.length()
            && Character.isLowSurrogate(value.charAt(q + 1));
    }

    private static int utf8Length(final String value) {
        final int chars = value.length();
        int length = chars;
        for (int q = 0; q < chars; q++) {
            final char c = value.charAt(q);
            if (c >= 0x80) {
                if (c < 0x800) {
                    length += 1;
                } else if (Character.isSurrogate(c)) {
                    if (startsPair(value, q)) {
                        length += 2; // two chars, four bytes
                        q++;
                    } else {
                        length += 2; // an unpaired surrogate, three bytes
                    }
                } else {
                    length += 2;
                }
            }
        }
        return length;
    }

    private static int width(final int lead) {
        return lead < 0x80 ? 1 : lead < 0xE0 ? 2 : lead < 0xF0 ? 3 : 4;
    }

    private int keyAt(final int i) {
        return keys == null || i >= keys.length ? Vector.NO_KEY : keys[i];
    }
}

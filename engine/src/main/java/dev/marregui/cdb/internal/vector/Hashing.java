package dev.marregui.cdb.internal.vector;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.security.SecureRandom;

import org.jetbrains.annotations.TestOnly;

/**
 * The hash of the values a user writes, for every in-memory table keyed by them. A table of a power of two slots masks
 * the low bits, or keeps the low 32, so each of them depends on every bit of the value. Every hash starts from a seed
 * drawn once per process, so no set of values collides by design. A hash is therefore never stored, sent, or let decide
 * an order a user sees.
 */
public final class Hashing {

    /** The hash of a NULL text: no value's own by design, and equal to one only by chance. */
    public static final long NULL = 0L;

    private static final VarHandle LONG_LE =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final long SEED = drawSeed();
    // odd, so a product keeps every bit of the other factor
    private static final long MULTIPLIER = finish(SEED ^ 0x9E3779B97F4A7C15L) | 1L;

    private Hashing() {
    }

    /** The hash of a 64-bit value. */
    public static long of(final long value) {
        return finish(value ^ SEED);
    }

    /** The hash of a value of two 64-bit halves. */
    public static long of(final long high, final long low) {
        return combine(of(high), low);
    }

    /** The hash of a row whose values so far hash to {@code hash} and whose next is, or hashes to, {@code next}. */
    public static long combine(final long hash, final long next) {
        // folded before next joins it: a row of one value twice would else come to 0, whatever the value
        return fold(fold(hash) ^ next);
    }

    /** The hash of a value that hashes to {@code hash}, in group {@code group}. */
    public static long inGroup(final long hash, final int group) {
        return fold(hash ^ (long) group << Integer.SIZE);
    }

    /** The hash of the 64-bit value {@code value} in group {@code group}, for less work than by its own hash. */
    public static long ofInGroup(final long value, final int group) {
        return fold(fold(value ^ SEED) ^ group);
    }

    /** The seed: {@code -Dcdb.hash.seed} replays a printed one. */
    @TestOnly
    public static long seed() {
        return SEED;
    }

    /** The hash of a text by its UTF-8 bytes, an unpaired surrogate as the 3 bytes of its code unit. */
    static long text(final byte[] utf8, final int start, final int length) {
        long hash = SEED;
        int p = start;
        int left = length;
        while (left >= Long.BYTES) {
            hash = fold(hash ^ (long) LONG_LE.get(utf8, p));
            p += Long.BYTES;
            left -= Long.BYTES;
        }
        long word = 0L;
        if (left > 0 && utf8.length - p >= Long.BYTES) {
            // the bytes after the text, another value's, are masked out
            word = (long) LONG_LE.get(utf8, p) & -1L >>> Long.SIZE - Byte.SIZE * left;
        } else {
            for (int i = left - 1; i >= 0; i--) {
                word = word << Byte.SIZE | utf8[p + i] & 0xFFL;
            }
        }
        return finishText(hash, word, length);
    }

    /** The hash of a text, the one {@link Vector#textHash} gives an equal value however it is held. */
    public static long text(final String value) {
        final int chars = value.length();
        long hash = SEED;
        // the bytes not hashed yet, the first in the low bits
        long word = 0L;
        int bits = 0;
        int length = 0;
        for (int q = 0; q < chars; q++) {
            final char c = value.charAt(q);
            final long utf8;
            final int width;
            if (c < 0x80) {
                utf8 = c;
                width = 1;
            } else if (c < 0x800) {
                utf8 = 0xC0 | c >> 6 | (0x80 | c & 0x3F) << 8;
                width = 2;
            } else if (TextColumn.startsPair(value, q)) {
                final int cp = Character.toCodePoint(c, value.charAt(++q));
                utf8 = 0xF0L | cp >> 18 | (0x80L | cp >> 12 & 0x3F) << 8 | (0x80L | cp >> 6 & 0x3F) << 16
                        | (0x80L | cp & 0x3F) << 24;
                width = 4;
            } else {
                utf8 = 0xE0 | c >> 12 | (0x80 | c >> 6 & 0x3F) << 8 | (0x80 | c & 0x3F) << 16;
                width = 3;
            }
            word |= utf8 << bits;
            bits += Byte.SIZE * width;
            length += width;
            if (bits >= Long.SIZE) {
                hash = fold(hash ^ word);
                bits -= Long.SIZE;
                word = utf8 >>> Byte.SIZE * width - bits;
            }
        }
        return finishText(hash, word, length);
    }

    private static long drawSeed() {
        final Long seed = Long.getLong("cdb.hash.seed");
        return seed == null ? new SecureRandom().nextLong() : seed;
    }

    /** The murmur3 64-bit finaliser: one to one, each bit of the result from every bit of {@code value}. */
    private static long finish(final long value) {
        long h = value;
        h ^= h >>> 33;
        h *= 0xFF51AFD7ED558CCDL;
        h ^= h >>> 33;
        h *= 0xC4CEB9FE1A85EC53L;
        h ^= h >>> 33;
        return h;
    }

    // the length tells a text from the same one with zero bytes after it
    private static long finishText(final long hash, final long lastWord, final int length) {
        return fold(fold(hash ^ lastWord) ^ length);
    }

    /** The two halves of the 128-bit product with {@link #MULTIPLIER}, one over the other. */
    private static long fold(final long value) {
        // unsigned: the signed product of -x is that of x negated, and texts could be prepared to use it
        return value * MULTIPLIER ^ Math.unsignedMultiplyHigh(value, MULTIPLIER);
    }
}

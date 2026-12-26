package dev.marregui.cdb.internal.expr;

import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The BINARY functions, named as PostgreSQL's, with NULL where that fails: {@code encode} writes the bytes as hex or
 * base64 digits without a prefix, {@code decode} reads them, and a text that is not in that form is NULL;
 * {@code convert_from} reads the bytes as UTF-8, NULL where they are not, and {@code convert_to} gives a text's UTF-8.
 * The encoding is a constant, in either case.
 */
final class BinaryFns {

    private static final String BASE64 = "base64";
    private static final String HEX = "hex";
    private static final byte[] HEX_DIGITS = "0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
    // the largest array every JVM allocates
    private static final int MAX_BYTES = Integer.MAX_VALUE - 8;
    private static final String PREFIX = "\\x";
    private static final String UTF8 = "utf8";
    private static final String UTF_8 = "utf-8";

    private BinaryFns() {
    }

    /** The bytes of {@code args}, BINARY values all, one after the other; NULL adds none, as in a text's. */
    static VectorFn concat(final List<Bound> args, final long nowMicros) {
        final VectorFn[] parts = new VectorFn[args.size()];
        for (int j = 0; j < parts.length; j++) {
            parts[j] = Functions.compile(args.get(j), nowMicros);
        }
        final Vector[] evaluated = new Vector[parts.length];
        final Vector out = Vector.of(CdbType.BINARY, Page.CAPACITY);
        return page -> {
            for (int j = 0; j < parts.length; j++) {
                evaluated[j] = parts[j].eval(page);
            }
            out.clear();
            for (int i = 0, n = page.size; i < n; i++) {
                long length = 0L;
                for (final Vector part : evaluated) {
                    length += Math.max(0, part.binaryLength(i));
                }
                final byte[] joined = new byte[checked(length, "join")];
                int at = 0;
                for (final Vector part : evaluated) {
                    final byte[] value = part.arrayBytes(i);
                    if (value != null) {
                        System.arraycopy(value, 0, joined, at, value.length);
                        at += value.length;
                    }
                }
                out.setBinary(i, joined);
            }
            return out;
        };
    }

    static VectorFn convertFrom(final List<Bound> args, final CdbType type, final long nowMicros) {
        utf8(args.getLast(), "convert_from");
        final VectorFn source = Functions.compile(args.getFirst(), nowMicros);
        // a new decoder fails on malformed input where String would replace it
        final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder();
        final Vector out = Vector.of(CdbType.VARCHAR, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector in = source.eval(page);
            out.clear();
            for (int i = 0, n = page.size; i < n; i++) {
                final byte[] value = in.arrayBytes(i);
                if (value == null || !decodes(decoder, value)) {
                    out.setNull(i);
                } else {
                    out.setText(i, value, 0, value.length);
                }
            }
            return out;
        }, CdbType.VARCHAR, type);
    }

    static VectorFn convertTo(final List<Bound> args, final long nowMicros) {
        utf8(args.getLast(), "convert_to");
        final VectorFn source = Functions.compile(args.getFirst(), nowMicros);
        final Utf8Span text = new Utf8Span();
        final Vector out = Vector.of(CdbType.BINARY, Page.CAPACITY);
        return page -> {
            final Vector in = source.eval(page);
            out.clear();
            for (int i = 0, n = page.size; i < n; i++) {
                if (text.of(in, i)) {
                    out.setBytes(i, MemorySegment.ofArray(text.bytes), text.from, text.to - text.from);
                } else {
                    out.setNull(i);
                }
            }
            return out;
        };
    }

    static VectorFn decode(final List<Bound> args, final long nowMicros) {
        final boolean hex = isHex(args.getLast(), "decode");
        final VectorFn source = Functions.compile(args.getFirst(), nowMicros);
        final Vector out = Vector.of(CdbType.BINARY, Page.CAPACITY);
        return page -> {
            final Vector in = source.eval(page);
            out.clear();
            for (int i = 0, n = page.size; i < n; i++) {
                final String text = in.textAt(i);
                out.setBinary(i, text == null ? null : hex ? hexBytes(text, 0) : base64Bytes(text));
            }
            return out;
        };
    }

    static VectorFn encode(final List<Bound> args, final CdbType type, final long nowMicros) {
        final boolean hex = isHex(args.getLast(), "encode");
        final VectorFn source = Functions.compile(args.getFirst(), nowMicros);
        final Vector out = Vector.of(CdbType.VARCHAR, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector in = source.eval(page);
            out.clear();
            for (int i = 0, n = page.size; i < n; i++) {
                final byte[] value = in.arrayBytes(i);
                if (value == null) {
                    out.setNull(i);
                    continue;
                }
                final byte[] digits = hex ? hexDigits(value, "") : base64Digits(value);
                out.setText(i, digits, 0, digits.length);
            }
            return out;
        }, CdbType.VARCHAR, type);
    }

    /**
     * Sets value {@code i} of {@code out} to the bytes {@code text} writes as {@link #text} does, in digits of either
     * case; false, and NULL, for any other text.
     */
    static boolean read(final String text, final Vector out, final int i) {
        final byte[] value = text.startsWith(PREFIX) ? hexBytes(text, PREFIX.length()) : null;
        out.setBinary(i, value);
        return value != null;
    }

    /** The non-NULL BINARY value {@code i} as PostgreSQL writes it, {@code \xdead}. */
    static String text(final Vector in, final int i) {
        return new String(hexDigits(in.arrayBytes(i), PREFIX), StandardCharsets.US_ASCII);
    }

    /** Sets value {@code i} of {@code out}, a text vector, to {@link #text} of that value of {@code in}. */
    static void write(final Vector in, final Vector out, final int i) {
        if (in.isNull(i)) {
            out.setNull(i);
            return;
        }
        final byte[] digits = hexDigits(in.arrayBytes(i), PREFIX);
        out.setText(i, digits, 0, digits.length);
    }

    /** The bytes of a padded base64 text (RFC 4648, section 4), null when it is none. */
    private static byte[] base64Bytes(final String text) {
        // the decoder takes a text without its padding
        if ((text.length() & 3) != 0) {
            return null;
        }
        try {
            return Base64.getDecoder().decode(text);
        } catch (final IllegalArgumentException _) {
            return null;
        }
    }

    private static byte[] base64Digits(final byte[] value) {
        checked((value.length + 2L) / 3L * 4L, "write as base64");
        return Base64.getEncoder().encode(value);
    }

    /** {@code length}, which an operation on a BINARY value would take in bytes, when an array can have it. */
    private static int checked(final long length, final String operation) {
        if (length > MAX_BYTES) {
            throw new CdbException("cannot " + operation + " a BINARY value past the size limit [bytes=" + length
                    + ", limit=" + MAX_BYTES + ']', -1);
        }
        return (int) length;
    }

    private static boolean decodes(final CharsetDecoder decoder, final byte[] value) {
        try {
            decoder.decode(ByteBuffer.wrap(value));
            return true;
        } catch (final CharacterCodingException _) {
            return false;
        }
    }

    /** The bytes the hex digits of {@code text} from {@code start} write, null when they are no pairs of digits. */
    private static byte[] hexBytes(final String text, final int start) {
        final int digits = text.length() - start;
        if ((digits & 1) != 0) {
            return null;
        }
        final byte[] value = new byte[digits >> 1];
        for (int k = 0; k < value.length; k++) {
            final char high = text.charAt(start + 2 * k);
            final char low = text.charAt(start + 2 * k + 1);
            if (!HexFormat.isHexDigit(high) || !HexFormat.isHexDigit(low)) {
                return null;
            }
            value[k] = (byte) (HexFormat.fromHexDigit(high) << 4 | HexFormat.fromHexDigit(low));
        }
        return value;
    }

    /** {@code prefix}, in ASCII, then two digits for each byte of {@code value}. */
    private static byte[] hexDigits(final byte[] value, final String prefix) {
        final byte[] start = prefix.getBytes(StandardCharsets.US_ASCII);
        final byte[] digits = Arrays.copyOf(start, checked(start.length + 2L * value.length, "write as hex"));
        int at = start.length;
        for (final byte b : value) {
            digits[at++] = HEX_DIGITS[b >> 4 & 0xf];
            digits[at++] = HEX_DIGITS[b & 0xf];
        }
        return digits;
    }

    /** True for {@code hex}, false for {@code base64}, an error for any other encoding. */
    private static boolean isHex(final Bound encoding, final String function) {
        final String name = Functions.constantText(encoding, function);
        if (!HEX.equalsIgnoreCase(name) && !BASE64.equalsIgnoreCase(name)) {
            throw unknown(function, name, "hex, base64");
        }
        return HEX.equalsIgnoreCase(name);
    }

    private static CdbException unknown(final String function, final String encoding, final String known) {
        return new CdbException("unknown " + function + " encoding, use one of: " + known + " [encoding=" + encoding
                + ']', -1);
    }

    private static void utf8(final Bound encoding, final String function) {
        final String name = Functions.constantText(encoding, function);
        if (!UTF8.equalsIgnoreCase(name) && !UTF_8.equalsIgnoreCase(name)) {
            throw unknown(function, name, "UTF8");
        }
    }
}

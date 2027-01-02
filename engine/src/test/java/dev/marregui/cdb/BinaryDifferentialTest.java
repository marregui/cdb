package dev.marregui.cdb;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Random;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.internal.exec.ReferenceCursors;

import static org.assertj.core.api.Assertions.assertThat;

/// The functions of BINARY values over random rows of a stored table, each beside what plain Java makes of the same
/// bytes and texts.
class BinaryDifferentialTest {

    /// Four groups of digits, the last one padded where it is short (RFC 4648, section 4).
    private static final Pattern BASE64 = Pattern.compile(
            "(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?");
    private static final Pattern HEX = Pattern.compile("(?:[0-9a-fA-F]{2})*");
    /// More rows than a page holds, so a function's vectors are used again.
    private static final int ROWS = 5_000;
    /// One character of each length UTF-8 has, and a NUL.
    private static final String[] CHARACTERS = {"\0", "a", "\u00e9", "\u20ac", "\ud83d\ude00"};

    /// `length`, `=`, `<>`, `encode`, `decode`, `convert_from`, `convert_to` and the casts answer as Java does, for
    /// NULL, no bytes, any bytes, bytes that are text, and texts that are nearly hex or base64.
    @Test
    void functionsAnswerAsJavaDoes(@TempDir final Path root) {
        final Random random = ReferenceCursors.random("functionsAnswerAsJavaDoes");
        final byte[][] left = new byte[ROWS][];
        final byte[][] right = new byte[ROWS][];
        final String[] texts = new String[ROWS];
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, a BINARY, b BINARY, s VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
            try (final CdbAppender appender = cdb.appender()) {
                for (int i = 0; i < ROWS; i++) {
                    left[i] = value(random);
                    right[i] = random.nextInt(3) == 0 ? left[i] : value(random);
                    texts[i] = text(random);
                    appender.table("t").binaryColumn("a", left[i]).binaryColumn("b", right[i])
                            .stringColumn("s", texts[i]).at(i);
                }
            }
            final CdbResult rows = cdb.run("SELECT a, length(a), a = b, a <> b, encode(a, 'hex'), encode(a, 'base64'), "
                    + "convert_from(a, 'UTF8'), a::VARCHAR, decode(s, 'hex'), decode(s, 'base64'), "
                    + "convert_to(s, 'UTF8'), s::BINARY, ('\\x' || s)::BINARY FROM t ORDER BY ts");
            assertThat(rows.rowCount()).isEqualTo(ROWS);
            for (int i = 0; i < ROWS; i++) {
                assertBytes(rows, i, left[i], right[i]);
                assertTexts(rows, i, texts[i]);
            }
        }
    }

    private static void assertBytes(final CdbResult rows, final int row, final byte[] a, final byte[] b) {
        assertThat(rows.getBinary(row, 0)).as("a, row %d", row).isEqualTo(a);
        assertThat(rows.isNull(row, 1)).as("no length, row %d", row).isEqualTo(a == null);
        if (a != null) {
            assertThat(rows.getLong(row, 1)).as("length, row %d", row).isEqualTo(a.length);
        }
        if (a != null && b != null) {
            assertThat(rows.getBoolean(row, 2)).as("=, row %d", row).isEqualTo(Arrays.equals(a, b));
            assertThat(rows.getBoolean(row, 3)).as("<>, row %d", row).isEqualTo(!Arrays.equals(a, b));
        }
        final String hex = a == null ? null : HexFormat.of().formatHex(a);
        assertText(rows, row, 4, hex);
        assertText(rows, row, 5, a == null ? null : Base64.getEncoder().encodeToString(a));
        // String replaces what is not UTF-8, so other bytes come back
        final String utf8 = a == null ? null : new String(a, StandardCharsets.UTF_8);
        assertText(rows, row, 6, a == null || !Arrays.equals(utf8.getBytes(StandardCharsets.UTF_8), a) ? null : utf8);
        assertText(rows, row, 7, a == null ? null : "\\x" + hex);
    }

    private static void assertText(final CdbResult rows, final int row, final int column, final String expected) {
        assertThat(rows.isNull(row, column) ? null : rows.getText(row, column)).as("column %d, row %d", column, row)
                .isEqualTo(expected);
    }

    private static void assertTexts(final CdbResult rows, final int row, final String s) {
        final byte[] hex = s != null && HEX.matcher(s).matches() ? HexFormat.of().parseHex(s) : null;
        assertThat(rows.getBinary(row, 8)).as("hex of '%s'", s).isEqualTo(hex);
        assertThat(rows.getBinary(row, 9)).as("base64 of '%s'", s)
                .isEqualTo(s != null && BASE64.matcher(s).matches() ? Base64.getDecoder().decode(s) : null);
        assertThat(rows.getBinary(row, 10)).as("bytes of '%s'", s)
                .isEqualTo(s == null ? null : s.getBytes(StandardCharsets.UTF_8));
        assertThat(rows.getBinary(row, 11)).as("cast of '%s'", s)
                .isEqualTo(s != null && s.startsWith("\\x") && HEX.matcher(s.substring(2)).matches()
                        ? HexFormat.of().parseHex(s, 2, s.length()) : null);
        assertThat(rows.getBinary(row, 12)).as("cast of '\\x%s'", s).isEqualTo(hex);
    }

    private static byte[] bytes(final Random random) {
        final byte[] bytes = new byte[random.nextInt(12)];
        random.nextBytes(bytes);
        return bytes;
    }

    private static String characters(final Random random) {
        final StringBuilder text = new StringBuilder();
        for (int i = random.nextInt(6); i > 0; i--) {
            text.append(CHARACTERS[random.nextInt(CHARACTERS.length)]);
        }
        return text.toString();
    }

    /// NULL, or a text in one of the encodings or in none, one in three with a character written over.
    private static String text(final Random random) {
        final String text = switch (random.nextInt(6)) {
            case 0 -> null;
            case 1 -> characters(random);
            case 2 -> HexFormat.of().formatHex(bytes(random));
            case 3 -> HexFormat.of().withUpperCase().formatHex(bytes(random));
            case 4 -> "\\x" + HexFormat.of().formatHex(bytes(random));
            default -> Base64.getEncoder().encodeToString(bytes(random));
        };
        if (text == null || text.isEmpty() || random.nextInt(3) != 0) {
            return text;
        }
        final StringBuilder changed = new StringBuilder(text);
        final int at = random.nextInt(text.length());
        if (Character.isSurrogate(text.charAt(at))) {
            return text;
        }
        if (random.nextBoolean()) {
            changed.deleteCharAt(at);
        } else {
            changed.setCharAt(at, "=g/+ -_\nX".charAt(random.nextInt(9)));
        }
        return changed.toString();
    }

    /// NULL, any bytes, or the bytes of a text, one in three with one of them written over.
    private static byte[] value(final Random random) {
        if (random.nextInt(6) == 0) {
            return null;
        }
        if (random.nextBoolean()) {
            return bytes(random);
        }
        final byte[] value = characters(random).getBytes(StandardCharsets.UTF_8);
        if (value.length > 0 && random.nextInt(3) == 0) {
            value[random.nextInt(value.length)] = (byte) random.nextInt(256);
        }
        return value;
    }
}

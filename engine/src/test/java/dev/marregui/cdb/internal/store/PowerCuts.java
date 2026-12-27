package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.stream.Stream;

/// What the power-cut tests share beside [DiskModel]: the answer a cut point falls after, an image's fingerprint, the
/// seeds of the adversarial images and the difference a failed check reports.
final class PowerCuts {

    private PowerCuts() {
    }

    /// The last answer given by operation `k`; `answeredAt.get(j)` is the number of operations recorded once answer
    /// `j` returned.
    static int answered(final List<Integer> answeredAt, final int k) {
        int j = 0;
        while (j + 1 < answeredAt.size() && answeredAt.get(j + 1) <= k) {
            j++;
        }
        return j;
    }

    /// Deletes `path` and everything under it.
    static void delete(final Path path) throws IOException {
        final List<Path> paths;
        try (final Stream<Path> walk = Files.walk(path)) {
            paths = walk.sorted(Comparator.reverseOrder()).toList();
        }
        for (final Path each : paths) {
            Files.delete(each);
        }
    }

    /// The first difference from each allowed state, for a failure message. A state maps each table to its definition
    /// followed by its rows.
    static String difference(final Map<String, List<String>> actual, final List<Map<String, List<String>>> allowed) {
        final List<String> differences = new ArrayList<>();
        for (final Map<String, List<String>> expected : allowed) {
            differences.add(firstDifference(actual, expected));
        }
        return String.join("; or ", differences);
    }

    /// A hash of the image's names, kinds and bytes.
    static String fingerprint(final SortedMap<String, byte[]> image) {
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("cannot hash an image [algorithm=SHA-256]", e);
        }
        for (final Map.Entry<String, byte[]> entry : image.entrySet()) {
            final byte[] bytes = entry.getValue();
            digest.update((entry.getKey() + (bytes == null ? "/" : ":" + bytes.length) + '\n')
                    .getBytes(StandardCharsets.UTF_8));
            if (bytes != null) {
                digest.update(bytes);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /// SplitMix64's finaliser: neighbouring inputs give unrelated seeds, so each cut's mix of unforced writes differs
    /// (`java.util.Random`'s first draws barely move between seeds that differ by a few).
    static long mix(final long x) {
        long z = x + 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    private static String firstDifference(final Map<String, List<String>> actual,
            final Map<String, List<String>> expected) {
        for (final Map.Entry<String, List<String>> table : expected.entrySet()) {
            final List<String> found = actual.get(table.getKey());
            if (found == null) {
                return "table " + table.getKey() + " missing";
            }
            final List<String> wanted = table.getValue();
            if (!found.getFirst().equals(wanted.getFirst())) {
                return "table " + table.getKey() + " reads [" + found.getFirst() + "], expected [" + wanted.getFirst()
                        + ']';
            }
            if (found.size() != wanted.size()) {
                return "table " + table.getKey() + " has " + (found.size() - 1) + " rows, expected "
                        + (wanted.size() - 1);
            }
            for (int i = 1; i < wanted.size(); i++) {
                if (!found.get(i).equals(wanted.get(i))) {
                    return "table " + table.getKey() + " row " + i + " reads [" + found.get(i) + "], expected ["
                            + wanted.get(i) + ']';
                }
            }
        }
        for (final String table : actual.keySet()) {
            if (!expected.containsKey(table)) {
                return "table " + table + " not expected";
            }
        }
        return "no difference";
    }
}

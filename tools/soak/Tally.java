import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The rows of one source: how many, and a checksum that does not depend on their order. A row missing, added, stored
 * twice or changed in any column gives another tally.
 */
final class Tally {

    private static final long FNV_OFFSET = 0xCBF29CE484222325L;
    private static final long FNV_PRIME = 0x100000001B3L;

    private long checksum;
    private long rows;

    @Override
    public String toString() {
        return rows + " rows (" + checksum() + ")";
    }

    /** Counts {@code values}, a row of {@code table}, under its source in {@code tallies}. */
    static void add(final Map<String, Tally> tallies, final Plan.Table table, final String[] values) {
        final int source = table.columns.indexOf(new Plan.Column(table.sourceColumn, Plan.Kind.SYMBOL));
        final Tally tally = tallies.computeIfAbsent(values[source], _ -> new Tally());
        tally.rows++;
        tally.checksum += hash(table.columns, values);
    }

    /** What differs between two maps of tallies, one short line; empty when nothing does. */
    static String difference(final Map<String, Tally> expected, final Map<String, Tally> actual) {
        final Map<String, String> differences = new TreeMap<>();
        final Tally none = new Tally();
        for (final Map.Entry<String, Tally> entry : expected.entrySet()) {
            final Tally held = actual.getOrDefault(entry.getKey(), none);
            if (!entry.getValue().same(held)) {
                differences.put(entry.getKey(), entry.getKey() + " sent " + entry.getValue() + ", holds " + held);
            }
        }
        for (final Map.Entry<String, Tally> entry : actual.entrySet()) {
            if (!expected.containsKey(entry.getKey())) {
                differences.put(entry.getKey(), entry.getKey() + " sent nothing, holds " + entry.getValue());
            }
        }
        return String.join("; ", differences.values());
    }

    /** A 64-bit hash of a row's values: FNV-1a, then a mix so that a sum of hashes keeps the high bits busy. */
    static long hash(final List<Plan.Column> columns, final String[] values) {
        long hash = FNV_OFFSET;
        for (int c = 0; c < values.length; c++) {
            // the server may write a number's text another way: 7.0 and 7 are one value
            final String text = columns.get(c).kind() == Plan.Kind.DOUBLE
                    ? Double.toString(Double.parseDouble(values[c])) : values[c];
            for (final byte b : text.getBytes(StandardCharsets.UTF_8)) {
                hash = (hash ^ b & 0xFF) * FNV_PRIME;
            }
            hash = (hash ^ '\n') * FNV_PRIME;
        }
        hash = (hash ^ hash >>> 33) * 0xFF51AFD7ED558CCDL;
        return hash ^ hash >>> 33;
    }

    /** The tallies of every source in one. */
    static Tally total(final Map<String, Tally> tallies) {
        final Tally total = new Tally();
        for (final Tally tally : tallies.values()) {
            total.rows += tally.rows;
            total.checksum += tally.checksum;
        }
        return total;
    }

    String checksum() {
        return "%016x".formatted(checksum);
    }

    long rows() {
        return rows;
    }

    boolean same(final Tally other) {
        return rows == other.rows && checksum == other.checksum;
    }
}

package dev.marregui.cdb;

import java.util.List;
import java.util.UUID;
import java.util.random.RandomGenerator;

import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.vector.Vector;

/// UUIDs a test draws: the ones where a half is at the edge of its sign, NULL's own pattern, and random ones.
public final class UuidSamples {

    /// The UUID whose two halves are NULL's: it reads back as NULL.
    public static final UUID NULL = new UUID(Uuids.NULL_HALF, Uuids.NULL_HALF);
    public static final UUID NIL = new UUID(0L, 0L);
    public static final UUID MAX = new UUID(-1L, -1L);

    /// Ordinary UUIDs in the order of their text. Several have one half of NULL's, or differ in one half only.
    public static final List<UUID> SORTED = List.of(
            NIL,
            new UUID(0L, 1L),
            new UUID(0L, Long.MAX_VALUE),
            new UUID(0L, Long.MIN_VALUE),
            new UUID(0L, -1L),
            new UUID(1L, 0L),
            new UUID(Long.MAX_VALUE, -1L),
            new UUID(Long.MIN_VALUE, 0L),
            new UUID(Long.MIN_VALUE, Long.MAX_VALUE),
            new UUID(Long.MIN_VALUE, Long.MIN_VALUE + 1),
            new UUID(-1L, Long.MIN_VALUE),
            MAX);

    private UuidSamples() {
    }

    /// Row `row` of a UUID vector, null for NULL.
    public static UUID at(final Vector vector, final int row) {
        return vector.isNull(row) ? null : new UUID(vector.uuidHigh(row), vector.uuidLow(row));
    }

    /// NULL's pattern, one of [#SORTED], or a random UUID.
    public static UUID next(final RandomGenerator random) {
        return switch (random.nextInt(6)) {
            case 0 -> NULL;
            case 1, 2, 3 -> SORTED.get(random.nextInt(SORTED.size()));
            default -> new UUID(random.nextLong(), random.nextLong());
        };
    }

    /// Writes `value` into column `column` of the row `writer` is at.
    public static void put(final TableWriter writer, final int column, final UUID value) {
        writer.putUuid(column, value.getMostSignificantBits(), value.getLeastSignificantBits());
    }

    /// Writes `value` into row `row` of a UUID vector.
    public static void set(final Vector vector, final int row, final UUID value) {
        vector.setUuid(row, value.getMostSignificantBits(), value.getLeastSignificantBits());
    }

    /// What a query returns for `value`: null for NULL's pattern.
    public static UUID stored(final UUID value) {
        return NULL.equals(value) ? null : value;
    }
}

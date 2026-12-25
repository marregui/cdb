package dev.marregui.cdb.internal.store.partition;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import dev.marregui.cdb.internal.vector.Field;

/**
 * What an external file holds.
 *
 * @param fields         the columns cdb reads, in the file's order
 * @param unreadable     the other columns by name, each with its type as the file states it
 * @param timestampIndex the field the rows are in ascending order of, as an archived partition states it, or -1
 * @param firstKey       that field's smallest value, {@link Long#MIN_VALUE} when the file does not state it
 * @param lastKey        that field's largest value, {@link Long#MAX_VALUE} when the file does not state it
 */
public record ExternalSchema(
        List<Field> fields,
        Map<String, String> unreadable,
        int timestampIndex,
        long firstKey,
        long lastKey
) {

    /** A copy of both collections, {@code unreadable} in its own order. */
    public ExternalSchema {
        fields = List.copyOf(fields);
        unreadable = Collections.unmodifiableMap(new LinkedHashMap<>(unreadable));
    }
}

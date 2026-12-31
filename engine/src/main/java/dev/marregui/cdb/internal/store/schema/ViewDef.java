package dev.marregui.cdb.internal.store.schema;

import java.util.List;
import java.util.Objects;

/**
 * What makes a table a materialised view: its query's text, when it is refreshed, and the tables it reads, at least
 * one, as no change would ever reach a view of none. {@code nullBooleans} tells that a BOOLEAN of its query can be
 * NULL, or that one added to a table later could be, in rows the query compares whole. Without it none could when the
 * view was made, or an earlier release made the view, whose query then takes false for NULL.
 */
public record ViewDef(String query, RefreshPolicy refresh, List<ViewInput> inputs, boolean nullBooleans) {

    /** A view whose query computes no BOOLEAN that can be NULL. */
    public ViewDef(final String query, final RefreshPolicy refresh, final List<ViewInput> inputs) {
        this(query, refresh, inputs, false);
    }

    public ViewDef {
        Objects.requireNonNull(query, "query");
        Objects.requireNonNull(refresh, "refresh");
        inputs = List.copyOf(inputs);
        if (inputs.isEmpty()) {
            throw new IllegalArgumentException("refuse materialized view of no table [query=" + query + ']');
        }
    }
}

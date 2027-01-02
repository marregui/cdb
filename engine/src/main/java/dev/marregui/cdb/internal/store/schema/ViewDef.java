package dev.marregui.cdb.internal.store.schema;

import java.util.List;
import java.util.Objects;

/**
 * What makes a table a materialised view: its query's text, when it is refreshed, and the tables it reads, at least
 * one, as no change would ever reach a view of none. {@code nullBooleans} tells that the releases up to 1.16 would
 * answer its query otherwise: a BOOLEAN of it can be NULL, or one added to a table later could be, in rows the query
 * compares whole; or it has a comparison, a search, a sum or a cast that they answered in another way. Without it no
 * answer differs, or an earlier release made the view, whose query then keeps the answers of that release.
 */
public record ViewDef(String query, RefreshPolicy refresh, List<ViewInput> inputs, boolean nullBooleans) {

    /** A view whose query every release answers alike, or that an earlier release made. */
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

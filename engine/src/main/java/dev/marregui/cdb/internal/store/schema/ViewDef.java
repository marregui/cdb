package dev.marregui.cdb.internal.store.schema;

import java.util.List;
import java.util.Objects;

/**
 * What makes a table a materialised view: its query's text, when it is refreshed, and the tables it reads, at least
 * one, as no change would ever reach a view of none.
 */
public record ViewDef(String query, RefreshPolicy refresh, List<ViewInput> inputs) {

    public ViewDef {
        Objects.requireNonNull(query, "query");
        Objects.requireNonNull(refresh, "refresh");
        inputs = List.copyOf(inputs);
        if (inputs.isEmpty()) {
            throw new IllegalArgumentException("refuse materialized view of no table [query=" + query + ']');
        }
    }
}

package dev.marregui.cdb.internal.store.schema;

import java.util.List;

/** What makes a table a materialised view: its query's text, when it is refreshed, and the tables it reads. */
public record ViewDef(String query, RefreshPolicy refresh, List<ViewInput> inputs) {

    public ViewDef {
        inputs = List.copyOf(inputs);
    }
}

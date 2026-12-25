package dev.marregui.cdb.internal.store.schema;

import dev.marregui.cdb.internal.json.JsonPath;

/**
 * How a generated column gets its value: the lookup of {@code path} in the JSON column {@code source} of the same
 * table, {@code asText} as {@code json_extract} gives it, else as {@code json_extract_json} does, converted to the
 * column's type as {@code CAST} converts it.
 */
public record Generated(String source, JsonPath path, boolean asText) {

    /**
     * The {@code GENERATED} clause of the column, {@link #source} written as {@code name}: in quotes where a statement
     * needs them.
     */
    public String clause(final String name) {
        return "GENERATED ALWAYS AS (" + (asText ? "json_extract(" : "json_extract_json(") + name + ", '"
                + path.text().replace("'", "''") + "')) STORED";
    }
}

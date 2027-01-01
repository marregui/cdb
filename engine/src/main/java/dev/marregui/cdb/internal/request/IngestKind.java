package dev.marregui.cdb.internal.request;

/** The kind of a server ingest body, which decides how its rows meet the store. */
public enum IngestKind {

    /** Line protocol: a table the body creates gets a TIMESTAMP designated column. */
    ILP,

    /** Line protocol sent with {@code precision=n}: a table the body creates gets a TIMESTAMP_NS designated column. */
    ILP_NANOS,

    /** JSON lines: a text field may fill a TIMESTAMP_NS column, read by the body's timestamp text reader. */
    JSON
}

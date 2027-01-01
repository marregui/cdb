package dev.marregui.cdb.server;

/**
 * Why a request is answered 503. The answer names it in the header {@link #HEADER}, so that a client decides what to do
 * without reading the error's text, which is for people and may change.
 */
enum Unavailable {
    /** The body waited in vain for its share of the memory that the bodies being read hold together. */
    BODY_MEMORY("body-memory"),
    /** The rows a read must see are not applied yet, and it waited its time for them. */
    NOT_APPLIED("not-applied"),
    /** The other queries hold the memory this one needs. */
    QUERY_MEMORY("query-memory"),
    /** The server was stopping: it cancelled the query, or gave the stream no place. */
    STOPPING("stopping"),
    /** The store is closed: only {@code /ready} answers it. */
    STORE("store"),
    /** As many Arrow streams run as the server allows. */
    STREAMS("streams");

    static final String HEADER = "Cdb-Unavailable";

    final String headerValue;

    Unavailable(final String headerValue) {
        this.headerValue = headerValue;
    }
}

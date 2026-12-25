package dev.marregui.cdb.internal.server.ingest;

import dev.marregui.cdb.CdbAppender;

/** Carries both timestamp encodings, whether the client supplied the row time, and JSON arrays until replay. */
interface IngestTimestampSink extends CdbAppender {

    /** As below, for a row time the client supplied. */
    static void endRow(final CdbAppender sink, final long micros, final long nanos) {
        endRow(sink, micros, nanos, true);
    }

    /**
     * Ends {@code sink}'s row. A sink that is not an {@code IngestTimestampSink} gets only {@code at(micros)}:
     * {@code nanos} and {@code explicitTimestamp} do not reach it, and micros out of range reach it as NULL.
     */
    static void endRow(
            final CdbAppender sink,
            final long micros,
            final long nanos,
            final boolean explicitTimestamp
    ) {
        if (sink instanceof final IngestTimestampSink ingest) {
            ingest.endRow(micros, nanos, explicitTimestamp);
        } else {
            sink.at(micros);
        }
    }

    /** Adds the JSON array {@code text}; a sink that is not an {@code IngestTimestampSink} gets it as a text. */
    static void jsonArrayColumn(final CdbAppender sink, final String column, final String text) {
        if (sink instanceof final IngestTimestampSink ingest) {
            ingest.jsonArrayColumn(column, text);
        } else {
            sink.stringColumn(column, text);
        }
    }

    /** An unrepresentable encoding is {@link Long#MIN_VALUE}. */
    void endRow(long micros, long nanos, boolean explicitTimestamp);

    /** A field whose column decides what it is: the elements in an array column, the text in any other. */
    void jsonArrayColumn(String column, String text);
}

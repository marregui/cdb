package dev.marregui.cdb.internal.entry;

import java.util.function.ToLongFunction;

import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.internal.exec.InsertRunner;
import dev.marregui.cdb.internal.request.IngestKind;
import dev.marregui.cdb.internal.store.Store;

/** What a server's ingest asks of an appender beside what {@link CdbAppender} offers every program. */
public final class IngestRows {

    /** The longest a durable write waits for its force after its commit, as a durable INSERT does. */
    public static final long DURABLE_WAIT_MILLIS = InsertRunner.DURABLE_WAIT_MILLIS;

    private IngestRows() {
    }

    /** See {@link Store#appendIngestRow}. */
    public static void append(
            final CdbAppender appender,
            final long micros,
            final long nanos,
            final boolean explicitTimestamp,
            final IngestKind kind,
            final ToLongFunction<String> timestampText
    ) {
        Store.appendIngestRow(appender, micros, nanos, explicitTimestamp, kind, timestampText);
    }

    /** See {@link Store#ingestJsonArray}. */
    public static void jsonArray(final CdbAppender appender, final String column, final String text) {
        Store.ingestJsonArray(appender, column, text);
    }

    /** See {@link Store#ingestText}. */
    public static void text(final CdbAppender appender, final String column, final String text) {
        Store.ingestText(appender, column, text);
    }
}

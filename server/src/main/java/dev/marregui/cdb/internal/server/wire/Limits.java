package dev.marregui.cdb.internal.server.wire;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.sql.Ast;
import dev.marregui.cdb.internal.sql.Parser;

/**
 * The bounds both listeners apply to a client's work. None is measured: each is set an order of magnitude past what
 * comando's and the kit's own requests take (a metrics batch is under 1 MiB, a report query under a second and under
 * 100,000 rows), so that only a runaway or hostile request meets one.
 */
public final class Limits {

    /** Not measured: the kit's clients send one request at a time per process; a few dozen run at once at most. */
    public static final int MAX_REQUESTS = 64;
    /**
     * Arrow streams at once, apart from {@link #MAX_REQUESTS}: a stream lasts as long as its client reads, so it may
     * not keep the other requests out. Each holds the page it sends, a batch of about 1 MiB made of it and at most
     * 2 MiB of pages ahead of its client: some 3 MiB, 50 MiB in all, less than half the query memory of a 256 MiB
     * heap; more only where a single text is longer than the 960 KiB of text a page ends at. Not measured.
     */
    public static final int MAX_ARROW_STREAMS = 16;
    /**
     * How long a stream over {@link #MAX_ARROW_STREAMS} waits for a place: the server learns that a client has left
     * when it next writes to it. For a query that keeps finding rows that was measured as at most 14 ms after the
     * client closed; this is many times that. A query that searches long for its next row keeps its place until it
     * finds one or meets {@link #QUERY_DEADLINE_MILLIS}, and no wait worth having covers that.
     */
    public static final long ARROW_STREAM_WAIT_MILLIS = 250;
    /** The kit's {@code qdb} sends at most 1,000 lines a request, a few hundred bytes each; not measured beyond it. */
    public static final int MAX_BODY_BYTES = 16 << 20;
    /** A query runs at most this long, then is cancelled: HTTP answers 408, PG wire SQLSTATE 57014. */
    public static final long QUERY_DEADLINE_MILLIS = 60_000;
    /** A deadline that never passes. */
    private static final long NO_DEADLINE_MILLIS = Long.MAX_VALUE;
    /** A result holds at most this many rows: HTTP answers 400, PG wire SQLSTATE 54000. */
    public static final int MAX_ROWS = 1_000_000;
    /**
     * The bytes of request bodies held at once; a body that cannot get its share within 5 s is answered 503.
     */
    public static final long BODY_BUDGET_BYTES = 64L << 20;
    /**
     * The bytes of large PostgreSQL messages and their texts held at once, two of the longest or many smaller; one that
     * cannot get its share within {@link #BODY_WAIT_MILLIS} is refused with SQLSTATE 53200. Apart from
     * {@link #BODY_BUDGET_BYTES}, as a message is held until it is answered, however slowly its client reads.
     */
    public static final int PG_MESSAGE_BUDGET_BYTES = 64 << 20;
    /** How long a body or a large PostgreSQL message waits for its share. */
    public static final long BODY_WAIT_MILLIS = 5_000;
    /**
     * The longest {@code /write} body read into pooled buffers: a metrics batch fits; a longer body is read into an
     * array of its own. A sizing hint only, as every body under the body limit is taken either way.
     */
    public static final int POOLED_BODY_BYTES = 1 << 20;
    /**
     * The size of a pooled {@code /write} body buffer, a body spanning as many as it needs: half a G1 region at the
     * server's 256 MiB heap, whose regions are 1 MiB, is an object G1 allocates as humongous, and this is below it.
     */
    public static final int BODY_CHUNK_BYTES = 256 << 10;
    /** The JDK HTTP server's request read bound, in seconds ({@code sun.net.httpserver.maxReqTime}). */
    public static final int HTTP_MAX_REQUEST_SECONDS = 30;
    /**
     * The time a client has to read. On the PostgreSQL wire, how long a client may take nothing of what is sent to it:
     * any piece the socket takes starts the time again, which needs a client that reads some KB a second; and how long
     * it may take to send a message that holds a share of {@link #PG_MESSAGE_BUDGET_BYTES}. On HTTP, how long a
     * response takes to write at most, from when the answer is ready, so the wait for the client to read earlier
     * answers on the connection counts. Past it the connection is closed. It also bounds reading a request's head,
     * where {@link #HTTP_MAX_REQUEST_SECONDS} does not end it sooner. The JDK server's own bound
     * ({@code sun.net.httpserver.maxRspTime}) is left unset: it counts from the request's last byte, so it includes the
     * statement, and it closed the connection of a backup or another change that ran longer.
     */
    public static final long RESPONSE_WRITE_MILLIS = 120_000;
    /** Open HTTP connections at most ({@code jdk.httpserver.maxConnections}). */
    public static final int HTTP_MAX_CONNECTIONS = 128;

    private Limits() {
    }

    /**
     * How long {@code sql} may run on a server whose queries run {@code queryDeadlineMillis}: a {@code BACKUP} has no
     * deadline, as it takes as long as the store is large; a cancel request or the server's stop still ends it.
     */
    public static long deadlineMillis(final String sql, final long queryDeadlineMillis) {
        return isBackup(sql) ? NO_DEADLINE_MILLIS : queryDeadlineMillis;
    }

    // the first word alone does not tell: "backup" and "backup_data" are also queries of tables with those names
    private static boolean isBackup(final String sql) {
        // compared as the parser compares its keywords
        if (!PgSql.keyword(sql).equalsIgnoreCase("BACKUP")) {
            return false;
        }
        try {
            return Parser.parse(sql) instanceof Ast.Backup;
        } catch (final CdbException _) {
            return false;
        }
    }
}

package dev.marregui.cdb.internal.server.wire;

import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

import dev.marregui.cdb.CdbHealth;
import dev.marregui.cdb.internal.vector.QueryMemory;

/**
 * The counts and durations of the HTTP server's requests and of the PostgreSQL wire's statements, and the text
 * {@code GET /metrics} answers: they and the store's {@link CdbHealth} in the Prometheus text format, version 0.0.4.
 * A label is an endpoint or a status, both bounded by the server's code; no table name is one, as a data root holds
 * up to a thousand.
 */
public final class Metrics {

    /** The content type of {@link #text}. */
    public static final String CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8";
    // a duration's buckets, in milliseconds and as Prometheus names them, in seconds: from a small write, about a
    // millisecond, to the query deadline, 60 s; not measured
    private static final long[] BUCKET_MILLIS = {1, 5, 10, 50, 100, 500, 1_000, 5_000, 10_000, 60_000};
    private static final String[] BUCKET_SECONDS =
            {"0.001", "0.005", "0.01", "0.05", "0.1", "0.5", "1", "5", "10", "60"};

    // the Arrow streams being sent
    private final AtomicLong arrowStreams = new AtomicLong();
    // connections closed unanswered over the bound on requests in flight
    private final LongAdder overload = new LongAdder();
    // the open connections to the PostgreSQL wire, and those refused over the bound on them
    private final AtomicLong pgConnections = new AtomicLong();
    private final LongAdder pgRefused = new LongAdder();
    // the SQLSTATEs an alert can watch from the start: a cancel or the deadline, too many rows or too much memory,
    // memory in use by other queries
    private final Tally pgStatements = new Tally("57014", "54000", "53200", "55P03");
    private final Tally[] requests = new Tally[Endpoint.values().length];
    // whether a PostgreSQL wire counts here: written by the thread that starts it, read by each scrape's
    private volatile boolean pgServed;

    public Metrics() {
        for (int i = 0; i < requests.length; i++) {
            requests[i] = new Tally("408", "503");
        }
    }

    /**
     * Counts one request of {@code endpoint}, answered with {@code status}, or cut short when not {@code answered}: its
     * client saw the connection drop, whatever the status sent before.
     */
    public void count(final Endpoint endpoint, final int status, final boolean answered, final long nanos) {
        requests[endpoint.ordinal()].count(Integer.toString(status), answered, nanos);
    }

    /** Counts an Arrow stream ended, one counted before by {@link #countArrowStarted}. */
    public void countArrowEnded() {
        arrowStreams.decrementAndGet();
    }

    /** Counts an Arrow stream being sent until {@link #countArrowEnded}. */
    public void countArrowStarted() {
        arrowStreams.incrementAndGet();
    }

    /** Counts a connection closed unanswered over the bound on requests in flight. */
    public void countOverload() {
        overload.increment();
    }

    /** Counts a PostgreSQL wire connection closed, one counted before by {@link #countPgOpened}. */
    public void countPgClosed() {
        pgConnections.decrementAndGet();
    }

    /** Counts a PostgreSQL wire connection open until {@link #countPgClosed}. */
    public void countPgOpened() {
        pgConnections.incrementAndGet();
    }

    /** Counts a PostgreSQL wire connection refused over the bound on open ones. */
    public void countPgRefused() {
        pgRefused.increment();
    }

    /**
     * Counts one statement of the PostgreSQL wire, answered with {@code status}, {@code ok} or a SQLSTATE of the
     * server's code, or cut short when not {@code answered}, whatever the status.
     */
    public void countPgStatement(final String status, final boolean answered, final long nanos) {
        pgStatements.count(status, answered, nanos);
    }

    /** Shows the PostgreSQL wire's families from now on: a server without that wire does not show them at 0. */
    public void servePg() {
        pgServed = true;
    }

    /** The metrics now, one family after another. */
    public String text(final CdbHealth health, final QueryMemory.Budget memory) {
        final StringBuilder out = new StringBuilder(4_096);
        gauge(out, "cdb_tables", "Tables in the data root.", health.tables());
        gauge(out, "cdb_tables_suspended", "Tables that refuse commits until cdb restarts.",
                health.suspendedTables());
        gauge(out, "cdb_wal_pending_commits", "Commits answered from the log and not yet applied.",
                health.pendingCommits());
        gauge(out, "cdb_wal_pending_rows", "Rows of the commits not yet applied.", health.pendingRows());
        gauge(out, "cdb_wal_pending_bytes", "Estimated heap bytes of the commits not yet applied.",
                health.pendingBytes());
        family(out, "cdb_wal_lag_seconds", "gauge", "Age of the oldest commit not yet applied.");
        out.append("cdb_wal_lag_seconds ").append(health.lagMillis() / 1e3).append('\n');
        gauge(out, "cdb_storage_free_bytes", "Free space of the data root's file system.", health.freeBytes());
        if (health.storageLimitBytes() > 0L) {
            gauge(out, "cdb_storage_limit_bytes", "The storage limit.", health.storageLimitBytes());
            if (health.usedBytes() >= 0L) {
                gauge(out, "cdb_storage_used_bytes", "What the data root takes on disk.", health.usedBytes());
            }
        }
        gauge(out, "cdb_storage_accepts_rows", "1 while there is space for new rows, 0 once they are refused.",
                health.acceptsRows() ? 1L : 0L);
        family(out, "cdb_storage_refusals_total", "counter", "Commits refused for want of space.");
        out.append("cdb_storage_refusals_total{reason=\"disk\"} ").append(health.diskRefusals()).append('\n');
        out.append("cdb_storage_refusals_total{reason=\"limit\"} ").append(health.limitRefusals()).append('\n');
        gauge(out, "cdb_mapped_files", "Partition files mapped into memory.", health.mappedFiles());
        gauge(out, "cdb_mapped_files_limit", "Past it, files no read is using are released.",
                health.mappedFilesLimit());
        gauge(out, "cdb_wal_cut_logs", "Logs whose end was cut as unreadable at open and may have held commits.",
                health.cutLogs());
        gauge(out, "cdb_query_memory_limit_bytes", "The memory every query may hold together.", memory.limitBytes());
        gauge(out, "cdb_query_memory_used_bytes", "Estimated memory the running queries hold of the limit.",
                memory.usedBytes());
        family(out, "cdb_query_memory_refusals_total", "counter", "Queries refused for want of memory.");
        out.append("cdb_query_memory_refusals_total ").append(memory.refused()).append('\n');
        family(out, "cdb_http_overload_total", "counter",
                "Connections closed unanswered over the limit of requests in flight.");
        out.append("cdb_http_overload_total ").append(overload.sum()).append('\n');
        gauge(out, "cdb_arrow_streams", "Arrow streams being sent.", arrowStreams.get());
        requests(out);
        if (pgServed) {
            pg(out);
        }
        return out.toString();
    }

    private static void family(final StringBuilder out, final String name, final String type, final String help) {
        out.append("# HELP ").append(name).append(' ').append(help).append('\n');
        out.append("# TYPE ").append(name).append(' ').append(type).append('\n');
    }

    private static void gauge(final StringBuilder out, final String name, final String help, final long value) {
        family(out, name, "gauge", help);
        out.append(name).append(' ').append(value).append('\n');
    }

    private void pg(final StringBuilder out) {
        gauge(out, "cdb_pg_connections", "Open PostgreSQL wire connections.", pgConnections.get());
        family(out, "cdb_pg_connections_refused_total", "counter",
                "PostgreSQL wire connections refused over the limit of open ones.");
        out.append("cdb_pg_connections_refused_total ").append(pgRefused.sum()).append('\n');
        family(out, "cdb_pg_statements_total", "counter", "PostgreSQL wire statements by status: ok, the SQLSTATE"
                + " answered, or cut for a connection dropped before the answer was whole.");
        pgStatements.statuses(out, "cdb_pg_statements_total", "");
        final String name = "cdb_pg_statement_duration_seconds";
        family(out, name, "histogram",
                "PostgreSQL wire statements by how long they took, a send shared by several statements left out.");
        pgStatements.durations(out, name, "");
    }

    private void requests(final StringBuilder out) {
        final Endpoint[] endpoints = Endpoint.values();
        family(out, "cdb_http_requests_total", "counter",
                "HTTP requests by status; cut is a connection dropped before its answer was whole.");
        for (final Endpoint endpoint : endpoints) {
            requests[endpoint.ordinal()].statuses(out, "cdb_http_requests_total", endpoint.label());
        }
        final String name = "cdb_http_request_duration_seconds";
        family(out, name, "histogram", "HTTP requests by how long they took, the answer's writing included.");
        for (final Endpoint endpoint : endpoints) {
            requests[endpoint.ordinal()].durations(out, name, endpoint.label());
        }
    }

    /** The endpoints counted: those that run statements or take rows. */
    public enum Endpoint {
        EXEC("/exec"),
        WRITE("/write"),
        QUERY("/query"),
        INGEST("/ingest"),
        ARROW("/arrow");

        private final String path;

        Endpoint(final String path) {
            this.path = path;
        }

        private String label() {
            return "path=\"" + path + '"';
        }
    }

    // the counts of one endpoint, or of the PostgreSQL wire; the last bucket holds what took longer than every bound
    private static final class Tally {

        private final LongAdder[] buckets = new LongAdder[BUCKET_MILLIS.length + 1];
        private final LongAdder nanos = new LongAdder();
        private final ConcurrentSkipListMap<String, LongAdder> statuses = new ConcurrentSkipListMap<>();

        // the statuses an alert watches exist from the start: a series that first appears at 1 has not increased
        private Tally(final String... watched) {
            for (int i = 0; i < buckets.length; i++) {
                buckets[i] = new LongAdder();
            }
            for (final String status : watched) {
                statuses.put(status, new LongAdder());
            }
        }

        private void count(final String status, final boolean answered, final long tookNanos) {
            statuses.computeIfAbsent(answered ? status : "cut", _ -> new LongAdder()).increment();
            nanos.add(tookNanos);
            int bucket = 0;
            while (bucket < BUCKET_MILLIS.length && tookNanos > TimeUnit.MILLISECONDS.toNanos(BUCKET_MILLIS[bucket])) {
                bucket++;
            }
            buckets[bucket].increment();
        }

        // the samples of the histogram `name`; `label` is the label they all carry, empty for none
        private void durations(final StringBuilder out, final String name, final String label) {
            final String first = label.isEmpty() ? "{" : '{' + label + ',';
            final String all = label.isEmpty() ? " " : '{' + label + "} ";
            // the count is the buckets' sum, so one counted while they are read cannot make the two differ
            long count = 0L;
            for (int i = 0; i < buckets.length; i++) {
                count += buckets[i].sum();
                out.append(name).append("_bucket").append(first).append("le=\"")
                        .append(i < BUCKET_SECONDS.length ? BUCKET_SECONDS[i] : "+Inf").append("\"} ").append(count)
                        .append('\n');
            }
            out.append(name).append("_sum").append(all).append(nanos.sum() / 1e9).append('\n');
            out.append(name).append("_count").append(all).append(count).append('\n');
        }

        // the samples of the counter `name` by status, `label` as for durations
        private void statuses(final StringBuilder out, final String name, final String label) {
            final String first = label.isEmpty() ? "{" : '{' + label + ',';
            for (final Map.Entry<String, LongAdder> status : statuses.entrySet()) {
                out.append(name).append(first).append("status=\"").append(status.getKey()).append("\"} ")
                        .append(status.getValue().sum()).append('\n');
            }
        }
    }
}

package dev.marregui.cdb.internal.server.wire;

import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

import dev.marregui.cdb.CdbHealth;
import dev.marregui.cdb.internal.vector.QueryMemory;

/**
 * The HTTP server's request counts and durations, and the text {@code GET /metrics} answers: they and the store's
 * {@link CdbHealth} in the Prometheus text format, version 0.0.4. A label is an endpoint or a status, both bounded by
 * the server's code; no table name is one, as a data root holds up to a thousand.
 */
public final class Metrics {

    /** The content type of {@link #text}. */
    public static final String CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8";
    // a duration's buckets, in milliseconds and as Prometheus names them, in seconds: from a small write, about a
    // millisecond, to the query deadline, 60 s; not measured
    private static final long[] BUCKET_MILLIS = {1, 5, 10, 50, 100, 500, 1_000, 5_000, 10_000, 60_000};
    private static final String[] BUCKET_SECONDS =
            {"0.001", "0.005", "0.01", "0.05", "0.1", "0.5", "1", "5", "10", "60"};

    // connections closed unanswered over the bound on requests in flight
    private final LongAdder overload = new LongAdder();
    private final Requests[] requests = new Requests[Endpoint.values().length];

    public Metrics() {
        for (int i = 0; i < requests.length; i++) {
            requests[i] = new Requests();
        }
    }

    /**
     * Counts one request of {@code endpoint}, answered with {@code status}, or cut short when not {@code answered}: its
     * client saw the connection drop, whatever the status sent before.
     */
    public void count(final Endpoint endpoint, final int status, final boolean answered, final long nanos) {
        final Requests of = requests[endpoint.ordinal()];
        of.statuses.computeIfAbsent(answered ? Integer.toString(status) : "cut", _ -> new LongAdder()).increment();
        of.nanos.add(nanos);
        int bucket = 0;
        while (bucket < BUCKET_MILLIS.length && nanos > TimeUnit.MILLISECONDS.toNanos(BUCKET_MILLIS[bucket])) {
            bucket++;
        }
        of.buckets[bucket].increment();
    }

    /** Counts a connection closed unanswered over the bound on requests in flight. */
    public void countOverload() {
        overload.increment();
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
        gauge(out, "cdb_query_memory_limit_bytes", "The memory every query may hold together.", memory.limitBytes());
        gauge(out, "cdb_query_memory_used_bytes", "Estimated memory the running queries hold of the limit.",
                memory.usedBytes());
        family(out, "cdb_query_memory_refusals_total", "counter", "Queries refused for want of memory.");
        out.append("cdb_query_memory_refusals_total ").append(memory.refused()).append('\n');
        family(out, "cdb_http_overload_total", "counter",
                "Connections closed unanswered over the limit of requests in flight.");
        out.append("cdb_http_overload_total ").append(overload.sum()).append('\n');
        requests(out);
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

    private void requests(final StringBuilder out) {
        final Endpoint[] endpoints = Endpoint.values();
        family(out, "cdb_http_requests_total", "counter",
                "HTTP requests by status; cut is a connection dropped before its answer was whole.");
        for (final Endpoint endpoint : endpoints) {
            for (final Map.Entry<String, LongAdder> status : requests[endpoint.ordinal()].statuses.entrySet()) {
                out.append("cdb_http_requests_total{path=\"").append(endpoint.path).append("\",status=\"")
                        .append(status.getKey()).append("\"} ").append(status.getValue().sum()).append('\n');
            }
        }
        final String name = "cdb_http_request_duration_seconds";
        family(out, name, "histogram", "HTTP requests by how long they took, the answer's writing included.");
        for (final Endpoint endpoint : endpoints) {
            final Requests of = requests[endpoint.ordinal()];
            final String path = "{path=\"" + endpoint.path + '"';
            // the count is the buckets' sum, so a request counted while they are read cannot make the two differ
            long count = 0L;
            for (int i = 0; i < of.buckets.length; i++) {
                count += of.buckets[i].sum();
                out.append(name).append("_bucket").append(path).append(",le=\"")
                        .append(i < BUCKET_SECONDS.length ? BUCKET_SECONDS[i] : "+Inf").append("\"} ").append(count)
                        .append('\n');
            }
            out.append(name).append("_sum").append(path).append("} ").append(of.nanos.sum() / 1e9).append('\n');
            out.append(name).append("_count").append(path).append("} ").append(count).append('\n');
        }
    }

    /** The endpoints counted: those that run statements or take rows. */
    public enum Endpoint {
        EXEC("/exec"),
        WRITE("/write"),
        QUERY("/query"),
        INGEST("/ingest");

        private final String path;

        Endpoint(final String path) {
            this.path = path;
        }
    }

    // one endpoint's counts; the last bucket holds what took longer than every bound
    private static final class Requests {

        private final LongAdder[] buckets = new LongAdder[BUCKET_MILLIS.length + 1];
        private final LongAdder nanos = new LongAdder();
        private final ConcurrentSkipListMap<String, LongAdder> statuses = new ConcurrentSkipListMap<>();

        private Requests() {
            for (int i = 0; i < buckets.length; i++) {
                buckets[i] = new LongAdder();
            }
            // the statuses an alert watches exist from the start: a series that first appears at 1 has not increased
            statuses.put("408", new LongAdder());
            statuses.put("503", new LongAdder());
        }
    }
}

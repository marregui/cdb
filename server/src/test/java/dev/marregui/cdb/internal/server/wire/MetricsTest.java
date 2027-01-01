package dev.marregui.cdb.internal.server.wire;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbHealth;
import dev.marregui.cdb.internal.entry.AnswerMemory;

import static org.assertj.core.api.Assertions.assertThat;

/// The text a Prometheus scraper reads: every family announced once before its samples, the counts by path and status,
/// the buckets cumulative, and the storage limit's families only when there is a limit.
class MetricsTest {

    private static final AnswerMemory.Use MEMORY = new AnswerMemory.Use(1L << 20, 0L, 0L);
    private static final CdbHealth NO_LIMIT = new CdbHealth(3, 1, 4L, 500L, 6_000L, 1_500L, 1L << 40, -1L, 0L, true,
            7L, 0L, 12L, 100L, 2L);
    private static final Pattern SAMPLE = Pattern.compile(
            "([a-z_]+)(\\{[a-z]+=\"[^\"]*\"(,[a-z]+=\"[^\"]*\")*})? -?[0-9.]+(E-?[0-9]+)?");

    /// The store's state, one gauge each, in the units the names say; no limit, no limit families.
    @Test
    void theStoresStateIsGauges() {
        final List<String> lines = new Metrics().text(NO_LIMIT, MEMORY).lines().toList();

        assertThat(lines).contains("cdb_tables 3", "cdb_tables_suspended 1", "cdb_wal_pending_commits 4",
                "cdb_wal_pending_rows 500", "cdb_wal_pending_bytes 6000", "cdb_wal_lag_seconds 1.5",
                "cdb_storage_free_bytes " + (1L << 40), "cdb_storage_accepts_rows 1",
                "cdb_storage_refusals_total{reason=\"disk\"} 7", "cdb_storage_refusals_total{reason=\"limit\"} 0",
                "cdb_mapped_files 12", "cdb_mapped_files_limit 100", "cdb_wal_cut_logs 2",
                "cdb_query_memory_limit_bytes 1048576", "cdb_query_memory_used_bytes 0",
                "cdb_query_memory_refusals_total 0", "cdb_http_overload_total 0");
        assertThat(lines).noneMatch(line -> line.contains("cdb_storage_limit_bytes")
                || line.contains("cdb_storage_used_bytes"));
    }

    /// With a limit, the limit and the usage show; the usage does not while it is unknown.
    @Test
    void aStorageLimitShowsItsUsage() {
        final CdbHealth known = new CdbHealth(1, 0, 0L, 0L, 0L, 0L, 10L, 900L, 1_000L, false, 0L, 2L, 0L, 100L,
                0L);
        final CdbHealth unknown = new CdbHealth(1, 0, 0L, 0L, 0L, 0L, 10L, -1L, 1_000L, false, 0L, 2L, 0L, 100L,
                0L);

        assertThat(new Metrics().text(known, MEMORY).lines()).contains("cdb_storage_limit_bytes 1000",
                "cdb_storage_used_bytes 900", "cdb_storage_accepts_rows 0",
                "cdb_storage_refusals_total{reason=\"limit\"} 2");
        assertThat(new Metrics().text(unknown, MEMORY)).contains("cdb_storage_limit_bytes 1000\n")
                .doesNotContain("cdb_storage_used_bytes");
    }

    /// Requests count by path and status, one cut short as `cut` whatever status it sent; a duration on a bucket's
    /// bound falls in it, one past every bound only in `+Inf`, and the buckets add up to the count.
    @Test
    void requestsCountByStatusAndDuration() {
        final Metrics metrics = new Metrics();
        metrics.count(Metrics.Endpoint.WRITE, 204, true, TimeUnit.MILLISECONDS.toNanos(1));
        metrics.count(Metrics.Endpoint.WRITE, 204, true, TimeUnit.MILLISECONDS.toNanos(1) + 1L);
        metrics.count(Metrics.Endpoint.WRITE, 400, true, TimeUnit.MILLISECONDS.toNanos(20));
        metrics.count(Metrics.Endpoint.WRITE, 200, false, TimeUnit.SECONDS.toNanos(61));
        metrics.countOverload();

        final String write = "cdb_http_request_duration_seconds_bucket{path=\"/write\",le=";
        assertThat(metrics.text(NO_LIMIT, MEMORY).lines()).contains(
                "cdb_http_requests_total{path=\"/write\",status=\"204\"} 2",
                "cdb_http_requests_total{path=\"/write\",status=\"400\"} 1",
                "cdb_http_requests_total{path=\"/write\",status=\"cut\"} 1",
                write + "\"0.001\"} 1", write + "\"0.005\"} 2", write + "\"0.05\"} 3", write + "\"60\"} 3",
                write + "\"+Inf\"} 4",
                "cdb_http_request_duration_seconds_sum{path=\"/write\"} 61.022000001",
                "cdb_http_request_duration_seconds_count{path=\"/write\"} 4",
                "cdb_http_request_duration_seconds_count{path=\"/exec\"} 0",
                "cdb_http_overload_total 1");
    }

    /// The PostgreSQL wire's families show once a wire counts here, with the statuses an alert watches at 0; then its
    /// statements count by status and duration as requests do, and its connections open and refused.
    @Test
    void thePgWireShowsOnceServed() {
        final Metrics metrics = new Metrics();
        assertThat(metrics.text(NO_LIMIT, MEMORY)).doesNotContain("cdb_pg_");
        metrics.servePg();
        assertThat(metrics.text(NO_LIMIT, MEMORY).lines()).contains("cdb_pg_connections 0",
                "cdb_pg_connections_refused_total 0", "cdb_pg_statements_total{status=\"53200\"} 0",
                "cdb_pg_statements_total{status=\"54000\"} 0", "cdb_pg_statements_total{status=\"55P03\"} 0",
                "cdb_pg_statements_total{status=\"57014\"} 0",
                "cdb_pg_statement_duration_seconds_count 0");

        metrics.countPgOpened();
        metrics.countPgOpened();
        metrics.countPgClosed();
        metrics.countPgRefused();
        metrics.countPgStatement("ok", true, TimeUnit.MILLISECONDS.toNanos(1));
        metrics.countPgStatement("57014", true, TimeUnit.SECONDS.toNanos(61));
        metrics.countPgStatement("ok", false, TimeUnit.MILLISECONDS.toNanos(20));

        final String bucket = "cdb_pg_statement_duration_seconds_bucket{le=";
        assertThat(metrics.text(NO_LIMIT, MEMORY).lines()).contains("cdb_pg_connections 1",
                "cdb_pg_connections_refused_total 1", "cdb_pg_statements_total{status=\"ok\"} 1",
                "cdb_pg_statements_total{status=\"57014\"} 1", "cdb_pg_statements_total{status=\"cut\"} 1",
                bucket + "\"0.001\"} 1", bucket + "\"0.05\"} 2", bucket + "\"60\"} 2", bucket + "\"+Inf\"} 3",
                "cdb_pg_statement_duration_seconds_sum 61.021", "cdb_pg_statement_duration_seconds_count 3");
    }

    /// The statuses an alert watches are there at 0 before the first request: Prometheus sees no increase in a
    /// series that first appears at 1.
    @Test
    void theAlertedStatusesStartAtZero() {
        final List<String> lines = new Metrics().text(NO_LIMIT, MEMORY).lines().toList();

        for (final String path : List.of("/exec", "/write", "/query", "/ingest")) {
            for (final String status : List.of("408", "503")) {
                assertThat(lines).contains("cdb_http_requests_total{path=\"" + path + "\",status=\"" + status
                        + "\"} 0");
            }
        }
    }

    /// Every line parses: a family's `HELP` and `TYPE` once, before its samples, and each sample a name, its labels and
    /// a number.
    @Test
    void theTextIsTheExpositionFormat() {
        final Metrics metrics = new Metrics();
        metrics.count(Metrics.Endpoint.EXEC, 200, true, 1_234_567L);
        metrics.servePg();

        final Set<String> typed = new HashSet<>();
        for (final String line : metrics.text(NO_LIMIT, MEMORY).split("\n")) {
            if (line.startsWith("# TYPE ")) {
                assertThat(typed.add(line.split(" ")[2])).as(line).isTrue();
            } else if (!line.startsWith("# HELP ")) {
                assertThat(line).matches(SAMPLE);
                final String name = line.split("[{ ]")[0];
                assertThat(typed).as(line).containsAnyOf(name, name.replaceFirst("_(bucket|sum|count)$", ""));
            }
        }
        assertThat(metrics.text(NO_LIMIT, MEMORY)).endsWith("\n");
    }
}

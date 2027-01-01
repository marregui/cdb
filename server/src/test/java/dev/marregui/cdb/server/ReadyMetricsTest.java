package dev.marregui.cdb.server;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbHealth;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.internal.server.wire.Rows;

import static org.assertj.core.api.Assertions.assertThat;

/// `GET /ready` and `GET /metrics` over loopback HTTP: what a probe is told while the store works, is degraded and is
/// closed, and that the requests and refusals a client meets show in the metrics.
class ReadyMetricsTest {

    /// A request is counted right after its answer: a scrape sees it within milliseconds, ten seconds bound a hang.
    private static final long COUNTED_SECONDS = 10L;

    /// An open store is ready, and unavailable once it is closed under its server.
    @Test
    void readyFollowsTheStore(@TempDir final Path root) throws IOException, InterruptedException {
        final Cdb cdb = Cdb.open(root);
        try (final CdbServer server = CdbServer.start(cdb, loopback()); final Http http = new Http()) {
            final HttpResponse<String> ready = http.get(server.port(), "/ready");
            assertThat(ready.statusCode()).isEqualTo(200);
            assertThat(ready.body()).isEqualTo("{\"status\":\"ready\"}");
            assertThat(http.post(server.port(), "/ready", "").statusCode()).isEqualTo(405);
            assertThat(http.get(server.port(), "/ready/x").statusCode()).isEqualTo(404);

            cdb.close();

            final HttpResponse<String> closed = http.get(server.port(), "/ready");
            assertThat(closed.statusCode()).isEqualTo(503);
            assertThat(closed.headers().firstValue("Cdb-Unavailable")).contains("store");
            assertThat(closed.body()).isEqualTo("{\"status\":\"unavailable\"}");
        } finally {
            cdb.close();
        }
    }

    /// A suspended table or a full disk answers `degraded` with 200, as the server still answers reads.
    @Test
    void readyTellsADegradedStore() throws IOException, InterruptedException {
        final Fixed backend = new Fixed();
        try (final CdbServer server = CdbServer.start(backend, loopback()); final Http http = new Http()) {
            backend.health = health(1, true);
            final HttpResponse<String> suspended = http.get(server.port(), "/ready");
            backend.health = health(0, false);
            final HttpResponse<String> full = http.get(server.port(), "/ready");
            backend.health = health(0, true);
            final HttpResponse<String> healthy = http.get(server.port(), "/ready");

            assertThat(suspended.statusCode()).isEqualTo(200);
            assertThat(suspended.body()).isEqualTo("{\"status\":\"degraded\"}");
            assertThat(full.statusCode()).isEqualTo(200);
            assertThat(full.body()).isEqualTo("{\"status\":\"degraded\"}");
            assertThat(healthy.body()).isEqualTo("{\"status\":\"ready\"}");
        }
    }

    /// Requests to a real store show by path and status, and a write its storage limit refuses shows as a refusal, as
    /// a store that takes no rows, and as degraded.
    @Test
    void metricsCountRequestsAndRefusals(@TempDir final Path root) throws IOException, InterruptedException {
        try (final Cdb cdb = Cdb.open(root, new CdbOptions(0L, 1L));
             final CdbServer server = CdbServer.start(cdb, loopback());
             final Http http = new Http()) {
            assertThat(http.exec(server.port(), "create table t (x long)", "").statusCode()).isEqualTo(200);
            assertThat(http.exec(server.port(), "select nope", "").statusCode()).isEqualTo(400);
            assertThat(http.post(server.port(), "/write", "t x=1i 1000000000\n").statusCode()).isEqualTo(400);

            final String write = "cdb_http_requests_total{path=\"/write\",status=\"400\"} 1\n";
            final String refusing = "cdb_storage_accepts_rows 0\n";
            HttpResponse<String> metrics = http.get(server.port(), "/metrics");
            final long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(COUNTED_SECONDS);
            // the refusal asks the storage walker for a new measure, which the gauge shows once taken
            while (!(metrics.body().contains(write) && metrics.body().contains(refusing))
                    && System.nanoTime() - deadlineNanos < 0L) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5L));
                metrics = http.get(server.port(), "/metrics");
            }

            assertThat(metrics.statusCode()).isEqualTo(200);
            assertThat(metrics.headers().firstValue("Content-Type"))
                    .hasValue("text/plain; version=0.0.4; charset=utf-8");
            assertThat(metrics.body()).contains(write,
                    "cdb_http_requests_total{path=\"/exec\",status=\"200\"} 1\n",
                    "cdb_http_requests_total{path=\"/exec\",status=\"400\"} 1\n",
                    "cdb_tables 1\n", "cdb_tables_suspended 0\n", "cdb_storage_limit_bytes 1\n",
                    refusing, "cdb_storage_refusals_total{reason=\"limit\"} 1\n");
            assertThat(http.get(server.port(), "/ready").body()).isEqualTo("{\"status\":\"degraded\"}");
        }
    }

    private static CdbHealth health(final int suspended, final boolean acceptsRows) {
        return new CdbHealth(2, suspended, 0L, 0L, 0L, 0L, 1L << 30, -1L, 0L, acceptsRows, 0L, 0L, 0L, 100L, 0L);
    }

    private static InetSocketAddress loopback() {
        return new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
    }

    /// Answers the health the test sets, and runs nothing.
    private static final class Fixed implements CdbServer.Backend {

        // written by the test thread between requests, read by the request's virtual thread
        private volatile CdbHealth health;

        @Override
        public Rows run(final String sql, final int maxRows, final Long maxLagMillis) {
            throw new UnsupportedOperationException("no statement is sent");
        }

        @Override
        public CdbAppender appender() {
            throw new UnsupportedOperationException("no row is sent");
        }

        @Override
        public CdbHealth health() {
            return health;
        }
    }
}

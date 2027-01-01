package dev.marregui.cdb.server;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbResult;

import static org.assertj.core.api.Assertions.assertThat;

/// What `/ingest` makes of a line's values where JSON says more, or less, than a column holds.
class IngestJsonLinesTest {

    @TempDir
    private Path root;

    /// A line kept whole in its document column is the object alone, not the blanks sent after it.
    @Test
    void aDocumentEndsAtItsObject() throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, loopback());
             final Http http = new Http()) {
            cdb.run("CREATE TABLE docs (ts TIMESTAMP, doc JSON) TIMESTAMP(ts) PARTITION BY DAY");

            final HttpResponse<String> answer = http.post(server.port(), "/ingest/docs?doc=doc",
                    " {\"ts\":1,\"a\":{\"b\":[1]}} \t \r\n{\"ts\":2}");

            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(204);
            final CdbResult rows = cdb.run("SELECT doc FROM docs ORDER BY ts");
            assertThat(rows.rowCount()).isEqualTo(2);
            assertThat(rows.getText(0, 0)).isEqualTo("{\"ts\":1,\"a\":{\"b\":[1]}}");
            assertThat(rows.getText(1, 0)).isEqualTo("{\"ts\":2}");
        }
    }

    /// A null timestamp is a missing one: the row is stamped when its body arrived.
    @Test
    void aNullTimestampIsTheArrival() throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, loopback());
             final Http http = new Http()) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, n LONG, up BOOLEAN) TIMESTAMP(ts) PARTITION BY DAY");

            final long before = ChronoUnit.MICROS.between(Instant.EPOCH, Instant.now());
            final HttpResponse<String> answer = http.post(server.port(), "/ingest/t",
                    "{\"ts\":null,\"n\":1,\"up\":true}\n{\"n\":2,\"up\":false}");
            final long after = ChronoUnit.MICROS.between(Instant.EPOCH, Instant.now());

            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(204);
            final CdbResult rows = cdb.run("SELECT ts, up FROM t ORDER BY n");
            assertThat(rows.rowCount()).isEqualTo(2);
            assertThat(rows.getLong(0, 0)).isBetween(before, after).isEqualTo(rows.getLong(1, 0));
            assertThat(rows.getBoolean(0, 1)).isTrue();
            assertThat(rows.getBoolean(1, 1)).isFalse();
        }
    }

    /// A number no column holds and a timestamp of a kind that is none are refused where they stand, and no row of the
    /// body is written; a number is a double whichever way its exponent is written.
    @Test
    void valuesWithoutAColumnsValueAreRefused() throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, loopback());
             final Http http = new Http()) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, d DOUBLE) TIMESTAMP(ts) PARTITION BY DAY");
            final String[][] refusals = {
                {"{\"ts\":2,\"d\":1e999}", "number out of range [member=d, number=1e999]", "offset=12"},
                {"{\"ts\":2,\"d\":-1E999}", "number out of range [member=d, number=-1E999]", "offset=12"},
                {"{\"ts\":true,\"d\":1.5}", "invalid timestamp [member=ts, value=true]", "offset=6"},
                {"{\"ts\":[1],\"d\":1.5}", "invalid timestamp [member=ts, value=[1]]", "offset=6"}};
            for (final String[] refusal : refusals) {
                final HttpResponse<String> answer = http.post(server.port(), "/ingest/t",
                        "{\"ts\":1,\"d\":0.5}\n" + refusal[0]);
                assertThat(answer.statusCode()).as(refusal[0]).isEqualTo(400);
                assertThat(answer.body()).contains(refusal[1], "line=2, " + refusal[2]);
            }
            assertThat(cdb.run("SELECT count() FROM t").getLong(0, 0)).isZero();

            assertThat(http.post(server.port(), "/ingest/t", "{\"ts\":1,\"d\":25E-1}\n{\"ts\":2,\"d\":25e-1}")
                    .statusCode()).isEqualTo(204);
            final CdbResult rows = cdb.run("SELECT d FROM t ORDER BY ts");
            assertThat(rows.getDouble(0, 0)).isEqualTo(2.5);
            assertThat(rows.getDouble(1, 0)).isEqualTo(2.5);
        }
    }

    private static InetSocketAddress loopback() {
        return new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
    }
}

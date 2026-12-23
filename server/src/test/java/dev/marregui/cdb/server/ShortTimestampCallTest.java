package dev.marregui.cdb.server;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.internal.json.Json;
import dev.marregui.cdb.internal.json.JsonPath;

import static org.assertj.core.api.Assertions.assertThat;

/// A call too short to have its timestamp argument is refused by its signature, at the call, not by reading its unit
/// or pattern as a timestamp.
class ShortTimestampCallTest {

    @TempDir
    private Path root;

    /// `dateadd('d')`, `datediff('d')` and `to_str('yyyy-MM-dd')` answer 400 with the arity error at the call.
    @Test
    void shortCallsAreRefusedBySignature() throws IOException, InterruptedException {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
             final Http http = new Http()) {
            final Json json = new Json();
            final String select = "select ";
            for (final Map.Entry<String, String> call : Map.of("dateadd('d')", "dateadd", "datediff('d')", "datediff",
                    "to_str('yyyy-MM-dd')", "to_str").entrySet()) {
                final HttpResponse<String> response = http.exec(server.port(), select + call.getKey(), "");
                assertThat(response.statusCode()).as(call.getKey()).isEqualTo(400);
                final byte[] body = response.body().getBytes(StandardCharsets.UTF_8);
                assertThat(member(json, body, "error")).as(call.getKey())
                        .isEqualTo("\"cannot apply function to argument types [function=" + call.getValue()
                                + ", args=[VARCHAR]]\"");
                assertThat(Integer.parseInt(member(json, body, "position"))).as(call.getKey())
                        .isEqualTo(select.length());
            }
        }
    }

    // the raw JSON text of a top-level member, quotes included for a string
    private static String member(final Json json, final byte[] body, final String name) {
        final long span = json.find(body, 0, body.length, JsonPath.member(name));
        assertThat(span).as(name).isNotEqualTo(Json.ABSENT);
        return new String(body, Json.start(span), Json.end(span) - Json.start(span), StandardCharsets.UTF_8);
    }
}

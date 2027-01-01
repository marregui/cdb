package dev.marregui.cdb.server;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.internal.server.wire.PgTypes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The timestamp texts a client may send, one table of them for both readers: a PostgreSQL parameter, which keeps
/// microseconds, and a line of JSON, which keeps the nanoseconds a column of them holds.
class IngestTimestampTextsTest {

    private static final DateTimeFormatter MICROS = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSSSS'Z'")
            .withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter NANOS = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSSSSSSS'Z'")
            .withZone(ZoneOffset.UTC);

    private static final List<Sample> SAMPLES = List.of(
            new Sample("2026-06-01", "2026-06-01T00:00:00Z"),
            new Sample("2026-06-01Z", "2026-06-01T00:00:00Z"),
            new Sample("2026-06-01 +02", "2026-05-31T22:00:00Z"),
            new Sample("2026-06-01T09:30", "2026-06-01T09:30:00Z"),
            new Sample("2026-06-01 09:30", "2026-06-01T09:30:00Z"),
            new Sample("2026-06-01 09:30:15", "2026-06-01T09:30:15Z"),
            new Sample("2026-06-01 09:30:15.1", "2026-06-01T09:30:15.1Z"),
            new Sample("2026-06-01 09:30:15.123456", "2026-06-01T09:30:15.123456Z"),
            new Sample("2026-06-01 09:30:15.1234567", "2026-06-01T09:30:15.1234567Z"),
            new Sample("2026-06-01T09:30:15.123456789Z", "2026-06-01T09:30:15.123456789Z"),
            new Sample("2026-06-01T09:30:15+02", "2026-06-01T07:30:15Z"),
            new Sample("2026-06-01T09:30:15+0230", "2026-06-01T07:00:15Z"),
            new Sample("2026-06-01T09:30:15+02:30", "2026-06-01T07:00:15Z"),
            new Sample("2026-06-01T09:30:15+02:30:15", "2026-06-01T07:00:00Z"),
            new Sample("2026-06-01T09:30:15+023015", "2026-06-01T07:00:00Z"),
            new Sample("2026-06-01T09:30:15 -05:30", "2026-06-01T15:00:15Z"),
            new Sample("2026-06-01T09:30:15-18", "2026-06-02T03:30:15Z"),
            new Sample("  2026-06-01T09:30:15Z ", "2026-06-01T09:30:15Z"),
            new Sample("1969-12-31T23:59:59.999999999Z", "1969-12-31T23:59:59.999999999Z"),
            // the first and last nanoseconds a column holds: the one before the first is NULL
            new Sample("1677-09-21T00:12:43.145224193Z", "1677-09-21T00:12:43.145224193Z"),
            new Sample("2262-04-11T23:47:16.854775807Z", "2262-04-11T23:47:16.854775807Z"));

    /// A typed parameter is the microseconds of its text, the digits past the sixth dropped towards the past; an
    /// untyped one is its text in UTC, with nine digits where the client sent more than six.
    @Test
    void parametersReadEveryForm() {
        for (final Sample sample : SAMPLES) {
            final byte[] bytes = sample.text.getBytes(StandardCharsets.UTF_8);
            final boolean past6 = sample.text.matches(".*\\.\\d{7,9}.*");

            assertThat(PgTypes.literal(PgTypes.TIMESTAMP, 0, bytes)).as(sample.text)
                    .isEqualTo("(" + sample.micros() + ")::TIMESTAMP");
            assertThat(PgTypes.literal(PgTypes.UNSPECIFIED, 0, bytes)).as(sample.text)
                    .isEqualTo('\'' + (past6 ? NANOS : MICROS).format(Instant.parse(sample.instant)) + '\'');
        }
    }

    /// A line's timestamp member keeps what its column holds: nanoseconds or microseconds, and a nanosecond column
    /// that is not the table's own timestamp reads the same texts.
    @Test
    void linesReadEveryForm(@TempDir final Path root) throws Exception {
        // a table of microseconds starts at the epoch
        final List<Sample> sinceEpoch = SAMPLES.stream().filter(sample -> sample.micros() >= 0L).toList();
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, loopback());
             final Http http = new Http()) {
            cdb.run("CREATE TABLE nanos (ts TIMESTAMP_NS, n LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("CREATE TABLE micros (ts TIMESTAMP, n LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("CREATE TABLE other (ts TIMESTAMP, n LONG, event TIMESTAMP_NS) TIMESTAMP(ts) PARTITION BY DAY");

            for (final String table : List.of("nanos", "micros", "other")) {
                final HttpResponse<String> answer = http.post(server.port(), "/ingest/" + table,
                        lines(table.equals("other") ? "event" : "ts", table.equals("micros") ? sinceEpoch : SAMPLES));
                assertThat(answer.statusCode()).as("%s: %s", table, answer.body()).isEqualTo(204);
            }

            final CdbResult nanos = cdb.run("SELECT ts FROM nanos ORDER BY n");
            final CdbResult micros = cdb.run("SELECT ts FROM micros ORDER BY n");
            final CdbResult other = cdb.run("SELECT event FROM other ORDER BY n");
            for (int i = 0; i < SAMPLES.size(); i++) {
                final Sample sample = SAMPLES.get(i);
                assertThat(nanos.getLong(i, 0)).as(sample.text).isEqualTo(sample.nanos());
                assertThat(other.getLong(i, 0)).as(sample.text).isEqualTo(sample.nanos());
            }
            for (int i = 0; i < sinceEpoch.size(); i++) {
                final Sample sample = sinceEpoch.get(i);
                assertThat(micros.getLong(i, 0)).as(sample.text).isEqualTo(sample.micros());
            }
        }
    }

    /// A text of the right form that is no instant is refused with what is wrong in it, typed or not.
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            2026-13-01 | Invalid value for MonthOfYear (valid values 1 - 12): 13
            2026-02-30 | Invalid date 'FEBRUARY 30'
            2026-06-01T24:00 | Invalid value for HourOfDay (valid values 0 - 23): 24
            2026-06-01T09:60 | Invalid value for MinuteOfHour (valid values 0 - 59): 60
            2026-06-01T09:30:60 | Invalid value for SecondOfMinute (valid values 0 - 59): 60
            2026-06-01T09:30+19 | Zone offset hours not in valid range: value 19 is not in the range -18 to 18
            2026-06-01T09:30+02:60 | Zone offset minutes not in valid range: value 60 is not in the range -59 to 59
            2026-06-01T09:30-18:01 | Zone offset not in valid range: -18:00 to +18:00
            """)
    void parametersNameWhatIsNoInstant(final String text, final String error) {
        final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);

        for (final int oid : new int[] {PgTypes.TIMESTAMP, PgTypes.UNSPECIFIED}) {
            assertThatThrownBy(() -> PgTypes.literal(oid, 0, bytes)).isInstanceOf(CdbException.class)
                    .hasMessage("invalid timestamp parameter [value=" + text + ", error=" + error + ']');
        }
    }

    /// A text of another form is refused as a timestamp, and is a plain text where the client gave no type.
    @ParameterizedTest
    @ValueSource(strings = {"", "June", "2026-6-1", "2026-06-01T09", "2026-06-01T09:30:15.", "2026-06-01T09:30z",
            "2026-06-01T09:30:15.1234567890", "2026-06-01T09:30+2", "2026-06-01T09:30+02:3", "2026-06-01x"})
    void parametersRefuseOtherForms(final String text) {
        final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> PgTypes.literal(PgTypes.TIMESTAMP, 0, bytes)).isInstanceOf(CdbException.class)
                .hasMessage("invalid timestamp parameter [value=" + text + ']');
        assertThat(PgTypes.literal(PgTypes.UNSPECIFIED, 0, bytes)).isEqualTo('\'' + text + '\'');
    }

    /// A line whose timestamp is no instant, has another form or is past a nanosecond column's range refuses the body
    /// with the line and the byte the value starts at, and none of its rows is written.
    @Test
    void linesNameWhereTheTimestampIs(@TempDir final Path root) throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, loopback());
             final Http http = new Http()) {
            cdb.run("CREATE TABLE nanos (ts TIMESTAMP_NS, n LONG, event TIMESTAMP_NS) TIMESTAMP(ts) PARTITION BY DAY");
            final String good = "{\"ts\":\"2026-06-01\",\"n\":1}\n";

            for (final String text : List.of("June", "2026-13-01")) {
                final HttpResponse<String> answer = http.post(server.port(), "/ingest/nanos",
                        good + "{\"ts\":\"" + text + "\"}\n");
                assertThat(answer.statusCode()).isEqualTo(400);
                assertThat(answer.body()).contains("invalid timestamp [member=ts, value=\\\"" + text + "\\\"]",
                        "line=2, offset=6");
            }
            // microseconds reach these years, nanoseconds do not
            for (final String text : List.of("1677-09-21T00:12:43.145224191Z", "2262-04-11T23:47:16.854775808Z")) {
                final HttpResponse<String> answer = http.post(server.port(), "/ingest/nanos",
                        good + "{\"n\":2,\"event\":\"" + text + "\"}\n");
                assertThat(answer.statusCode()).isEqualTo(400);
                assertThat(answer.body()).contains("timestamp out of nanosecond range [value=" + text + ']',
                        "\"line\":2");
            }
            assertThat(cdb.run("SELECT count() FROM nanos").getLong(0, 0)).isZero();
        }
    }

    /// A whole number is read in the request's precision by a microsecond table, to the unit and not through a
    /// double, and as nanoseconds by a nanosecond one whatever the precision; one past a long is refused where it
    /// stands.
    @Test
    void numbersKeepTheirPrecision(@TempDir final Path root) throws Exception {
        final long number = 1_780_307_200_000_000_001L;
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, loopback());
             final Http http = new Http()) {
            cdb.run("CREATE TABLE nanos (ts TIMESTAMP_NS, n LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("CREATE TABLE micros (ts TIMESTAMP, n LONG) TIMESTAMP(ts) PARTITION BY DAY");

            assertThat(http.post(server.port(), "/ingest/nanos?precision=ms", "{\"ts\":" + number + "}\n")
                    .statusCode()).isEqualTo(204);
            assertThat(http.post(server.port(), "/ingest/micros?precision=u", "{\"ts\":" + number / 1_000 + "}\n")
                    .statusCode()).isEqualTo(204);
            assertThat(cdb.run("SELECT ts FROM nanos").getLong(0, 0)).isEqualTo(number);
            assertThat(cdb.run("SELECT ts FROM micros").getLong(0, 0))
                    .isEqualTo(Math.floorDiv(number, Timestamps.NANOS_PER_MICRO));

            final HttpResponse<String> past = http.post(server.port(), "/ingest/micros",
                    "\n {\"n\":1,\"ts\":9223372036854775808}\n");
            assertThat(past.statusCode()).isEqualTo(400);
            assertThat(past.body()).contains("invalid timestamp [member=ts, value=9223372036854775808]",
                    "line=2, offset=13");
        }
    }

    // a line for each sample: its text in `member`, and its number in n
    private static String lines(final String member, final List<Sample> samples) {
        final StringBuilder lines = new StringBuilder();
        for (int i = 0; i < samples.size(); i++) {
            lines.append("{\"").append(member).append("\":\"").append(samples.get(i).text).append("\",\"n\":")
                    .append(i).append("}\n");
        }
        return lines.toString();
    }

    private static InetSocketAddress loopback() throws Exception {
        return new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0);
    }

    /// A text and the instant it means.
    private record Sample(String text, String instant) {

        private long micros() {
            final Instant at = Instant.parse(instant);
            return at.getEpochSecond() * 1_000_000L + at.getNano() / 1_000;
        }

        private long nanos() {
            final Instant at = Instant.parse(instant);
            // the seconds of the first instants overflow on their own, and the fraction brings the sum back
            return at.getEpochSecond() * 1_000_000_000L + at.getNano();
        }
    }
}

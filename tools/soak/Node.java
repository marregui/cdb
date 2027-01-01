import java.io.BufferedReader;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The server under test as its clients reach it. The script that started it also kills, restarts and restores it: this
 * class asks for that on the standard output and reads the answers from the standard input.
 */
final class Node implements AutoCloseable {

    /** Past the server's own limit of 60 s for a statement, so the server's answer comes first. */
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(70);

    /** The server is on this machine: a connection takes milliseconds unless the server hangs. */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    /** The rows of a query's answer. A quote inside a text is escaped, so only the answer's own field matches. */
    private static final Pattern COUNT = Pattern.compile("\"count\":(\\d+)");
    /** {@code /ready} does no work, so it answers in milliseconds; after a miss it is asked again. */
    private static final Duration READY_TIMEOUT = Duration.ofSeconds(5);
    /** The script waits up to 20 s for a start and 80 s for a stop; a restore copies the backup between the two. */
    private static final Duration SCRIPT_TIMEOUT = Duration.ofSeconds(300);

    private final BufferedReader answers;
    private final HttpClient http;
    private final String secret;
    /** Written by the thread that runs the timeline, read by every client. */
    private volatile Endpoint endpoint;
    /** Written by the thread that runs the timeline, read by every client; {@code null} before the kill. */
    private volatile Outage outage;

    /** Reads the first server's address and the owner's secret, which {@code secretFile} holds. */
    Node(final BufferedReader answers, final Path secretFile) throws IOException, InterruptedException {
        this.answers = answers;
        endpoint = started();
        secret = Files.readString(secretFile).strip();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(CONNECT_TIMEOUT).build();
    }

    @Override
    public void close() {
        http.shutdownNow();
    }

    /** Runs {@code sql} as a statement. */
    Reply execute(final String sql, final Duration timeout) throws IOException, InterruptedException {
        return post("/query", sql, timeout);
    }

    Reply get(final String path) throws IOException, InterruptedException {
        return send(request(path, REQUEST_TIMEOUT).GET().build());
    }

    /** Kills the server, has it started again and waits until it is ready. */
    Outage killAndRestart() throws IOException, InterruptedException {
        final long killedNanos = System.nanoTime();
        outage = new Outage(killedNanos, 0, 0, false);
        ask("kill");
        expect("restarting");
        final long restartedNanos = System.nanoTime();
        final Endpoint next = started();
        final long deadlineNanos = System.nanoTime() + SCRIPT_TIMEOUT.toNanos();
        while (!ready(next)) {
            if (System.nanoTime() - deadlineNanos > 0) {
                throw new IOException("server is not ready [port=" + next.port + ']');
            }
            Thread.sleep(10);
        }
        // the address before the end of the outage: a request that starts after it reaches the new server
        endpoint = next;
        final Outage over = new Outage(killedNanos, restartedNanos, System.nanoTime(), true);
        outage = over;
        return over;
    }

    long pid() {
        return endpoint.pid;
    }

    Reply post(final String path, final String body, final Duration timeout) throws IOException, InterruptedException {
        return send(request(path, timeout).POST(HttpRequest.BodyPublishers.ofString(body)).build());
    }

    /** Whether the kill can have cut a request or a connection that began at {@code startNanos}. */
    boolean provoked(final long startNanos) {
        final Outage seen = outage;
        return seen != null && (!seen.over || startNanos - seen.readyNanos < 0);
    }

    /** Runs the query {@code sql} over HTTP and counts the rows of its answer. */
    Reply query(final String sql) throws IOException, InterruptedException {
        final Reply reply = get("/exec?query=" + URLEncoder.encode(sql, StandardCharsets.UTF_8));
        final Matcher count = COUNT.matcher(reply.body);
        return new Reply(reply.status, reply.unavailable, reply.body,
                count.find() ? Long.parseLong(count.group(1)) : 0);
    }

    /** Has the server stopped and the backup restored and served; {@code false} when that failed. */
    boolean restore() throws IOException, InterruptedException {
        ask("restore");
        final String answer = answer();
        if (!answer.equals("restored")) {
            return false;
        }
        endpoint = started();
        return true;
    }

    /** Opens a connection of the PostgreSQL wire. */
    Wire wire() throws IOException {
        return new Wire(endpoint.pgPort, secret);
    }

    private String answer() throws IOException, InterruptedException {
        final long deadlineNanos = System.nanoTime() + SCRIPT_TIMEOUT.toNanos();
        while (!answers.ready()) {
            if (System.nanoTime() - deadlineNanos > 0) {
                throw new IOException("no answer from the script [timeoutSeconds=" + SCRIPT_TIMEOUT.toSeconds() + ']');
            }
            Thread.sleep(5);
        }
        return answers.readLine();
    }

    private void ask(final String command) {
        System.out.println(command);
        System.out.flush();
    }

    private void expect(final String expected) throws IOException, InterruptedException {
        final String answer = answer();
        if (!answer.equals(expected)) {
            throw new IOException("unexpected answer from the script [expected=" + expected + ", answer=" + answer
                    + ']');
        }
    }

    private boolean ready(final Endpoint candidate) throws InterruptedException {
        try {
            return http.send(HttpRequest.newBuilder(candidate.uri("/ready")).timeout(READY_TIMEOUT).build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode() == 200;
        } catch (final IOException _) {
            // not listening yet
            return false;
        }
    }

    private HttpRequest.Builder request(final String path, final Duration timeout) {
        return HttpRequest.newBuilder(endpoint.uri(path)).timeout(timeout).header("Authorization", "Bearer " + secret);
    }

    private Reply send(final HttpRequest request) throws IOException, InterruptedException {
        final HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        return new Reply(response.statusCode(), response.headers().firstValue("Cdb-Unavailable").orElse(""),
                response.body(), 0);
    }

    private Endpoint started() throws IOException, InterruptedException {
        final String answer = answer();
        final String[] fields = answer.split(" ");
        if (fields.length != 4 || !fields[0].equals("started")) {
            throw new IOException("server did not start [answer=" + answer + ']');
        }
        return new Endpoint(Integer.parseInt(fields[1]), Integer.parseInt(fields[2]), Long.parseLong(fields[3]));
    }

    /** When the server was killed, started again and ready, by {@link System#nanoTime()}. */
    record Outage(long killedNanos, long restartedNanos, long readyNanos, boolean over) {

        double downMillis() {
            return (readyNanos - killedNanos) / 1e6;
        }

        double recoveryMillis() {
            return (readyNanos - restartedNanos) / 1e6;
        }
    }

    /**
     * An answer. {@code unavailable} is why it is a 503, empty for any other; {@code rows} is 0 for anything but a
     * query.
     */
    record Reply(int status, String unavailable, String body, long rows) {

        String describe() {
            return "status=" + status + ", unavailable=" + unavailable + ", body="
                    + body.substring(0, Math.min(300, body.length())).strip();
        }

        /** Whether this refuses a read because writes were not applied in the time it waited for them. */
        boolean notApplied() {
            return unavailable.equals("not-applied");
        }
    }

    private record Endpoint(int port, int pgPort, long pid) {

        private URI uri(final String path) {
            return URI.create("http://127.0.0.1:" + port + path);
        }
    }
}

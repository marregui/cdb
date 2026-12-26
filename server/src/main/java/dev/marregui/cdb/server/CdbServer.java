package dev.marregui.cdb.server;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.lang.System.Logger.Level;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import javax.net.ssl.SSLContext;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbHealth;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.server.ingest.CommitQueue;
import dev.marregui.cdb.internal.server.ingest.IlpException;
import dev.marregui.cdb.internal.server.ingest.IlpParser;
import dev.marregui.cdb.internal.server.ingest.JsonLines;
import dev.marregui.cdb.internal.server.ingest.Precision;
import dev.marregui.cdb.internal.server.wire.Access;
import dev.marregui.cdb.internal.server.wire.ArrowWriter;
import dev.marregui.cdb.internal.server.wire.JsonWriter;
import dev.marregui.cdb.internal.server.wire.Limits;
import dev.marregui.cdb.internal.server.wire.Metrics;
import dev.marregui.cdb.internal.server.wire.PgSql;
import dev.marregui.cdb.internal.server.wire.QueryBody;
import dev.marregui.cdb.internal.server.wire.ReadLag;
import dev.marregui.cdb.internal.server.wire.ResponseBound;
import dev.marregui.cdb.internal.server.wire.Role;
import dev.marregui.cdb.internal.server.wire.Rows;
import dev.marregui.cdb.internal.sql.Ast;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.IngestKind;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.vector.QueryMemory;

/**
 * cdb over HTTP. A query sent to {@code GET /exec?query=…} returns JSON with
 * {@code query}, {@code columns} with {@code name} and {@code type}, {@code timestamp},
 * {@code dataset} and {@code count}. A SQL error from the engine returns {@code {"query","error","position"}}
 * with status 400.
 * {@code POST /write} takes line protocol (204 on success). {@code POST /query} takes the statement in its body and
 * answers as {@code /exec} does; {@code POST /ingest/<table>} takes JSON lines and answers as {@code /write} does.
 * {@code /arrow} takes a query as either of the two and answers its rows as an Arrow stream ({@link ArrowWriter}),
 * sent as the query finds them: no row limit holds, as no answer is kept, and {@link Limits#QUERY_DEADLINE_MILLIS}
 * bounds the time to the next batch, not the whole.
 * {@code GET /ready} tells a probe whether the store is open and takes writes, without a secret and without naming a
 * table; {@code GET /metrics} answers {@link Metrics} to either secret.
 * Started and stopped by its owner; one per Cdb.
 *
 * <p>{@code /exec} takes {@code limit=n} (at most n rows), {@code limit=lo,hi} (rows lo to hi, counted from 1) and
 * {@code max_lag_ms=n} (the query's reads may lag the answered commits by at most n milliseconds; refused when negative
 * or not a number), and accepts and ignores {@code count} and {@code nm}. A request with no query text returns 200 with
 * {@code "error":"empty query"}. A {@code /write} body is parsed whole before its first row reaches the store, so a
 * malformed line (400, with its line and offset) writes nothing; a row the store refuses (400, with its line) writes
 * none of its table's rows of the body. Concurrent bodies for one table are written together in one commit, different
 * tables in parallel ({@link CommitQueue}); a body that touches several tables is written table by table, not
 * atomically across them, and answers when every table is done. {@code /write?durable=true} answers 204 only once its
 * rows are durable, waiting a bounded time for the store's log force: 202 when the wait runs out and 500 ("commit in
 * doubt") when the force failed, the rows written either way; {@code durable=false} or none answers once they are
 * committed. Each request runs on a virtual thread of its own; past {@link Limits#MAX_REQUESTS} in flight, a new
 * connection is closed unanswered.
 *
 * <p>Started with {@link Secrets}, a request carries {@code Authorization: Bearer <secret>}: none or a wrong one is
 * answered 401, the read-only secret on a statement that is not a query, {@code SHOW} or {@code EXPLAIN}, or on
 * {@code /write}, 403. Bound to a loopback address, a request whose {@code Host} is not {@code 127.0.0.1},
 * {@code localhost} or {@code [::1]} with the server's port is answered 403, so a page that renamed its host to the
 * loopback address reaches nothing; a request with an {@code Origin}, which only a browser sends, is answered 403
 * wherever the server is bound. Each refusal keeps the endpoint's JSON error shape. A query runs at most
 * {@link Limits#QUERY_DEADLINE_MILLIS}, then is cancelled by a platform scheduler and answered 408; a
 * {@code BACKUP} has no deadline. A query result over {@link Limits#MAX_ROWS}
 * rows, however many {@code limit} asked for, is answered 400 rather than cut short; the {@code /write} bodies being
 * read and written at once hold at most {@link Limits#BODY_BUDGET_BYTES}, and a body that cannot get its share within
 * {@link Limits#BODY_WAIT_MILLIS} is answered 503. A log line names a request by its path, never by its query. A
 * result is answered chunked, written as it is formatted, and a failure once it is under way drops the connection
 * rather than end the answer as if whole; a body of up to {@link Limits#POOLED_BODY_BYTES} is read into buffers of
 * {@link Limits#BODY_CHUNK_BYTES} the server keeps for the next one, while enough of {@link #POOLED_BODIES} are free,
 * and holds the buffers' size of the budget.
 */
public final class CdbServer implements AutoCloseable {

    /** Not measured: a statement of the kit's is a few KiB; a megabyte leaves room for a document or two as params. */
    static final int MAX_QUERY_BYTES = 1 << 20;
    /**
     * Body buffers the server makes and keeps, 16 MiB in all, a quarter of {@link Limits#BODY_BUDGET_BYTES}: one in use
     * holds its size of the budget, an idle one none. Not measured: the kit's clients send one write at a time per
     * process, so a few cover them; a write while too few are free reads its body into an array of its own, as a
     * longer body does.
     */
    static final int POOLED_BODIES = 64;
    /** The buffers a body of unknown length takes: those of the longest pooled body. */
    private static final int UNKNOWN_LENGTH_CHUNKS = Limits.POOLED_BODY_BYTES / Limits.BODY_CHUNK_BYTES;
    private static final String BEARER = "Bearer ";
    /** What a request ends with when its own answer failed for want of memory; made while there is some. */
    private static final IOException FAILED = new IOException("could not answer request, see the errors logged");
    /** How often a request that ran out of heap looks for room again; not measured. */
    private static final long HEAP_POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(10L);
    /** Room enough for an error's log line and answer, a few KiB each. */
    private static final int HEAP_ROOM_BYTES = 64 << 10;
    /** The longest such a request waits: a heap still full by then is not about to empty. Not measured. */
    private static final long HEAP_WAIT_NANOS = TimeUnit.SECONDS.toNanos(5L);
    private static final String JSON = "application/json; charset=utf-8";
    private static final String NDJSON = "application/x-ndjson; charset=utf-8";
    private static final String INGEST = "/ingest/";
    private static final System.Logger LOG = System.getLogger(CdbServer.class.getName());
    /** Not measured: a query of the corpus runs in milliseconds; one second lets the ones in flight answer. */
    private static final int STOP_DELAY_SECONDS = 1;
    // written by the threads of requests that ran out of heap, read by none: a field, so that the array is made
    private static volatile byte[] room;

    private final Admission admission;
    private final BodyBuffers bodies;
    private final CommitQueue commits;
    private final Metrics metrics;
    private final int port;
    private final HttpServer server;
    private boolean closed;

    private CdbServer(final HttpServer server, final Admission admission, final CommitQueue commits,
            final BodyBuffers bodies, final Metrics metrics) {
        this.server = server;
        this.admission = admission;
        this.commits = commits;
        this.bodies = bodies;
        this.metrics = metrics;
        this.port = server.getAddress().getPort();
    }

    /** Serves {@code cdb} on {@code address} until {@link #close()}, to every client. */
    public static CdbServer start(final Cdb cdb, final InetSocketAddress address) {
        return start(new CdbBackend(cdb), address);
    }

    /** Serves {@code cdb} on {@code address} until {@link #close()}, to a client with one of {@code secrets}. */
    public static CdbServer start(final Cdb cdb, final InetSocketAddress address, final Secrets secrets) {
        return start(new CdbBackend(cdb), address, secrets, Bounds.DEFAULT, null);
    }

    /**
     * Serves {@code cdb} on {@code address} until {@link #close()}, to a client with one of {@code secrets}, over HTTPS
     * with {@code tls}'s identity; {@code tls} null serves plain HTTP. A plain request to an HTTPS port fails its
     * handshake.
     */
    public static CdbServer start(final Cdb cdb, final InetSocketAddress address, final Secrets secrets,
            final SSLContext tls) {
        return start(new CdbBackend(cdb), address, secrets, Bounds.DEFAULT, tls);
    }

    /**
     * Sets the JDK HTTP server's bounds from {@link Limits}, each unless already set: the time to read a request, the
     * open connections. The JDK reads them once, when its first server is made, so a launcher calls this before it
     * starts one. The time to write a response is this server's own bound ({@link Limits#RESPONSE_WRITE_MILLIS}).
     */
    public static void applyJdkLimits() {
        unlessSet("sun.net.httpserver.maxReqTime", Integer.toString(Limits.HTTP_MAX_REQUEST_SECONDS));
        unlessSet("jdk.httpserver.maxConnections", Integer.toString(Limits.HTTP_MAX_CONNECTIONS));
    }

    /** The port served, the real one when started on port 0. */
    public int port() {
        return port;
    }

    /**
     * Stops serving; idempotent. Requests in flight get {@link #STOP_DELAY_SECONDS} to answer; the writes already
     * queued are then committed, a write queued after it is refused (400).
     */
    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        admission.stopping = true;
        try {
            server.stop(STOP_DELAY_SECONDS);
        } finally {
            commits.close();
            admission.close();
        }
        LOG.log(Level.INFO, "stopped serving cdb [port=" + port + ']');
    }

    /** The {@code /write} batches of {@code table} waiting for their commit. */
    @TestOnly
    int queued(final String table) {
        return commits.queued(table);
    }

    /** The body buffers kept for the next {@code /write}, at most {@link #POOLED_BODIES}. */
    @TestOnly
    int pooledBodies() {
        return bodies.pooled();
    }

    /** The body buffers made so far, at most {@link #POOLED_BODIES}. */
    @TestOnly
    int madeBodies() {
        return bodies.made();
    }

    /** The length of the longest body buffer kept for the next {@code /write}, 0 when none is. */
    @TestOnly
    int longestPooledBody() {
        return bodies.longest();
    }

    /** What {@code GET /metrics} shows, for a {@link PgServer} to count in. */
    Metrics metrics() {
        return metrics;
    }

    static CdbServer start(final Backend backend, final InetSocketAddress address) {
        return start(backend, address, null, Bounds.DEFAULT, null);
    }

    /** Serves {@code backend} to a client with one of {@code secrets} (any client when null) within {@code bounds}. */
    static CdbServer start(final Backend backend, final InetSocketAddress address, final Secrets secrets,
            final Bounds bounds) {
        return start(backend, address, secrets, bounds, null);
    }

    // over HTTPS when tls is not null
    private static CdbServer start(final Backend backend, final InetSocketAddress address, final Secrets secrets,
            final Bounds bounds, final SSLContext tls) {
        final CommitQueue commits = new CommitQueue(backend::appender);
        final BodyBuffers bodies = new BodyBuffers();
        // fair, so a large body waiting for its share is not passed over by smaller ones until its wait runs out
        final Semaphore budget = new Semaphore(Math.toIntExact(bounds.bodyBudgetBytes()), true);
        HttpServer server = null;
        Admission admission = null;
        // the JDK sends the head and the body of an answer apart; without TCP_NODELAY, Linux holds the body back until
        // the client confirms the head, 40 ms on a kept connection. Read once, as the JVM's first HTTP server is made
        unlessSet("sun.net.httpserver.nodelay", "true");
        try {
            if (tls == null) {
                server = HttpServer.create(address, 0);
            } else {
                final HttpsServer https = HttpsServer.create(address, 0);
                server = https;
                https.setHttpsConfigurator(new HttpsConfigurator(tls));
            }
            final InetSocketAddress bound = server.getAddress();
            final Metrics metrics = new Metrics();
            final Admission requests = new Admission(bound.getPort(), bounds.responseWriteMillis(), metrics);
            admission = requests;
            final Gate gate = new Gate(secrets, bound.getAddress().isLoopbackAddress(), bound.getPort());
            // a probe holds no secret, and learns no more than that the server works
            final Gate open = new Gate(null, gate.loopback(), gate.port());
            server.setExecutor(requests);
            server.createContext("/exec",
                    guarded(exchange -> counted(exchange, gate, metrics, Metrics.Endpoint.EXEC,
                            role -> exec(backend, requests, bounds, role, exchange))));
            server.createContext("/write",
                    guarded(exchange -> counted(exchange, gate, metrics, Metrics.Endpoint.WRITE,
                            role -> write(backend, commits, bodies, budget, bounds, role, exchange))));
            server.createContext("/query",
                    guarded(exchange -> counted(exchange, gate, metrics, Metrics.Endpoint.QUERY,
                            role -> query(backend, requests, budget, bounds, role, exchange))));
            server.createContext("/ingest",
                    guarded(exchange -> counted(exchange, gate, metrics, Metrics.Endpoint.INGEST,
                            role -> ingest(backend, requests, commits, budget, bounds, role, exchange))));
            server.createContext("/arrow",
                    guarded(exchange -> counted(exchange, gate, metrics, Metrics.Endpoint.ARROW,
                            role -> arrow(backend, requests, budget, bounds, role, exchange))));
            server.createContext("/ready",
                    guarded(exchange -> handle(exchange, open, _ -> ready(backend, exchange))));
            server.createContext("/metrics",
                    guarded(exchange -> handle(exchange, gate, _ -> metrics(backend, metrics, exchange))));
            requests.deadlines.prestartCoreThread();
            server.start();
            LOG.log(Level.INFO, "serving cdb [address=" + server.getAddress() + ']');
            return new CdbServer(server, admission, commits, bodies, metrics);
        } catch (final IOException e) {
            abandon(server, admission);
            throw new CdbException("could not serve cdb [address=" + address + ']', e);
        } catch (final RuntimeException | Error e) {
            abandon(server, admission);
            throw e;
        }
    }

    private static void abandon(final HttpServer server, final Admission admission) {
        try {
            if (server != null) {
                server.stop(0);
            }
        } finally {
            if (admission != null) {
                admission.close();
            }
        }
    }

    private static void unlessSet(final String property, final String value) {
        if (System.getProperty(property) == null) {
            System.setProperty(property, value);
        }
    }

    // handle, its request counted once it ends; one whose answer was cut short, by a failure or by its client,
    // leaves handle with an exception
    private static void counted(final HttpExchange exchange, final Gate gate, final Metrics metrics,
            final Metrics.Endpoint endpoint, final Handler handler) throws IOException {
        final long startNanos = System.nanoTime();
        boolean answered = false;
        try {
            handle(exchange, gate, handler);
            answered = true;
        } finally {
            metrics.count(endpoint, exchange.getResponseCode(), answered, System.nanoTime() - startNanos);
        }
    }

    // every exchange is answered and closed: a handler that throws would leave the client without a status. An answer
    // whose status went out before its handler failed is left open instead, as closing it would end its chunked body
    // as if whole: the exception thrown makes the JDK's server drop the connection, so its client sees the answer
    // fail. The log names the path alone: the query string holds the statement, which may carry what its client keeps
    // to itself
    private static void handle(final HttpExchange exchange, final Gate gate, final Handler handler)
            throws IOException {
        // what runs from here, a statement or a commit, has bounds of its own; writeBounded starts the response's
        Admission.REQUEST.get().response.end();
        try {
            final Role role = admit(exchange, gate);
            if (role != Role.NONE) {
                handler.run(role);
            }
        } catch (final RuntimeException | Error e) {
            if (e instanceof OutOfMemoryError) {
                awaitHeap();
            }
            LOG.log(Level.WARNING, "could not answer request [path=" + exchange.getRequestURI().getPath() + ']', e);
            if (exchange.getResponseCode() >= 0) {
                throw new IOException("cut answer short [path=" + exchange.getRequestURI().getPath() + ']', e);
            }
            send(exchange, 500, JsonWriter.error("", "could not answer request [error=" + e + ']', -1));
        }
        exchange.close();
    }

    // no Error reaches the JDK's server: it rethrows one with the connection still counted, and refuses every
    // connection once as many are. The exception thrown instead is made beforehand, and the JDK's close of the
    // connection takes a little memory too, so both wait until there is some
    private static HttpHandler guarded(final HttpHandler handler) {
        return exchange -> {
            try {
                handler.handle(exchange);
            } catch (final Error _) {
                awaitHeap();
                throw FAILED;
            }
        };
    }

    // returns once the heap has a little room, or after HEAP_WAIT_NANOS without
    static void awaitHeap() {
        final long startNanos = System.nanoTime();
        boolean full = false;
        while (System.nanoTime() - startNanos < HEAP_WAIT_NANOS) {
            try {
                if (full) {
                    // a virtual thread's park allocates as well, so it may fail like the array
                    LockSupport.parkNanos(HEAP_POLL_NANOS);
                }
                room = new byte[HEAP_ROOM_BYTES];
                room = null;
                return;
            } catch (final OutOfMemoryError _) {
                full = true;
            }
        }
    }

    // the client's role, or NONE once the request is answered: a browser's request (it alone sends Origin) and one for
    // a host name other than loopback's are refused before the secret is read
    private static Role admit(final HttpExchange exchange, final Gate gate) throws IOException {
        final Headers headers = exchange.getRequestHeaders();
        final String origin = headers.getFirst("Origin");
        if (origin != null) {
            return refuse(exchange, 403, "refuse request from a browser page [origin=" + origin + ']');
        }
        if (gate.loopback() && !gate.isLoopbackHost(headers.get("Host"))) {
            return refuse(exchange, 403, "refuse request for a host other than loopback [host="
                    + headers.getFirst("Host") + ']');
        }
        if (gate.secrets() == null) {
            return Role.OWNER;
        }
        final Role role = gate.secrets().roleOf(bearer(headers.getFirst("Authorization")));
        if (role == Role.NONE) {
            exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer realm=\"cdb\"");
            return refuse(exchange, 401, "refuse request without a valid secret");
        }
        return role;
    }

    // the secret of an Authorization header of the Bearer scheme, whose name any case matches; null otherwise
    private static String bearer(final String authorization) {
        if (authorization == null || !authorization.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
            return null;
        }
        return authorization.substring(BEARER.length());
    }

    // answers the refusal in the endpoint's error shape; always NONE
    private static Role refuse(final HttpExchange exchange, final int status, final String message)
            throws IOException {
        final String path = exchange.getRequestURI().getPath();
        LOG.log(Level.DEBUG, () -> "refuse request [path=" + path + ", status=" + status + ']');
        final String context = exchange.getHttpContext().getPath();
        send(exchange, status, context.equals("/write") || context.equals("/ingest")
                ? JsonWriter.writeError(message, 0) : JsonWriter.error("", message, -1));
        return Role.NONE;
    }

    private static void exec(final Backend backend, final Admission admission, final Bounds bounds, final Role role,
            final HttpExchange exchange) throws IOException {
        if (!refused(exchange, "/exec", "GET")) {
            answerParameter(backend, admission, bounds, role, exchange, Format.QUESTDB);
        }
    }

    /**
     * {@code /arrow}: a query's rows as an Arrow stream ({@link ArrowWriter}), sent as they are found. {@code GET}
     * takes the parameters of {@code /exec}, {@code POST} the body of {@code /query}, and an error before the first
     * byte is answered as each of those answers it.
     */
    private static void arrow(
            final Backend backend,
            final Admission admission,
            final Semaphore budget,
            final Bounds bounds,
            final Role role,
            final HttpExchange exchange
    ) throws IOException {
        if (refused(exchange, "/arrow", "GET", "POST")) {
            return;
        }
        if (exchange.getRequestMethod().equals("GET")) {
            answerParameter(backend, admission, bounds, role, exchange, Format.ARROW);
        } else {
            answerBody(backend, admission, budget, bounds, role, exchange, Format.ARROW);
        }
    }

    // answers the statement of the query parameter
    private static void answerParameter(final Backend backend, final Admission admission, final Bounds bounds,
            final Role role, final HttpExchange exchange, final Format format) throws IOException {
        final String query;
        final String limit;
        final String lag;
        try {
            query = parameter(exchange, "query");
            limit = parameter(exchange, "limit");
            lag = parameter(exchange, "max_lag_ms");
        } catch (final CdbException e) {
            send(exchange, 400, JsonWriter.error("", e.getMessage(), -1));
            return;
        }
        if (query == null || query.isBlank()) {
            // QuestDB answers a request with no query text 200, the error in the body
            send(exchange, 200, JsonWriter.emptyQuery(query == null ? "" : query));
            return;
        }
        answer(backend, admission, bounds, role, exchange, PgSql.Located.of(query), limit, lag, format);
    }

    /**
     * {@code POST /query}: the statement in the body ({@link QueryBody}), answered as {@code /exec} answers, a
     * {@code JSON} column as the JSON it holds; {@code format=ndjson} answers JSON lines ({@link JsonWriter#lines}).
     * A position in an error counts characters of the {@code sql} the client sent.
     */
    private static void query(
            final Backend backend,
            final Admission admission,
            final Semaphore budget,
            final Bounds bounds,
            final Role role,
            final HttpExchange exchange
    ) throws IOException {
        if (refused(exchange, "/query", "POST")) {
            return;
        }
        final String format;
        try {
            format = parameter(exchange, "format");
        } catch (final CdbException e) {
            send(exchange, 400, JsonWriter.error("", e.getMessage(), -1));
            return;
        }
        if (format != null && !format.equals("json") && !format.equals("ndjson")) {
            send(exchange, 400, JsonWriter.error("", "invalid format [format=" + format + ", allowed=json|ndjson]",
                    -1));
            return;
        }
        answerBody(backend, admission, budget, bounds, role, exchange,
                "ndjson".equals(format) ? Format.LINES : Format.JSON);
    }

    // answers the statement of the body, a QueryBody
    private static void answerBody(
            final Backend backend,
            final Admission admission,
            final Semaphore budget,
            final Bounds bounds,
            final Role role,
            final HttpExchange exchange,
            final Format format
    ) throws IOException {
        final String limit;
        final String lag;
        try {
            limit = parameter(exchange, "limit");
            lag = parameter(exchange, "max_lag_ms");
        } catch (final CdbException e) {
            send(exchange, 400, JsonWriter.error("", e.getMessage(), -1));
            return;
        }
        // the body holds its share of the write budget while it is read and bound, as a /write body does
        final long declared = declaredLength(exchange);
        final int share = (int) Math.min(declared < 0L ? MAX_QUERY_BYTES + 1L : Math.min(declared,
                MAX_QUERY_BYTES + 1L), bounds.bodyBudgetBytes());
        if (!acquire(budget, share, bounds)) {
            send(exchange, 503, JsonWriter.error("", "refuse body while the body budget is in use [budgetBytes="
                    + bounds.bodyBudgetBytes() + ", waitedMillis=" + bounds.bodyWaitMillis() + ']', -1));
            return;
        }
        final PgSql.Located located;
        try {
            final byte[] body = exchange.getRequestBody().readNBytes(MAX_QUERY_BYTES + 1);
            if (body.length > MAX_QUERY_BYTES) {
                send(exchange, 413, JsonWriter.error("", "refuse body over the limit [limit=" + MAX_QUERY_BYTES + ']',
                        -1));
                return;
            }
            located = QueryBody.parse(body, body.length);
        } catch (final CdbException e) {
            // an unbound $n carries its place in the sent sql
            send(exchange, 400, JsonWriter.error("", e.getMessage(), e.position()));
            return;
        } finally {
            budget.release(share);
        }
        if (located.client().isBlank()) {
            send(exchange, 400, JsonWriter.error(located.client(), "empty query", -1));
            return;
        }
        answer(backend, admission, bounds, role, exchange, located, limit, lag, format);
    }

    // runs located's statement and answers it in format, once the role may run it and limit is valid; the query's
    // memory is held until the answer is written, as its rows are
    private static void answer(
            final Backend backend,
            final Admission admission,
            final Bounds bounds,
            final Role role,
            final HttpExchange exchange,
            final PgSql.Located located,
            final String limit,
            final String lag,
            final Format format
    ) throws IOException {
        QueryMemory.<Void, IOException>scoped(() -> {
            answerCounted(backend, admission, bounds, role, exchange, located, limit, lag, format);
            return null;
        });
    }

    private static void answerCounted(
            final Backend backend,
            final Admission admission,
            final Bounds bounds,
            final Role role,
            final HttpExchange exchange,
            final PgSql.Located located,
            final String limit,
            final String lag,
            final Format format
    ) throws IOException {
        final String query = located.client();
        if (role == Role.READ_ONLY && !Access.readOnly(located.sql())) {
            send(exchange, 403, JsonWriter.error(query, "refuse a statement that changes the store with the read-only"
                    + " secret", -1));
            return;
        }
        if (format == Format.ARROW && !Access.readOnly(located.sql())) {
            send(exchange, 400, JsonWriter.error(query, "refuse a statement that changes the store [path=/arrow]", -1));
            return;
        }
        final int requested = maxRows(limit);
        if (requested < 0) {
            send(exchange, 400, JsonWriter.error(query, "invalid limit [limit=" + limit + ']', -1));
            return;
        }
        if (format != Format.ARROW) {
            answerRun(backend, admission, bounds, exchange, located, limit, lag, requested, format);
            return;
        }
        if (!admission.startStream()) {
            send(exchange, 503, JsonWriter.error(query, "refuse a stream over the limit of streams at once [limit="
                    + Limits.MAX_ARROW_STREAMS + ']', -1));
            return;
        }
        try {
            answerRun(backend, admission, bounds, exchange, located, limit, lag, requested, format);
        } finally {
            admission.endStream();
        }
    }

    // runs the statement, no longer than its deadline, and answers it; requested is the row bound limit names
    private static void answerRun(
            final Backend backend,
            final Admission admission,
            final Bounds bounds,
            final HttpExchange exchange,
            final PgSql.Located located,
            final String limit,
            final String lag,
            final int requested,
            final Format format
    ) throws IOException {
        final String query = located.client();
        // a query that asks for every row, or more than the bound, reads one row past it: a result over the bound is
        // refused rather than cut short, so a client never takes part of an answer for the whole
        final int maxRows = requested == 0 || requested > bounds.maxRows() ? bounds.maxRows() + 1 : requested;
        final Deadline deadline = new Deadline(admission,
                Limits.deadlineMillis(located.sql(), bounds.queryDeadlineMillis()));
        deadline.start();
        final Rows rows;
        try {
            if (format == Format.ARROW) {
                // every row the client asked for, as none is kept
                final ArrowAnswer answer = new ArrowAnswer(deadline, exchange);
                backend.stream(located.sql(), offset(limit), requested, ReadLag.parse("max_lag_ms", lag),
                        deadline.cancel, answer);
                answer.end();
                return;
            }
            rows = backend.run(located.sql(), offset(limit), maxRows, ReadLag.parse("max_lag_ms", lag),
                    deadline.cancel);
        } catch (final CdbException e) {
            if (exchange.getResponseCode() >= 0) {
                // part of the answer is out: handle logs the reason and drops the connection
                throw e.isCancellation() ? new CdbException(deadline.cancelled(), e) : e;
            }
            if (e.isCancellation()) {
                // the deadline's cancel is answered 408; a sooner one, as the server stops, 503
                send(exchange, deadline.passed() ? 408 : 503, JsonWriter.error(query, deadline.cancelled(), -1));
            } else {
                // a query the others left no memory for may run when they end, and one that came before the commits
                // it waits for were applied may see them later; any other fails again.
                // GET keeps the position /exec always answered; a body's counts characters of the sent text
                final int status = e.isMemoryBusy() || e.isNotYetApplied() ? 503 : 400;
                send(exchange, status, JsonWriter.error(query, e.getMessage(),
                        exchange.getRequestMethod().equals("GET") ? e.position() : located.offset(e.position())));
            }
            return;
        } finally {
            deadline.end();
        }
        if (rows.updateCount() < 0L && rows.rowCount() > bounds.maxRows()) {
            send(exchange, 400, JsonWriter.error(query, "refuse result over the row limit [limit=" + bounds.maxRows()
                    + ']', -1));
            return;
        }
        // chunked, as the answer's length is known only once it is written: no copy of it is held whole. Closed only
        // once written whole, as the close ends the body; a failure leaves it open for handle to drop
        exchange.getResponseHeaders().set("Content-Type", format == Format.LINES ? NDJSON : JSON);
        writeBounded(() -> {
            exchange.sendResponseHeaders(200, 0);
            final Writer out = new OutputStreamWriter(exchange.getResponseBody(), StandardCharsets.UTF_8);
            switch (format) {
                case QUESTDB -> JsonWriter.result(query, rows, offset(limit), out);
                case JSON -> JsonWriter.result(query, rows, offset(limit), true, out);
                case LINES -> JsonWriter.lines(query, rows, out);
                case ARROW -> throw new IllegalStateException("cannot answer a stream whole");
            }
            out.close();
        });
    }

    /**
     * The row bound of QuestDB's {@code limit} parameter, after the rows {@link #offset(String)} skips: {@code n}, or
     * {@code lo,hi} (rows lo to hi, counted from 1, as QuestDB reads it; {@code 0,n} as the kit's {@code qdb} sends
     * it); 0 when absent or {@code lo,} with no upper bound or one that is no number; 1 when {@code hi} is below
     * {@code lo} or 0, as QuestDB serves the first row before it checks the bound; -1 when {@code lo} or a lone
     * {@code n} is no number or negative.
     */
    static int maxRows(final String limit) {
        if (limit == null) {
            return 0;
        }
        final int comma = limit.indexOf(',');
        try {
            if (comma < 0) {
                return Math.max(-1, Integer.parseInt(limit.strip()));
            }
            final long skipped = Math.max(0L, Long.parseLong(limit.substring(0, comma).strip()) - 1L);
            final String upper = limit.substring(comma + 1).strip();
            if (upper.isEmpty()) {
                return 0;
            }
            final int hi;
            try {
                hi = Integer.parseInt(upper);
            } catch (final NumberFormatException _) {
                return 0;
            }
            if (hi < 0) {
                return -1;
            }
            return hi < skipped + 1L ? 1 : (int) (hi - skipped);
        } catch (final NumberFormatException _) {
            return -1;
        }
    }

    /**
     * The rows {@code limit=lo,hi} skips: {@code lo - 1}, as QuestDB counts rows from 1; 0 when there is no such form.
     */
    static long offset(final String limit) {
        final int comma = limit == null ? -1 : limit.indexOf(',');
        if (comma < 0) {
            return 0L;
        }
        try {
            return Math.max(0L, Long.parseLong(limit.substring(0, comma).strip()) - 1L);
        } catch (final NumberFormatException _) {
            return 0L;
        }
    }

    private static void write(
            final Backend backend,
            final CommitQueue commits,
            final BodyBuffers bodies,
            final Semaphore budget,
            final Bounds bounds,
            final Role role,
            final HttpExchange exchange
    ) throws IOException {
        if (refused(exchange, "/write", "POST")) {
            return;
        }
        if (role == Role.READ_ONLY) {
            send(exchange, 403, JsonWriter.writeError("refuse line-protocol writes with the read-only secret", 0));
            return;
        }
        final Precision precision;
        final String durable;
        final String create;
        final IngestKind kind;
        try {
            final String requestedPrecision = parameter(exchange, "precision");
            precision = Precision.of(requestedPrecision);
            kind = requestedPrecision != null && precision == Precision.NANOS ? IngestKind.ILP_NANOS : IngestKind.ILP;
            durable = flag(exchange, "durable");
            create = flag(exchange, "create");
        } catch (final CdbException | IllegalArgumentException e) {
            send(exchange, 400, JsonWriter.writeError(e.getMessage(), 0));
            return;
        }
        // create=false: a row for a table that does not exist is refused, so a writer whose table carries its own DDL
        // (partitioning, TTL) makes it again rather than have the line protocol make it by day with no TTL
        receive("false".equals(create) ? backend : null, commits, bodies, budget, bounds, exchange,
                (bytes, length, out, nowMicros) -> IlpParser.parse(bytes, length, out, precision, nowMicros),
                "true".equals(durable), kind);
    }

    /**
     * {@code POST /ingest/<table>}: rows of {@code table} as JSON lines ({@link JsonLines}), written as a
     * {@code /write} body is, in one commit. {@code ts} names the timestamp member ({@code ts} by default),
     * {@code precision} the unit of a numeric one ({@code ms} by default); {@code doc=<column>} stores each line whole
     * in that {@code JSON} column, the table and the column made first when missing (unless {@code create=false}), so
     * they stay made when the body is then refused.
     */
    private static void ingest(
            final Backend backend,
            final Admission admission,
            final CommitQueue commits,
            final Semaphore budget,
            final Bounds bounds,
            final Role role,
            final HttpExchange exchange
    ) throws IOException {
        final String path = exchange.getRequestURI().getPath();
        if (!path.startsWith(INGEST) || path.length() == INGEST.length() || path.indexOf('/', INGEST.length()) >= 0) {
            send(exchange, 404, JsonWriter.writeError("unknown path, expected /ingest/<table> [path=" + path + ']',
                    0));
            return;
        }
        if (!exchange.getRequestMethod().equals("POST")) {
            send(exchange, 405, JsonWriter.writeError("unsupported method [method=" + exchange.getRequestMethod()
                    + ", allowed=POST]", 0));
            return;
        }
        if (role == Role.READ_ONLY) {
            send(exchange, 403, JsonWriter.writeError("refuse ingest with the read-only secret", 0));
            return;
        }
        final String table = path.substring(INGEST.length());
        final JsonLines lines;
        final String document;
        final String durable;
        final String create;
        try {
            final String ts = parameter(exchange, "ts");
            final String precision = parameter(exchange, "precision");
            document = parameter(exchange, "doc");
            durable = flag(exchange, "durable");
            create = flag(exchange, "create");
            if (document != null && (document.isEmpty() || !plainName(table) || !plainName(document))) {
                throw new CdbException("refuse a table or document name with a quote or control character [table="
                        + table + ", doc=" + document + ']', -1);
            }
            lines = new JsonLines(table, ts == null || ts.isEmpty() ? "ts" : ts,
                    Precision.of(precision == null || precision.isEmpty() ? "ms" : precision), document);
        } catch (final CdbException | IllegalArgumentException e) {
            send(exchange, 400, JsonWriter.writeError(e.getMessage(), 0));
            return;
        }
        if (document != null) {
            try {
                makeDocumentTable(backend, admission, bounds, table, document, !"false".equals(create));
            } catch (final CdbException e) {
                send(exchange, 400, JsonWriter.writeError(e.getMessage(), 0));
                return;
            }
        }
        // no pooled buffers: the body is read into one array of its own, which the budget counts, as JsonLines reads
        // one array
        receive("false".equals(create) ? backend : null, commits, null, budget, bounds, exchange,
                (bytes, length, out, nowMicros) -> lines.parse(bytes[0], length, out, nowMicros),
                "true".equals(durable), IngestKind.JSON);
    }

    // the table with a JSON column for documents, partitioned by day as the appender makes one, when create; the
    // column whenever the table exists without it, as the appender would make it VARCHAR; names are quoted, so
    // plainName keeps quotes out
    private static void makeDocumentTable(
            final Backend backend,
            final Admission admission,
            final Bounds bounds,
            final String table,
            final String document,
            final boolean create
    ) {
        // under a query's deadline, as a statement sent to /exec runs
        final CdbCancel cancel = new CdbCancel();
        final Runnable ended = admission.watch(cancel, bounds.queryDeadlineMillis());
        try {
            if (create) {
                backend.run("CREATE TABLE IF NOT EXISTS \"" + table + "\" (\"" + document
                        + "\" JSON, timestamp TIMESTAMP) TIMESTAMP(timestamp) PARTITION BY DAY", 0L, 0, null, cancel);
            }
            if (backend.exists(table)) {
                backend.run("ALTER TABLE \"" + table + "\" ADD COLUMN IF NOT EXISTS \"" + document + "\" JSON", 0L,
                        0, null, cancel);
            }
        } finally {
            ended.run();
        }
    }

    private static boolean plainName(final String name) {
        for (int i = 0; i < name.length(); i++) {
            final char c = name.charAt(i);
            if (c == '"' || Character.isISOControl(c)) {
                return false;
            }
        }
        return true;
    }

    // the value of a true-or-false parameter, null when absent; anything else is refused
    private static String flag(final HttpExchange exchange, final String name) {
        final String value = parameter(exchange, name);
        if (value != null && !value.equals("true") && !value.equals("false")) {
            throw new CdbException("invalid " + name + " [" + name + '=' + value + ']', -1);
        }
        return value;
    }

    // reads the body within the budget, into pooled buffers when bodies is not null, and writes the rows parser finds
    // in it; existing, when not null, refuses rows for a table it does not have
    private static void receive(
            final Backend existing,
            final CommitQueue commits,
            final BodyBuffers bodies,
            final Semaphore budget,
            final Bounds bounds,
            final HttpExchange exchange,
            final BodyParser parser,
            final boolean durable,
            final IngestKind kind
    ) throws IOException {
        final long declared = declaredLength(exchange);
        // the buffers the body is read into, as many as its declared length needs, or those of the longest pooled body
        // when it has none; null for a body declared longer, under a budget smaller than its buffers, or when too few
        // are free; a body read into buffers holds their size of the budget, so the buffers in use count against it
        final long chunks = declared < 0L ? UNKNOWN_LENGTH_CHUNKS
                : Math.max(1L, Math.ceilDiv(declared, (long) Limits.BODY_CHUNK_BYTES));
        final long chunkBytes = chunks * Limits.BODY_CHUNK_BYTES;
        final byte[][] pooled = bodies != null && declared <= Limits.POOLED_BODY_BYTES
                && chunkBytes <= bounds.bodyBudgetBytes() ? bodies.take(Math.toIntExact(chunks)) : null;
        try {
            final int share = pooled == null ? share(declared, bounds)
                    : (int) Math.max(share(declared, bounds), chunkBytes);
            if (!acquire(budget, share, bounds)) {
                send(exchange, 503, JsonWriter.writeError("refuse body while the body budget is in use [budgetBytes="
                        + bounds.bodyBudgetBytes() + ", waitedMillis=" + bounds.bodyWaitMillis() + ']', 0));
                return;
            }
            try {
                write(existing, commits, exchange, pooled, parser, durable, kind);
            } finally {
                budget.release(share);
            }
        } finally {
            if (pooled != null) {
                bodies.give(pooled);
            }
        }
    }

    // the bytes a body holds of the budget while it is read and written: its declared length, at most what the server
    // reads before it refuses the body and at most the whole budget; a body of unknown length takes the most
    private static int share(final long declared, final Bounds bounds) {
        final long held = declared < 0L ? Limits.MAX_BODY_BYTES + 1L : Math.min(declared, Limits.MAX_BODY_BYTES + 1L);
        return (int) Math.min(held, bounds.bodyBudgetBytes());
    }

    // the body's declared length, -1 when unknown
    private static long declaredLength(final HttpExchange exchange) {
        final String length = exchange.getRequestHeaders().getFirst("Content-Length");
        if (length != null) {
            try {
                return Math.max(0L, Long.parseLong(length.strip()));
            } catch (final NumberFormatException _) {
                // the JDK's server refuses a malformed length before a handler runs; unknown is the safe answer
            }
        }
        return -1L;
    }

    private static boolean acquire(final Semaphore budget, final int share, final Bounds bounds) {
        try {
            return budget.tryAcquire(share, bounds.bodyWaitMillis(), TimeUnit.MILLISECONDS);
        } catch (final InterruptedException _) {
            // the server stops: the body is refused as when its wait runs out
            Thread.currentThread().interrupt();
            return false;
        }
    }

    // the body is parsed in place, across the pooled buffers when it fits them and in an array of its own when longer
    // or pooled is null; the buffers hold the bytes of earlier bodies past this one's length, which the parser never
    // reads
    private static void write(
            final Backend existing,
            final CommitQueue commits,
            final HttpExchange exchange,
            final byte[][] pooled,
            final BodyParser parser,
            final boolean durable,
            final IngestKind kind
    ) throws IOException {
        final InputStream input = exchange.getRequestBody();
        final byte[][] bytes;
        final int length;
        if (pooled == null) {
            bytes = new byte[][] {input.readNBytes(Limits.MAX_BODY_BYTES + 1)};
            length = bytes[0].length;
        } else {
            int read = 0;
            for (int c = 0; c < pooled.length && read == c * Limits.BODY_CHUNK_BYTES; c++) {
                read += input.readNBytes(pooled[c], 0, Limits.BODY_CHUNK_BYTES);
            }
            // a body of unknown length may go on past full buffers: the rest is read as a longer body is
            final byte[] rest = read < pooled.length * Limits.BODY_CHUNK_BYTES ? null
                    : input.readNBytes(Limits.MAX_BODY_BYTES + 1 - read);
            if (rest == null || rest.length == 0) {
                bytes = pooled;
                length = read;
            } else {
                final byte[] whole = new byte[read + rest.length];
                for (int c = 0; c < pooled.length; c++) {
                    System.arraycopy(pooled[c], 0, whole, c * Limits.BODY_CHUNK_BYTES, Limits.BODY_CHUNK_BYTES);
                }
                System.arraycopy(rest, 0, whole, read, rest.length);
                bytes = new byte[][] {whole};
                length = whole.length;
            }
        }
        if (length > Limits.MAX_BODY_BYTES) {
            send(exchange, 413, JsonWriter.writeError("refuse body over the limit [limit=" + Limits.MAX_BODY_BYTES
                    + ']', 0));
            return;
        }
        final long nowMicros = nowMicros();
        final int rows;
        try {
            final CommitQueue.Body batches = new CommitQueue.Body(kind);
            rows = parser.parse(bytes, length, batches, nowMicros);
            if (existing != null) {
                for (final String table : batches.tables()) {
                    if (!existing.exists(table)) {
                        send(exchange, 404, JsonWriter.writeError("refuse rows for a table that does not exist"
                                + " [table=" + table + ", create=false]", 0));
                        return;
                    }
                }
            }
            final CommitQueue.Refusal refusal = commits.write(batches, durable);
            if (refusal != null) {
                // the parser names the refused row's line, as when the store refused it during the parse
                parser.parse(bytes, length, new RefusingAppender(refusal), nowMicros);
                send(exchange, 400, JsonWriter.writeError(refusal.cause().getMessage(), 0));
                return;
            }
        } catch (final IlpException e) {
            send(exchange, 400, JsonWriter.writeError(e.getMessage(), e.line()));
            return;
        } catch (final CdbException e) {
            send(exchange, 400, JsonWriter.writeError(e.getMessage(), 0));
            return;
        } catch (final CommitQueue.NotDurableException e) {
            // the rows are written and visible: a retry writes them again, so the client learns which case it is in
            send(exchange, e.isInDoubt() ? 500 : 202, JsonWriter.writtenError(e.getMessage()));
            return;
        }
        LOG.log(Level.DEBUG, () -> "wrote rows [rows=" + rows + ", bytes=" + length + ", durable=" + durable
                + ']');
        writeBounded(() -> exchange.sendResponseHeaders(204, -1));
    }

    /**
     * {@code GET /ready}: 200 while the store is open, {@code ready} or, when some writes are refused until an operator
     * acts ({@link CdbHealth#degraded}), {@code degraded}, as reads and the other tables go on; 503 once it closes. The
     * port opens after the logs are replayed, so a connection refused is a server not ready either.
     */
    private static void ready(final Backend backend, final HttpExchange exchange) throws IOException {
        if (refused(exchange, "/ready", "GET")) {
            return;
        }
        final CdbHealth health;
        try {
            health = backend.health();
        } catch (final CdbException e) {
            LOG.log(Level.DEBUG, "not ready", e);
            send(exchange, 503, "{\"status\":\"unavailable\"}");
            return;
        }
        send(exchange, 200, health.degraded() ? "{\"status\":\"degraded\"}" : "{\"status\":\"ready\"}");
    }

    /** {@code GET /metrics}: {@link Metrics#text}, for a Prometheus scraper. */
    private static void metrics(final Backend backend, final Metrics metrics, final HttpExchange exchange)
            throws IOException {
        if (!refused(exchange, "/metrics", "GET")) {
            send(exchange, 200, Metrics.CONTENT_TYPE, metrics.text(backend.health(), QueryMemory.budget()));
        }
    }

    // true when the request is not for this endpoint or not of its methods, answered 404 or 405
    private static boolean refused(final HttpExchange exchange, final String path, final String... methods)
            throws IOException {
        if (!exchange.getRequestURI().getPath().equals(path)) {
            send(exchange, 404, JsonWriter.error("", "unknown path [path=" + exchange.getRequestURI().getPath() + ']',
                    -1));
            return true;
        }
        if (!List.of(methods).contains(exchange.getRequestMethod())) {
            send(exchange, 405, JsonWriter.error("", "unsupported method [method=" + exchange.getRequestMethod()
                    + ", allowed=" + String.join("|", methods) + ']', -1));
            return true;
        }
        return false;
    }

    // The first value of the parameter, form-decoded, or null if absent.
    private static String parameter(final HttpExchange exchange, final String name) {
        final String raw = exchange.getRequestURI().getRawQuery();
        if (raw == null) {
            return null;
        }
        int start = 0;
        while (start <= raw.length()) {
            final int amp = raw.indexOf('&', start);
            final int end = amp < 0 ? raw.length() : amp;
            final int equals = raw.indexOf('=', start);
            final int keyEnd = equals < 0 || equals > end ? end : equals;
            if (formText(raw.substring(start, keyEnd)).equals(name)) {
                return keyEnd == end ? "" : formText(raw.substring(keyEnd + 1, end));
            }
            start = end + 1;
        }
        return null;
    }

    // The HTTP server has already parsed the URI, so every percent escape is a complete %HH.
    private static String formText(final String raw) {
        if (raw.indexOf('%') < 0) {
            return raw.replace('+', ' ');
        }
        final byte[] bytes = raw.getBytes(StandardCharsets.UTF_8);
        int length = 0;
        for (int i = 0; i < bytes.length; i++) {
            final byte value = bytes[i];
            if (value == '%') {
                bytes[length++] = (byte) (HexFormat.fromHexDigit(bytes[i + 1]) << 4
                        | HexFormat.fromHexDigit(bytes[i + 2]));
                i += 2;
            } else {
                bytes[length++] = value == '+' ? (byte) ' ' : value;
            }
        }
        final ByteBuffer input = ByteBuffer.wrap(bytes, 0, length);
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(input).toString();
        } catch (final CharacterCodingException e) {
            throw new CdbException("invalid UTF-8 [offset=" + input.position() + ']', e);
        }
    }

    private static void send(final HttpExchange exchange, final int status, final String json) throws IOException {
        send(exchange, status, JSON, json);
    }

    private static void send(final HttpExchange exchange, final int status, final String type, final String body)
            throws IOException {
        final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", type);
        writeBounded(() -> {
            exchange.sendResponseHeaders(status, bytes.length);
            try (final OutputStream output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
    }

    // writes a response within the server's bound: a client that does not read it would hold its request's permit for
    // ever. The bound starts here, once the statement has run, so a long backup or change is still answered
    private static void writeBounded(final ResponseWrite write) throws IOException {
        final ResponseBound bound = Admission.REQUEST.get().response;
        bound.start();
        try {
            write.run();
        } finally {
            bound.end();
        }
    }

    private static long nowMicros() {
        final Instant now = Instant.now();
        return now.getEpochSecond() * 1_000_000L + now.getNano() / 1_000;
    }

    /** What the server serves: cdb's facade, or a fake in tests. */
    interface Backend {

        /**
         * Runs {@code sql}, at most {@code maxRows} rows of a query (no bound when not positive); its reads lag the
         * answered commits by at most {@code maxLagMillis} milliseconds, the store's default when null.
         */
        Rows run(String sql, int maxRows, Long maxLagMillis);

        /**
         * As {@link #run(String, int, Long)}, a query skipping its first {@code offset} rows and giving up once
         * {@code cancel} (null: none) is cancelled; a backend that cannot skip refuses a non-zero offset.
         */
        default Rows run(final String sql, final long offset, final int maxRows, final Long maxLagMillis,
                final CdbCancel cancel) {
            if (offset != 0L) {
                throw new CdbException("refuse row offset [offset=" + offset + ']', -1);
            }
            return run(sql, maxRows, maxLagMillis);
        }

        /**
         * Runs the query {@code sql} as {@link #run(String, long, int, Long, CdbCancel)} does and hands its rows to
         * {@code batches} as they are found, one batch without rows when there are none; ends with what
         * {@code batches} throws. A backend that cannot stream refuses.
         */
        default void stream(final String sql, final long offset, final int maxRows, final Long maxLagMillis,
                final CdbCancel cancel, final Batches batches) throws IOException {
            throw new CdbException("cannot stream a query", -1);
        }

        /** A line-protocol appender; the caller closes it. */
        CdbAppender appender();

        /**
         * Whether table {@code table} exists, its name compared as the store compares names; a backend that cannot tell
         * answers true, so a write with {@code create=false} goes on as one without it.
         */
        default boolean exists(final String table) {
            return true;
        }

        /** The store's state for {@code /ready} and {@code /metrics}; a backend that cannot tell refuses. */
        default CdbHealth health() {
            throw new CdbException("cannot tell the store's health", -1);
        }
    }

    /** Takes a query's rows as they are found. */
    @FunctionalInterface
    interface Batches {

        void accept(Rows rows) throws IOException;
    }

    @FunctionalInterface
    private interface Handler {
        void run(Role role) throws IOException;
    }

    // the rows of a body held in chunks as IlpParser takes them, each written to out; malformed: an IlpException
    @FunctionalInterface
    private interface BodyParser {
        int parse(byte[][] bytes, int length, CdbAppender out, long nowMicros);
    }

    // how a query's answer is written: QuestDB's JSON, the same with JSON columns as JSON, JSON lines, or an Arrow
    // stream, the one sent while the query runs
    private enum Format {
        QUESTDB,
        JSON,
        LINES,
        ARROW
    }

    // how long a query may run before it is cancelled, counted again from each start; used by the request's thread
    private static final class Deadline {

        private final Admission admission;
        private final CdbCancel cancel = new CdbCancel();
        private final long millis;
        private Runnable ended = () -> { };
        private long startNanos;

        private Deadline(final Admission admission, final long millis) {
            this.admission = admission;
            this.millis = millis;
        }

        // why the query was cancelled, for its client or the log
        private String cancelled() {
            return passed()
                    ? "cancel query past its deadline [deadlineMillis=" + millis + ", ranMillis=" + ranMillis() + ']'
                    : "cancel query as the server stops [ranMillis=" + ranMillis() + ']';
        }

        private void end() {
            ended.run();
        }

        private boolean passed() {
            return ranMillis() >= millis;
        }

        private long ranMillis() {
            return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        }

        private void start() {
            // one that fired while a batch was on its way keeps its time, which tells why the query was cancelled
            if (!cancel.cancelled()) {
                startNanos = System.nanoTime();
            }
            ended = admission.watch(cancel, millis);
        }
    }

    // sends a query's batches as an Arrow stream. The query stands still while its client takes a batch, each of the
    // stream's own within the bound of a whole response, as a page of long texts makes many; its deadline counts again
    // from there. So a query may last as long as its client reads, and one whose client stops is given up. The status
    // goes out with the first batch: a query that fails before it is answered with an error
    private static final class ArrowAnswer implements Batches {

        private final Deadline deadline;
        private final HttpExchange exchange;
        // the row the next batch starts at, among those last handed over
        private int from;
        private ArrowWriter writer;

        private ArrowAnswer(final Deadline deadline, final HttpExchange exchange) {
            this.deadline = deadline;
            this.exchange = exchange;
        }

        @Override
        public void accept(final Rows rows) throws IOException {
            deadline.end();
            from = 0;
            do {
                write(() -> {
                    if (writer == null) {
                        exchange.getResponseHeaders().set("Content-Type", ArrowWriter.CONTENT_TYPE);
                        exchange.sendResponseHeaders(200, 0);
                        writer = new ArrowWriter(exchange.getResponseBody());
                    }
                    from = writer.batch(rows, from);
                    exchange.getResponseBody().flush();
                });
            } while (from < rows.rowCount());
            deadline.start();
        }

        // the query ran to its end: the end marker, and the end of the body
        private void end() throws IOException {
            deadline.end();
            write(() -> {
                writer.end();
                exchange.getResponseBody().close();
            });
        }

        // the client's own end or silence, or the server's stop, cuts the answer, which nothing else logs
        private void write(final ResponseWrite write) throws IOException {
            try {
                writeBounded(write);
            } catch (final IOException e) {
                LOG.log(Level.INFO, (deadline.admission.stopping ? "cut answer as the server stops [path="
                        : "cut answer its client did not take [path=") + exchange.getRequestURI().getPath()
                        + ", error=" + e + ']');
                throw e;
            }
        }
    }

    /**
     * The bounds a server holds its clients' work to: {@link Limits}' in production, shorter ones in tests. A query of
     * every row reads {@code maxRows + 1}, so {@code maxRows} is below {@link Integer#MAX_VALUE}.
     */
    record Bounds(
            long queryDeadlineMillis,
            int maxRows,
            long bodyBudgetBytes,
            long bodyWaitMillis,
            long responseWriteMillis
    ) {

        static final Bounds DEFAULT = new Bounds(Limits.QUERY_DEADLINE_MILLIS, Limits.MAX_ROWS,
                Limits.BODY_BUDGET_BYTES, Limits.BODY_WAIT_MILLIS, Limits.RESPONSE_WRITE_MILLIS);
    }

    /** Writes one response, status line to last byte. */
    @FunctionalInterface
    private interface ResponseWrite {

        void run() throws IOException;
    }

    // what a request must show before a handler runs: a loopback Host when bound to loopback, a secret when given any
    private record Gate(Secrets secrets, boolean loopback, int port) {

        boolean isLoopbackHost(final List<String> hosts) {
            if (hosts == null || hosts.size() != 1) {
                return false;
            }
            final String host = hosts.getFirst();
            return host.equalsIgnoreCase("127.0.0.1:" + port) || host.equalsIgnoreCase("localhost:" + port)
                    || host.equalsIgnoreCase("[::1]:" + port);
        }
    }

    private record CdbBackend(Cdb cdb) implements Backend {

        // a statement that changed the store is DDL when it parses as CREATE TABLE. It is parsed for that before it
        // runs, and only when its first word is CREATE: a failure after the commit would report a change as failed
        @Override
        public Rows run(final String sql, final int maxRows, final Long maxLagMillis) {
            return run(sql, 0L, maxRows, maxLagMillis, null);
        }

        @Override
        public Rows run(final String sql, final long offset, final int maxRows, final Long maxLagMillis,
                final CdbCancel cancel) {
            final boolean createsTable = createsTable(sql);
            final CdbResult result = maxLagMillis == null ? cdb.run(sql, offset, maxRows, cancel)
                    : ScopedValue.where(Store.READ_MAX_LAG_MILLIS, maxLagMillis)
                            .call(() -> cdb.run(sql, offset, maxRows, cancel));
            return new CdbRows(result, createsTable && result.updateCount() >= 0, result.timestampIndex());
        }

        // false for a text that does not parse, which the run then refuses with its position
        private static boolean createsTable(final String sql) {
            if (!"CREATE".equals(PgSql.keyword(sql))) {
                return false;
            }
            try {
                return Parser.parse(sql) instanceof Ast.CreateTable;
            } catch (final CdbException _) {
                return false;
            }
        }

        @Override
        public void stream(final String sql, final long offset, final int maxRows, final Long maxLagMillis,
                final CdbCancel cancel, final Batches batches) throws IOException {
            final CdbResult.Batches<IOException> rows =
                    batch -> batches.accept(new CdbRows(batch, false, batch.timestampIndex()));
            if (maxLagMillis == null) {
                cdb.stream(sql, offset, maxRows, cancel, rows);
                return;
            }
            ScopedValue.where(Store.READ_MAX_LAG_MILLIS, maxLagMillis).<Void, IOException>call(() -> {
                cdb.stream(sql, offset, maxRows, cancel, rows);
                return null;
            });
        }

        @Override
        public CdbAppender appender() {
            return cdb.appender();
        }

        @Override
        public boolean exists(final String table) {
            for (final String name : cdb.tables()) {
                if (name.equalsIgnoreCase(table)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public CdbHealth health() {
            return cdb.health();
        }
    }

    private record CdbRows(CdbResult result, boolean isDdl, int timestampIndex) implements Rows {

        @Override
        public int columnCount() {
            return result.columnCount();
        }

        @Override
        public String columnName(final int column) {
            return result.columnName(column);
        }

        @Override
        public CdbType type(final int column) {
            return result.type(column);
        }

        @Override
        public int rowCount() {
            return result.rowCount();
        }

        @Override
        public long updateCount() {
            return result.updateCount();
        }

        @Override
        public boolean isNull(final int row, final int column) {
            return result.isNull(row, column);
        }

        @Override
        public long getLong(final int row, final int column) {
            return result.getLong(row, column);
        }

        @Override
        public double getDouble(final int row, final int column) {
            return result.getDouble(row, column);
        }

        @Override
        public boolean getBoolean(final int row, final int column) {
            return result.getBoolean(row, column);
        }

        @Override
        public String getText(final int row, final int column) {
            return result.getText(row, column);
        }

        @Override
        public double[] getDoubleArray(final int row, final int column) {
            return result.getDoubleArray(row, column);
        }

        @Override
        public long[] getLongArray(final int row, final int column) {
            return result.getLongArray(row, column);
        }

        @Override
        public byte[] getBinary(final int row, final int column) {
            return result.getBinary(row, column);
        }

        @Override
        public long getUuidHigh(final int row, final int column) {
            return result.getUuidHigh(row, column);
        }

        @Override
        public long getUuidLow(final int row, final int column) {
            return result.getUuidLow(row, column);
        }

        @Override
        public void writeText(final int row, final int column, final OutputStream out) throws IOException {
            result.writeText(row, column, out);
        }
    }

    /**
     * The server's executor: a virtual thread per request, at most {@link Limits#MAX_REQUESTS} at once. A request over
     * the bound is refused before its thread exists; the JDK's server then closes its connection. A request that sends
     * an Arrow stream is counted apart, at most {@link Limits#MAX_ARROW_STREAMS} at once, so streams that last keep no
     * other request out.
     */
    private static final class Admission implements Executor {

        /** Not measured: queries of the corpus answer in milliseconds; five seconds outlasts any of them. */
        private static final long DRAIN_MILLIS = 5_000L;
        /** The request the current thread answers. */
        private static final ScopedValue<Request> REQUEST = ScopedValue.newInstance();
        /** How often a stream that waits for a place looks whether the server stops: a stop is not to wait for it. */
        private static final long STREAM_POLL_MILLIS = 10L;

        private final ScheduledThreadPoolExecutor deadlines;
        private final Metrics metrics;
        private final Semaphore permits = new Semaphore(Limits.MAX_REQUESTS);
        private final Set<CdbCancel> queries = ConcurrentHashMap.newKeySet();
        private final ExecutorService threads =
                Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("cdb-http-", 0).factory());
        private final long responseWriteMillis;
        private final Semaphore streams = new Semaphore(Limits.MAX_ARROW_STREAMS);
        // written by the thread that closes the server, read by a request's when its answer is cut or it waits for a
        // stream's place
        private volatile boolean stopping;

        private Admission(final int port, final long responseWriteMillis, final Metrics metrics) {
            this.metrics = metrics;
            this.responseWriteMillis = responseWriteMillis;
            deadlines = new ScheduledThreadPoolExecutor(1,
                    Thread.ofPlatform().daemon().name("cdb-http-deadline-" + port).factory());
            deadlines.setRemoveOnCancelPolicy(true);
            deadlines.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        }

        @Override
        public void execute(final Runnable exchange) {
            if (!permits.tryAcquire()) {
                metrics.countOverload();
                LOG.log(Level.DEBUG, "refuse request over the limit [limit=" + Limits.MAX_REQUESTS + ']');
                throw new RejectedExecutionException("refuse request [limit=" + Limits.MAX_REQUESTS + ']');
            }
            try {
                threads.execute(() -> {
                    final Request request = new Request(new ResponseBound(deadlines, responseWriteMillis), permits);
                    // the JDK's server reads the request's head and answers some requests itself (no such path, a
                    // malformed head) before or without calling handle, which ends this bound
                    request.response.start();
                    try {
                        ScopedValue.where(REQUEST, request).run(exchange);
                    } finally {
                        request.response.end();
                        request.release();
                    }
                });
            } catch (final RuntimeException | Error e) {
                permits.release();
                throw e;
            }
        }

        /** Ends a stream {@link #startStream} counted. */
        void endStream() {
            metrics.countArrowEnded();
            streams.release();
        }

        /**
         * Counts the current request as a stream until {@link #endStream}; false, and no stream, when as many run as
         * may and none ends within {@link Limits#ARROW_STREAM_WAIT_MILLIS}, or the server stops. Either way the request
         * is no longer among those in flight, so one that waits keeps no other out; the open connections bound them.
         */
        boolean startStream() {
            REQUEST.get().release();
            final long startNanos = System.nanoTime();
            final long waitNanos = TimeUnit.MILLISECONDS.toNanos(Limits.ARROW_STREAM_WAIT_MILLIS);
            try {
                while (!streams.tryAcquire(STREAM_POLL_MILLIS, TimeUnit.MILLISECONDS)) {
                    if (stopping || System.nanoTime() - startNanos >= waitNanos) {
                        return false;
                    }
                }
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
                return false;
            }
            metrics.countArrowStarted();
            return true;
        }

        /**
         * Cancels {@code cancel} once {@code deadlineMillis} pass, unless the returned action, the query's end, runs
         * first. One platform scheduler sets the flag even if queries occupy every carrier. An admitted request has
         * at most one deadline at a time: a stream ends its own before each page it sends and schedules the next after
         * it. Registration precedes scheduling so close can cancel every active query:
         * a registration after scheduler shutdown is rejected and cancels its own query.
         */
        Runnable watch(final CdbCancel cancel, final long deadlineMillis) {
            queries.add(cancel);
            final ScheduledFuture<?> deadline;
            try {
                deadline = deadlines.schedule(cancel::cancel, deadlineMillis, TimeUnit.MILLISECONDS);
            } catch (final RuntimeException | Error e) {
                cancel.cancel();
                queries.remove(cancel);
                if (!(e instanceof RejectedExecutionException)) {
                    throw e;
                }
                return () -> { };
            }
            return () -> {
                deadline.cancel(false);
                queries.remove(cancel);
            };
        }

        void close() {
            threads.shutdown();
            deadlines.shutdown();
            queries.forEach(CdbCancel::cancel);
            final long drainNanos = TimeUnit.MILLISECONDS.toNanos(DRAIN_MILLIS);
            final long startNanos = System.nanoTime();
            try {
                final boolean drained = threads.awaitTermination(drainNanos, TimeUnit.NANOSECONDS);
                final boolean stopped = deadlines.awaitTermination(
                        Math.max(0L, drainNanos - (System.nanoTime() - startNanos)), TimeUnit.NANOSECONDS);
                if (!drained || !stopped) {
                    LOG.log(Level.WARNING, "requests still running at close [waitedMillis=" + DRAIN_MILLIS + ']');
                }
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
            } finally {
                // a request past the drain is left to end by itself, its query cancelled: an interrupt during a log
                // force would close the log's channel and fail the table's commits
                deadlines.shutdownNow();
            }
        }
    }

    // one admitted request: the bound of its response, and its place among the requests in flight, given back once, by
    // the thread that answers it
    private static final class Request {

        private final Semaphore permits;
        private final ResponseBound response;
        private boolean released;

        private Request(final ResponseBound response, final Semaphore permits) {
            this.response = response;
            this.permits = permits;
        }

        private void release() {
            if (!released) {
                released = true;
                permits.release();
            }
        }
    }

    /**
     * The {@code /write} body buffers, each {@link Limits#BODY_CHUNK_BYTES}, at most {@link #POOLED_BODIES} made: a
     * request takes the buffers its body needs, free ones or new ones while fewer were made, else none, and gives them
     * back once answered. A buffer is not cleared, as a body is read only to its own length. A queue rather than a
     * thread-local cache: each request runs on a virtual thread of its own.
     */
    private static final class BodyBuffers {

        // never full, as it holds no more buffers than were made
        private final ArrayBlockingQueue<byte[]> free = new ArrayBlockingQueue<>(POOLED_BODIES);
        private final AtomicInteger made = new AtomicInteger();

        // all count buffers, or null when fewer are free and the bound is reached: the ones taken go back
        byte[][] take(final int count) {
            final byte[][] buffers = new byte[count][];
            for (int i = 0; i < count; i++) {
                buffers[i] = take();
                if (buffers[i] == null) {
                    give(Arrays.copyOf(buffers, i));
                    return null;
                }
            }
            return buffers;
        }

        // null when every buffer is in use and the bound is reached
        private byte[] take() {
            final byte[] buffer = free.poll();
            if (buffer != null) {
                return buffer;
            }
            if (made.getAndUpdate(n -> n < POOLED_BODIES ? n + 1 : n) >= POOLED_BODIES) {
                return null;
            }
            try {
                return new byte[Limits.BODY_CHUNK_BYTES];
            } catch (final OutOfMemoryError e) {
                // the buffer was never made: its slot is free for a later request
                made.decrementAndGet();
                throw e;
            }
        }

        void give(final byte[][] buffers) {
            for (final byte[] buffer : buffers) {
                free.offer(buffer);
            }
        }

        int pooled() {
            return free.size();
        }

        int made() {
            return made.get();
        }

        int longest() {
            int longest = 0;
            for (final byte[] buffer : free) {
                longest = Math.max(longest, buffer.length);
            }
            return longest;
        }
    }

    /** Takes a body's rows until the refused one, and refuses it with the store's reason. */
    private static final class RefusingAppender implements CdbAppender {

        private final CommitQueue.Refusal refusal;
        private int rows;

        RefusingAppender(final CommitQueue.Refusal refusal) {
            this.refusal = refusal;
        }

        @Override
        public CdbAppender table(final String table) {
            if (rows++ == refusal.row()) {
                throw refusal.cause();
            }
            return this;
        }

        @Override
        public CdbAppender symbol(final String column, final String value) {
            return this;
        }

        @Override
        public CdbAppender stringColumn(final String column, final String value) {
            return this;
        }

        @Override
        public CdbAppender longColumn(final String column, final long value) {
            return this;
        }

        @Override
        public CdbAppender doubleColumn(final String column, final double value) {
            return this;
        }

        @Override
        public CdbAppender booleanColumn(final String column, final boolean value) {
            return this;
        }

        @Override
        public CdbAppender timestampColumn(final String column, final long micros) {
            return this;
        }

        @Override
        public CdbAppender doubleArrayColumn(final String column, final double[] value) {
            return this;
        }

        @Override
        public CdbAppender longArrayColumn(final String column, final long[] value) {
            return this;
        }

        @Override
        public void at(final long micros) {
            // the queue wrote the rows
        }

        @Override
        public void discard() {
            // the queue wrote the rows; nothing is held
        }

        @Override
        public void flush() {
            // nothing is written here
        }

        @Override
        public boolean awaitDurable(final long timeoutMillis) {
            // it writes nothing, so nothing is durable
            return false;
        }

        @Override
        public void close() {
            // nothing is held
        }
    }
}

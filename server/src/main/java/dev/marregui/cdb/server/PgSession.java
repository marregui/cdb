package dev.marregui.cdb.server;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.net.Socket;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntFunction;
import java.util.function.IntUnaryOperator;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.CommitInDoubtException;
import dev.marregui.cdb.internal.entry.AnswerMemory;
import dev.marregui.cdb.internal.entry.Engine;
import dev.marregui.cdb.internal.request.StatementOptions;
import dev.marregui.cdb.internal.server.wire.Access;
import dev.marregui.cdb.internal.server.wire.Limits;
import dev.marregui.cdb.internal.server.wire.Metrics;
import dev.marregui.cdb.internal.server.wire.ParameterTexts;
import dev.marregui.cdb.internal.server.wire.PgOutput;
import dev.marregui.cdb.internal.server.wire.PgSql;
import dev.marregui.cdb.internal.server.wire.PgTypes;
import dev.marregui.cdb.internal.server.wire.Role;

/**
 * One PostgreSQL wire (protocol 3.0) connection to a cdb, as QuestDB's port 8812 serves one: any user name, the
 * database name ignored, SSL and GSS encryption refused with {@code N}, a cancel request handed to the server's
 * {@link Cancels} and then closed. Without {@link Secrets} any client is the owner (AuthenticationOk at once); with
 * them the password is asked in clear text and must be one of them: a wrong one is refused with {@code 28P01} and
 * the connection closed, and a session opened with the read-only secret refuses every
 * statement but a query, SHOW or EXPLAIN with {@code 42501}. A query past the {@link Policy}'s deadline is
 * cancelled ({@code 57014}; a change takes no cancel and runs to its end), and a result past its rows or a query too
 * large for the memory all queries share is refused ({@code 54000}), or one that finds that memory in use
 * ({@code 53200}); a read whose wait for the commits before it ran out answers {@code 55P03}; statement text
 * never reaches the log. Simple queries run each {@code
 * ;}-separated statement; the extended protocol keeps named and unnamed statements and portals, binds {@code $n}
 * parameters as SQL literals ({@link PgTypes#literal}), and after an error skips to the next Sync; any other message
 * that fails, an unknown one included, is answered with an error and ReadyForQuery. Every count and length read from
 * the wire is checked against what the message holds before anything is sized by it. A message over
 * {@link #UNCOUNTED_BODY_BYTES} takes its bytes and its text's from those the sessions share, until it is answered, and
 * is refused ({@code 53200}) when they stay in use; what a session's statements and portals keep of their messages is
 * {@link #MAX_KEPT_LENGTH} at most ({@code 54000}). An {@link Error} is answered and ends the session. Session
 * statements are answered
 * here ({@link PgSql#local}); everything else is cdb's SQL. Transactions are the driver's view only: cdb applies each
 * statement when it runs, and the ReadyForQuery status ({@code I}, {@code T}, {@code E}) follows BEGIN, COMMIT,
 * ROLLBACK and errors so a driver with autocommit off works. Portals end with it: at COMMIT, ROLLBACK, or the Sync or
 * simple query outside one; until then the rows a portal keeps for a later fetch count in the memory of queries. An
 * empty statement is answered with EmptyQueryResponse.
 * Each statement run, of a simple query or by the Execute that starts a portal, is counted once in the
 * {@link Policy}'s {@link Metrics} when that answer is sent, and so is each error that answers a simple query, a
 * Parse, a Bind, a Describe or an Execute that could not run one; an empty statement is not counted. Runs on its
 * connection's thread, which it owns alone.
 */
final class PgSession {

    /** A query and its parameters are a few kB from Cosa or Grafana; the same bound as an HTTP {@code /write} body. */
    static final int MAX_MESSAGE_BYTES = Limits.MAX_BODY_BYTES;
    /**
     * pgjdbc keeps at most 256 server-side statements a connection by default ({@code preparedStatementCacheQueries});
     * four times that bounds a connection's statements and, separately, its portals.
     */
    static final int MAX_PREPARED = 1024;
    /**
     * The most statements whose answers wait to be sent before they are sent unasked, so that the list of those not
     * yet counted stays small however many a client sends before a Sync. A sizing choice, not measured.
     */
    static final int MAX_UNSENT = 1024;
    /**
     * The longest message that is read without a share of the bytes for bodies: 64 KiB, the size of a full output
     * buffer, covers the statements of drivers, so they never wait for one; as many sessions as may be open hold 4 MiB
     * of them at most.
     */
    static final int UNCOUNTED_BODY_BYTES = 64 << 10;
    /**
     * The most a session's statements and portals keep together, their texts by the character and their parameters by
     * the byte: the longest text and the longest parameter that messages can bring, so none is refused for itself.
     */
    static final int MAX_KEPT_LENGTH = 2 * MAX_MESSAGE_BYTES;
    private static final System.Logger LOG = System.getLogger(PgSession.class.getName());
    /** The status of a statement answered without an error, where the others have a SQLSTATE. */
    private static final String OK = "ok";
    private static final int PROTOCOL_3 = 196_608;
    private static final int SSL_REQUEST = 80_877_103;
    private static final int GSSENC_REQUEST = 80_877_104;
    private static final int CANCEL_REQUEST = 80_877_102;
    /** Length and request code, the whole packet for SSL or GSSENC negotiation. */
    private static final int STARTUP_HEADER_BYTES = 2 * Integer.BYTES;
    /** Length, request code, process id and secret key, each four bytes. */
    private static final int CANCEL_REQUEST_BYTES = 4 * Integer.BYTES;
    /** A startup packet holds a few parameters; PostgreSQL refuses one over 10,000 bytes. */
    private static final int MAX_STARTUP_BYTES = 10_000;
    /** PostgreSQL's {@code AuthenticationCleartextPassword} request code. */
    private static final int AUTH_CLEARTEXT = 3;
    private static final String SYNTAX_ERROR = "42000";
    /** PostgreSQL's {@code invalid_cursor_name}: a portal this session does not have, or no longer has. */
    private static final String UNDEFINED_PORTAL = "34000";
    /** PostgreSQL's {@code invalid_sql_statement_name}: a prepared statement this session does not have. */
    private static final String UNDEFINED_STATEMENT = "26000";
    /** PostgreSQL's {@code statement_completion_unknown}: cdb wrote the change but cannot confirm durability. */
    private static final String STATEMENT_COMPLETION_UNKNOWN = "40003";
    /** PostgreSQL's {@code numeric_value_out_of_range}: a number past what its type holds. */
    private static final String NUMBER_OUT_OF_RANGE = "22003";
    /** PostgreSQL's {@code datetime_field_overflow}: a time past what its type holds. */
    private static final String TIME_OUT_OF_RANGE = "22008";
    /** PostgreSQL's {@code query_canceled}: a statement stopped by a cancel request or its deadline. */
    private static final String QUERY_CANCELED = "57014";
    /** PostgreSQL's {@code invalid_password}. */
    private static final String INVALID_PASSWORD = "28P01";
    /** PostgreSQL's {@code invalid_authorization_specification}: a startup without TLS where TLS is required. */
    private static final String INVALID_AUTHORIZATION = "28000";
    /** PostgreSQL's {@code insufficient_privilege}: a change asked with the read-only secret. */
    private static final String INSUFFICIENT_PRIVILEGE = "42501";
    /** PostgreSQL's {@code program_limit_exceeded}: over the row limit, or more memory than queries may hold. */
    private static final String PROGRAM_LIMIT_EXCEEDED = "54000";
    /** PostgreSQL's {@code out_of_memory}: other queries hold the memory the statement needs, so a retry may work. */
    private static final String OUT_OF_MEMORY = "53200";
    /** PostgreSQL's {@code lock_not_available}, a wait that ran out: the commits a read needs are being applied. */
    private static final String NOT_YET_APPLIED = "55P03";
    private static final String PROTOCOL_VIOLATION = "08P01";
    private static final String INTERNAL_ERROR = "XX000";
    private static final short[] TEXT = {};

    private final Cancels cancels;
    private final Deadlines deadlines;
    private final Engine engine;
    private final Policy policy;
    // null: TLS is not offered; else it secures the connection once, and a startup without it is refused
    private final Upgrade upgrade;
    // the connection's streams, replaced once by the TLS ones when the client asks for TLS; the session's thread only
    private DataInputStream in;
    private PgOutput out;
    // whether the streams are the TLS ones, set by the startup on the session's thread
    private boolean secured;
    private final Map<String, Portal> portals = new HashMap<>();
    private final int processId;
    private final int secretKey;
    private final Map<String, Prepared> statements = new HashMap<>();
    // the texts of the statements and portals kept, by the object: a portal may share its statement's
    private final Map<String, Integer> keptTexts = new IdentityHashMap<>();
    // the characters of those texts, and the bytes of what else those statements and portals keep by the message: their
    // parameters' types, places and untyped values
    private long keptLength;
    // the memory of the rows portals keep for a later fetch, one account for them all; null until one keeps some
    private AnswerMemory keeping;
    // the statements run whose answers may still be in the buffer, counted once it is sent
    private final List<Ran> unsent = new ArrayList<>();
    // what the client's password lets it do, set by the startup and read by every statement, on the session's thread
    private Role role = Role.NONE;
    // the session's read lag, set and read on the session's thread; null runs queries with the store's default
    private Long maxLagMillis;
    // whether the session's writes wait to be durable (SET cdb.durable), set and read on the session's thread
    private boolean durable;
    // the statement this session runs or ran last: written by the session's thread before each run, read by a cancel
    // request's thread; a cancel that arrives after its statement ended reaches a spent one
    private volatile QueryDeadlines.Query running;
    // whether a statement to count is running, and since when: its own start, or that of the message being answered
    private boolean counting;
    private long countingSinceNanos;
    // whether a message that took a share is being read and since when: written by the session's thread, the time
    // before the flag, and read by the server's deadline thread, the flag first
    private volatile boolean reading;
    private volatile long readingSinceNanos;
    private boolean skipping;
    private char transaction = 'I';

    PgSession(
            final Engine engine,
            final DataInputStream in,
            final PgOutput out,
            final int processId,
            final int secretKey,
            final Policy policy,
            final Cancels cancels,
            final Deadlines deadlines,
            final Upgrade upgrade) {
        this.engine = engine;
        this.in = in;
        this.out = out;
        this.processId = processId;
        this.secretKey = secretKey;
        this.policy = policy;
        this.cancels = cancels;
        this.deadlines = deadlines;
        this.upgrade = upgrade;
    }

    /** Cancels the statement this session runs when {@code key} is its secret key; from any thread. */
    void cancel(final int key) {
        final QueryDeadlines.Query statement = running;
        if (key == secretKey && statement != null) {
            statement.cancel(QueryDeadlines.Cause.REQUEST);
        }
    }

    /** Serves the started connection until the client terminates it or it closes; returns then. */
    void run() throws IOException {
        try {
            messages();
        } finally {
            dropPortals();
            dropStatements();
            // what an Error left counted and not kept is no other session's burden
            kept(-keptLength);
            // the connection ends here, by its client, a failed write or an Error: what is not sent never will be
            if (counting) {
                unsent.add(new Ran(INTERNAL_ERROR, System.nanoTime() - countingSinceNanos, Long.MAX_VALUE));
            }
            count(0L);
        }
    }

    /**
     * How long the client has taken nothing of what is being sent to it, 0 when nothing is; from any thread once the
     * startup is done, which alone replaces the output.
     */
    long stalledNanos() {
        return out.stalledNanos();
    }

    /** How long a message that took a share has been arriving, 0 when none is; from any thread. */
    long readingNanos() {
        return reading ? Math.max(0L, System.nanoTime() - readingSinceNanos) : 0L;
    }

    private void messages() throws IOException {
        while (true) {
            final int type = in.read();
            if (type < 0) {
                return;
            }
            final int length = in.readInt();
            if (length < 4 || length - 4 > MAX_MESSAGE_BYTES) {
                fatal(PROTOCOL_VIOLATION, "refuse message length [type=" + (char) type + ", length=" + length
                        + ", limit=" + MAX_MESSAGE_BYTES + ']');
                return;
            }
            if (type == 'X') {
                return;
            }
            // what a Sync or a message passed over holds is not looked at, so it is not kept either
            if (type == 'S' || skipping) {
                in.skipNBytes(length - 4L);
                if (type != 'S') {
                    continue;
                }
            }
            countingSinceNanos = System.nanoTime();
            final int bytes = type == 'S' ? 0 : length - 4;
            final boolean isLarge = bytes > UNCOUNTED_BODY_BYTES;
            // the message and the text it is decoded to
            final int share = isLarge ? Math.min(2 * bytes, Limits.PG_MESSAGE_BUDGET_BYTES) : 0;
            if (isLarge && !hasShare(share)) {
                in.skipNBytes(bytes);
                counting = type == 'Q' || type == 'E';
                failed((char) type, OUT_OF_MEMORY, "refuse message while others hold the memory of messages [length="
                        + length + ", waitedMillis=" + Limits.BODY_WAIT_MILLIS + ']', -1);
                continue;
            }
            try {
                message((char) type, ByteBuffer.wrap(isLarge ? readLarge(bytes) : read(bytes)));
            } catch (final Refused e) {
                failed((char) type, e.code, e.getMessage(), -1);
            } catch (final CdbException e) {
                failed((char) type, SYNTAX_ERROR, e.getMessage(), e.position());
            } catch (final BufferUnderflowException _) {
                failed((char) type, PROTOCOL_VIOLATION, "malformed message [type=" + (char) type + ", length="
                        + length + ']', -1);
            } catch (final RuntimeException e) {
                LOG.log(Level.WARNING, "could not answer message [type=" + (char) type + ']', e);
                failed((char) type, INTERNAL_ERROR, "could not answer message [error=" + e + ']', -1);
            } catch (final Error e) {
                broken((char) type, e);
                return;
            } finally {
                if (share > 0) {
                    policy.messages().release(share);
                }
            }
        }
    }

    // waits for the share of a large message as an HTTP request does for its body's; an interrupt gives the wait up
    private boolean hasShare(final int bytes) {
        try {
            return policy.messages().tryAcquire(bytes, Limits.BODY_WAIT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private byte[] readLarge(final int bytes) throws IOException {
        readingSinceNanos = System.nanoTime();
        reading = true;
        final byte[] body = read(bytes);
        reading = false;
        return body;
    }

    // an Error (a stack or a heap that ran out) may have left the session's state half made: the client is told, when
    // the output is not cut inside a message, and the connection ends
    private void broken(final char type, final Error e) throws IOException {
        final boolean isMemory = e instanceof OutOfMemoryError;
        if (isMemory) {
            CdbServer.awaitHeap();
        }
        LOG.log(Level.WARNING, "could not answer message [type=" + type + ']', e);
        if (type == 'P' || type == 'B' || type == 'D') {
            counting = true;
        }
        if (out.isIntact()) {
            fatal(isMemory ? OUT_OF_MEMORY : INTERNAL_ERROR, "could not answer message, the session ends [error=" + e
                    + ']');
        }
    }

    /**
     * Reads the startup packet and greets the client: true when the session goes on to {@link #run()}, false when
     * it ends here (a cancel request, a refused packet). At capacity, {@code cancelOnly} accepts a cancel request
     * and SSL or GSSENC negotiation only. GSSENC is refused ({@code N}); SSL is accepted ({@code S}) and the
     * connection secured when the server offers TLS, else refused. With TLS offered, a startup that did not secure
     * the connection first is refused; a cancel request is served either way. Any other startup packet ends the
     * connection.
     */
    boolean startup(final boolean cancelOnly) throws IOException {
        while (true) {
            final int length = in.readInt();
            if (cancelOnly && length != STARTUP_HEADER_BYTES && length != CANCEL_REQUEST_BYTES) {
                policy.metrics().countPgRefused();
                return false;
            }
            if (length < STARTUP_HEADER_BYTES || length > MAX_STARTUP_BYTES) {
                fatal(PROTOCOL_VIOLATION, "refuse startup packet [length=" + length + ", limit=" + MAX_STARTUP_BYTES
                        + ']');
                return false;
            }
            final int code = in.readInt();
            if (cancelOnly) {
                final boolean allowed = switch (code) {
                    case SSL_REQUEST, GSSENC_REQUEST -> length == STARTUP_HEADER_BYTES;
                    case CANCEL_REQUEST -> length == CANCEL_REQUEST_BYTES;
                    default -> false;
                };
                if (!allowed) {
                    policy.metrics().countPgRefused();
                    return false;
                }
            }
            final ByteBuffer body = ByteBuffer.wrap(read(length - STARTUP_HEADER_BYTES));
            switch (code) {
                case SSL_REQUEST -> {
                    if (upgrade == null || secured) {
                        out.int8('N').flush();
                    } else if (in.available() > 0) {
                        // bytes sent before the handshake would be read as if they came over TLS
                        fatal(PROTOCOL_VIOLATION, "refuse data after SSL request [bytes=" + in.available() + ']');
                        return false;
                    } else {
                        out.int8('S').flush();
                        final Socket socket = upgrade.secure();
                        in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
                        out = new PgOutput(socket.getOutputStream());
                        secured = true;
                    }
                }
                case GSSENC_REQUEST -> {
                    out.int8('N').flush();
                }
                case CANCEL_REQUEST -> {
                    if (body.remaining() >= 2 * Integer.BYTES) {
                        cancels.cancel(body.getInt(), body.getInt());
                    }
                    return false;
                }
                case PROTOCOL_3 -> {
                    if (upgrade != null && !secured) {
                        fatal(INVALID_AUTHORIZATION, "refuse connection without TLS [sslmode=require]");
                        return false;
                    }
                    final Map<String, String> parameters = parameters(body);
                    if (!authenticate(parameters.get("user"))) {
                        return false;
                    }
                    greet(parameters);
                    return true;
                }
                default -> {
                    fatal(PROTOCOL_VIOLATION, "unsupported protocol [version=" + (code >>> 16) + '.'
                            + (code & 0xFFFF) + ']');
                    return false;
                }
            }
        }
    }

    // without secrets every client is the owner; with them the client's password names its role, and a password that
    // is neither secret ends the session before it starts. The password itself is never logged nor answered back.
    private boolean authenticate(final String user) throws IOException {
        final Secrets secrets = policy.secrets();
        if (secrets == null) {
            role = Role.OWNER;
            return true;
        }
        out.begin('R').int32(AUTH_CLEARTEXT).end();
        out.flush();
        final int type = in.read();
        if (type < 0) {
            throw new EOFException("connection closed before its password");
        }
        final int length = in.readInt();
        if (type != 'p' || length < 5 || length > MAX_STARTUP_BYTES) {
            fatal(PROTOCOL_VIOLATION, "refuse password message [type=" + (char) type + ", length=" + length
                    + ", limit=" + MAX_STARTUP_BYTES + ']');
            return false;
        }
        final String password;
        try {
            password = cstring(ByteBuffer.wrap(read(length - 4)));
        } catch (final CdbException e) {
            fatal(PROTOCOL_VIOLATION, e.getMessage());
            return false;
        }
        role = secrets.roleOf(password);
        if (role == Role.NONE) {
            fatal(INVALID_PASSWORD, "password authentication failed [user=" + user + ']');
            return false;
        }
        return true;
    }

    private void greet(final Map<String, String> parameters) throws IOException {
        out.begin('R').int32(0).end();
        status("application_name", parameters.getOrDefault("application_name", ""));
        status("client_encoding", "UTF8");
        status("DateStyle", "ISO, MDY");
        status("integer_datetimes", "on");
        status("is_superuser", "off");
        status("server_encoding", "UTF8");
        status("server_version", PgSql.SERVER_VERSION);
        status("session_authorization", parameters.getOrDefault("user", ""));
        status("standard_conforming_strings", "on");
        status("TimeZone", "UTC");
        out.begin('K').int32(processId).int32(secretKey).end();
        ready();
        LOG.log(Level.DEBUG, () -> "opened pg session [process=" + processId + ", user=" + parameters.get("user")
                + ", application=" + parameters.get("application_name") + ']');
    }

    private void message(final char type, final ByteBuffer body) throws IOException {
        switch (type) {
            case 'Q' -> query(body);
            case 'P' -> parse(body);
            case 'B' -> bind(body);
            case 'D' -> describe(body);
            case 'E' -> {
                execute(body);
                ended(OK);
            }
            case 'C' -> close(body);
            case 'S' -> {
                skipping = false;
                ready();
            }
            case 'H' -> flush();
            case 'p' -> {
                // a password after the startup asked for none, or a second one: the role stays the startup's
            }
            default -> throw new CdbException("unsupported message [type=" + type + ']', -1);
        }
    }

    private void query(final ByteBuffer body) throws IOException {
        // a text that cannot be decoded, or split into its statements, is one statement that failed
        begun();
        final List<PgSql.Located> parts = PgSql.statements(cstring(body));
        counting = false;
        if (parts.isEmpty()) {
            out.begin('I').end();
        }
        for (final PgSql.Located part : parts) {
            begun();
            try {
                // the statement's memory is held until its rows are sent
                AnswerMemory.<Void, IOException>scoped(() -> {
                    simple(part.sql());
                    return null;
                });
                ended(OK);
            } catch (final Refused e) {
                error(e.code, e.getMessage(), -1);
                break;
            } catch (final CdbException e) {
                error(SYNTAX_ERROR, e.getMessage(), part.offset(e.position()));
                break;
            } catch (final RuntimeException e) {
                // the statement's text stays out of the log: it may carry data or a secret
                LOG.log(Level.WARNING, "could not run statement [process=" + processId + ", statement="
                        + PgSql.keyword(part.sql()) + ']', e);
                error(INTERNAL_ERROR, "could not run statement [error=" + e + ']', -1);
                break;
            }
        }
        ready();
    }

    private void simple(final String sql) throws IOException {
        final PgSql.Local local = PgSql.local(sql);
        if (local != null) {
            if (local.hasRow()) {
                localDescription(local, TEXT);
            }
            answer(local);
            return;
        }
        allow(sql);
        final CdbResult result = run(sql, new ParameterTexts(), null);
        if (isQuery(result)) {
            description(result, TEXT);
            rows(result, 0, result.rowCount(), TEXT);
            complete("SELECT " + result.rowCount());
        } else {
            complete(tag(sql, result));
        }
    }

    // a session opened with the read-only secret runs queries, SHOW and EXPLAIN only
    private void allow(final String sql) {
        if (role != Role.OWNER && !Access.readOnly(sql)) {
            throw new Refused(INSUFFICIENT_PRIVILEGE, "refuse a change with the read-only secret [statement="
                    + PgSql.keyword(sql) + ']', null);
        }
    }

    // the statement runs under its deadline, which cancels it as a cancel request would; a result with more rows than
    // the limit is refused rather than cut short, so a client never takes a partial answer for the whole one
    private CdbResult run(
            final String sql,
            final ParameterTexts texts,
            final IntFunction<CdbType> parameterNullTypes
    ) {
        final QueryDeadlines.Query statement = new QueryDeadlines.Query(new CdbCancel());
        running = statement;
        final long startNanos = System.nanoTime();
        final long deadlineMillis = Limits.deadlineMillis(sql, policy.deadlineMillis());
        final Runnable ended = deadlines.start(statement, deadlineMillis);
        final CdbResult result;
        try {
            result = engine.run(sql, new StatementOptions(0L, policy.maxRows(), statement.cancel, maxLagMillis,
                    durable, texts, parameterNullTypes, null)).result();
        } catch (final CommitInDoubtException e) {
            throw new Refused(STATEMENT_COMPLETION_UNKNOWN, e.getMessage(), e);
        } catch (final CdbException e) {
            throw refusal(e, statement.cause(), startNanos, deadlineMillis);
        } finally {
            ended.run();
        }
        if (result.truncated()) {
            throw new Refused(PROGRAM_LIMIT_EXCEEDED, "refuse result over the row limit [limit=" + policy.maxRows()
                    + ']', null);
        }
        return result;
    }

    private void parse(final ByteBuffer body) throws IOException {
        final String name = cstring(body);
        final String sql = cstring(body);
        final int declared = body.getShort() & 0xFFFF;
        need(body, (long) declared * Integer.BYTES);
        final int[] oids = new int[Math.max(declared, PgSql.parameterCount(sql))];
        for (int i = 0; i < declared; i++) {
            oids[i] = body.getInt();
        }
        admit(statements, name, "statement");
        final Prepared statement = new Prepared(sql, oids, PgSql.local(sql), PgSql.statements(sql).isEmpty());
        keep(sql);
        kept(statement.keptBytes());
        drop(statements.put(name, statement));
        final Refused refused = tooMuchText("statement", name);
        if (refused != null) {
            drop(statements.remove(name));
            throw refused;
        }
        out.begin('1').end();
    }

    private void bind(final ByteBuffer body) throws IOException {
        final String portal = cstring(body);
        final String name = cstring(body);
        final Prepared statement = statements.get(name);
        if (statement == null) {
            throw new Refused(UNDEFINED_STATEMENT, "unknown prepared statement [name=" + name + ']', null);
        }
        final short[] formats = shorts(body);
        final int count = body.getShort() & 0xFFFF;
        need(body, (long) count * Integer.BYTES);
        if (count > statement.oids().length) {
            throw new CdbException("refuse more parameters than the statement has [name=" + name + ", parameters="
                    + count + ", expected=" + statement.oids().length + ']', -1);
        }
        final ParameterTexts parameters = new ParameterTexts();
        final String[] literals = new String[count];
        for (int i = 0; i < count; i++) {
            final int length = body.getInt();
            if (length < -1) {
                throw new BufferUnderflowException();
            }
            need(body, length);
            final byte[] value = length < 0 ? null : new byte[length];
            if (value != null) {
                body.get(value);
            }
            final int oid = i < statement.oids().length ? statement.oids()[i] : PgTypes.UNSPECIFIED;
            try {
                literals[i] = parameters.literal(i, oid, format(formats, i), value);
            } catch (final CdbException e) {
                throw new CdbException("could not read parameter [parameter=" + (i + 1) + ", error=" + e.getMessage()
                        + ']', e);
            }
        }
        final short[] results = shorts(body);
        final PgSql.Located sql = statement.local() == null ? PgSql.bound(statement.sql(), literals)
                : PgSql.Located.of(statement.sql());
        admit(portals, portal, "portal");
        keep(statement.sql());
        keep(sql.sql());
        final Portal bound = new Portal(statement, sql, results, parameters);
        kept(bound.parameterBytes());
        drop(portals.put(portal, bound));
        final Refused refused = tooMuchText("portal", portal);
        if (refused != null) {
            drop(portals.remove(portal));
            throw refused;
        }
        out.begin('2').end();
    }

    // the refusal of a statement or portal just kept, null when what is kept stays within the limits
    private Refused tooMuchText(final String what, final String name) {
        if (keptLength > MAX_KEPT_LENGTH) {
            return new Refused(PROGRAM_LIMIT_EXCEEDED, "refuse " + what + " over the text a session may keep: close"
                    + " some statements or portals [name=" + name + ", length=" + keptLength + ", limit="
                    + MAX_KEPT_LENGTH + ']', null);
        }
        final long together = policy.kept().get();
        return together <= Policy.MAX_KEPT_TOGETHER ? null : new Refused(OUT_OF_MEMORY, "refuse " + what
                + " while other sessions keep the memory of texts [name=" + name + ", length=" + together + ", limit="
                + Policy.MAX_KEPT_TOGETHER + ']', null);
    }

    private void kept(final long delta) {
        keptLength += delta;
        policy.kept().addAndGet(delta);
    }

    private void keep(final String text) {
        if (keptTexts.merge(text, 1, Integer::sum) == 1) {
            kept(text.length());
        }
    }

    private void release(final String text) {
        if (keptTexts.merge(text, -1, (count, less) -> count + less == 0 ? null : count + less) == null) {
            kept(-text.length());
        }
    }

    private void drop(final Prepared statement) {
        if (statement != null) {
            release(statement.sql());
            kept(-statement.keptBytes());
        }
    }

    private void drop(final Portal portal) {
        if (portal != null) {
            release(portal.statement.sql());
            release(portal.sql.sql());
            kept(-portal.parameterBytes());
            dropRows(portal);
        }
    }

    // its rows are all sent, or never will be
    private void dropRows(final Portal portal) {
        portal.result = null;
        if (portal.keptBytes > 0L) {
            keeping.remove(portal.keptBytes);
            portal.keptBytes = 0L;
        }
    }

    private void dropStatements() {
        statements.values().forEach(this::drop);
        statements.clear();
    }

    // portals end with their transaction, as in PostgreSQL
    private void dropPortals() {
        if (!portals.isEmpty()) {
            portals.values().forEach(this::drop);
            portals.clear();
        }
    }

    private void describe(final ByteBuffer body) throws IOException {
        final char kind = (char) body.get();
        final String name = cstring(body);
        if (kind == 'S') {
            final Prepared statement = statements.get(name);
            if (statement == null) {
                throw new Refused(UNDEFINED_STATEMENT, "unknown prepared statement [name=" + name + ']', null);
            }
            out.begin('t').int16(statement.oids().length);
            for (final int oid : statement.oids()) {
                out.int32(oid);
            }
            out.end();
            if (statement.empty()) {
                out.begin('n').end();
            } else if (statement.local() != null) {
                localDescription(statement.local(), TEXT);
            } else {
                description(describe(statement), TEXT);
            }
            return;
        }
        final Portal portal = portals.get(name);
        if (portal == null) {
            throw new Refused(UNDEFINED_PORTAL, "unknown portal [name=" + name + ']', null);
        }
        if (portal.statement.empty()) {
            out.begin('n').end();
        } else if (portal.statement.local() != null) {
            localDescription(portal.statement.local(), portal.formats);
        } else {
            description(portal.result != null ? portal.result
                    : describe(portal.sql, portal.statement.oids(), portal.texts), portal.formats);
        }
    }

    private CdbResult describe(
            final PgSql.Located sql,
            final int[] oids,
            final ParameterTexts texts
    ) {
        texts.start(sql, false);
        try {
            return oids.length == 0 ? planned(sql.sql(), texts, null, null)
                    : planned(sql.sql(), texts, pos -> parameterNullType(sql, oids, pos, true), sql::parameterEnd);
        } catch (final CdbException e) {
            throw located(e, sql);
        }
    }

    // what a statement that failed with `failure` answers: a cancel says whether the deadline was its cause, a refusal
    // for memory or for commits not yet applied whether sending the statement again can help
    static RuntimeException refusal(
            final CdbException failure,
            final QueryDeadlines.Cause cause,
            final long startNanos,
            final long deadlineMillis
    ) {
        if (failure.isNotYetApplied()) {
            return new Refused(NOT_YET_APPLIED, failure.getMessage(), failure);
        }
        if (failure.isMemoryBusy() || failure.isOverMemory()) {
            return new Refused(failure.isMemoryBusy() ? OUT_OF_MEMORY : PROGRAM_LIMIT_EXCEEDED, failure.getMessage(),
                    failure);
        }
        if (failure.isOutOfRange()) {
            return new Refused(failure.isTimeOutOfRange() ? TIME_OUT_OF_RANGE : NUMBER_OUT_OF_RANGE,
                    failure.getMessage(), failure);
        }
        if (!failure.isCancellation()) {
            return failure;
        }
        final long ranMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        return new Refused(QUERY_CANCELED, cause == QueryDeadlines.Cause.DEADLINE
                ? "cancel statement past its deadline [deadlineMillis=" + deadlineMillis + ", ranMillis=" + ranMillis
                        + ']'
                : failure.getMessage(), failure);
    }

    // describing plans the statement, which may open thousands of files: it ends as the statement itself would
    private CdbResult planned(
            final String sql,
            final ParameterTexts texts,
            final IntFunction<CdbType> parameterNullTypes,
            final IntUnaryOperator parameterEnds
    ) {
        final QueryDeadlines.Query statement = new QueryDeadlines.Query(new CdbCancel());
        running = statement;
        final long startNanos = System.nanoTime();
        final long deadlineMillis = Limits.deadlineMillis(sql, policy.deadlineMillis());
        final Runnable ended = deadlines.start(statement, deadlineMillis);
        try {
            return engine.describe(sql, new StatementOptions(0L, 0, statement.cancel, null, false, texts,
                    parameterNullTypes, parameterEnds));
        } catch (final CdbException e) {
            throw refusal(e, statement.cause(), startNanos, deadlineMillis);
        } finally {
            ended.run();
        }
    }

    // An unspecified parameter describes as NULL, with a fallback for positions that require an integer (LIMIT).
    private CdbResult describe(final Prepared statement) {
        final int[] oids = statement.oids();
        final String[] typed = new String[oids.length];
        for (int i = 0; i < oids.length; i++) {
            typed[i] = PgTypes.placeholder(oids[i]);
        }
        final PgSql.Located sql = PgSql.bound(statement.sql(), typed);
        try {
            return describe(sql, oids, new ParameterTexts());
        } catch (final CdbException e) {
            boolean other = false;
            for (int i = 0; i < oids.length; i++) {
                if (oids[i] == PgTypes.UNSPECIFIED) {
                    typed[i] = "0";
                    other = true;
                }
            }
            if (!other) {
                throw e;
            }
            try {
                return describe(PgSql.bound(statement.sql(), typed), oids, new ParameterTexts());
            } catch (final CdbException _) {
                throw e;
            }
        }
    }

    // Keep (null) in the SQL so arrow predicates still read it as SQL NULL. Expression binding sees its OID.
    private static CdbType parameterNullType(final PgSql.Located sql, final int[] oids, final int pos,
            final boolean describe) {
        if (sql.sql().startsWith(PgTypes.NULL_LITERAL, pos - 1)) {
            final int parameter = sql.parameterAt(pos - 1);
            if (parameter >= 0 && parameter < oids.length) {
                return PgTypes.boundNullType(oids[parameter]);
            }
        }
        return describe && sql.parameterAt(pos) >= 0 && sql.sql().charAt(pos) == '\'' ? CdbType.VARCHAR : null;
    }

    // the statement's memory is held until this call's rows are sent, and what its result holds goes on being counted
    // while its portal keeps rows for a later fetch: until they are sent, the portal closes or its transaction ends
    private void execute(final ByteBuffer body) throws IOException {
        final Portal kept = AnswerMemory.<Portal, IOException>scoped(() -> executeCounted(body));
        if (kept == null) {
            return;
        }
        if (kept.heldBytes > 0L) {
            final long bytes = kept.heldBytes;
            kept.heldBytes = 0L;
            try {
                keeping.add(bytes);
            } catch (final CdbException e) {
                portals.values().remove(kept);
                drop(kept);
                throw refusal(e, null, countingSinceNanos, 0L);
            }
            kept.keptBytes = bytes;
        }
        out.begin('s').end();
    }

    // the portal when it keeps rows for a later fetch, else null
    private Portal executeCounted(final ByteBuffer body) throws IOException {
        // one that is malformed, or names no portal, is a statement that failed
        begun();
        final String name = cstring(body);
        final int maxRows = body.getInt();
        final Portal portal = portals.get(name);
        if (portal == null) {
            throw new Refused(UNDEFINED_PORTAL, "unknown portal [name=" + name + ']', null);
        }
        if (portal.statement.empty()) {
            // not counted, as an empty simple query is not
            counting = false;
            out.begin('I').end();
            return null;
        }
        if (portal.statement.local() != null) {
            answer(portal.statement.local());
            return null;
        }
        if (portal.sent) {
            counting = false;
            complete("SELECT 0");
            return null;
        }
        final boolean first = portal.result == null;
        if (!first) {
            // the statement counted when its first Execute was answered: neither its later rows nor an error or a
            // lost connection among them counts again, and their time is in no statement's
            counting = false;
        } else {
            allow(portal.sql.sql());
            try {
                final int[] oids = portal.statement.oids();
                portal.texts.start(portal.sql, true);
                portal.result = run(portal.sql.sql(), portal.texts,
                        oids.length == 0 ? null : pos -> parameterNullType(portal.sql, oids, pos, false));
            } catch (final CdbException e) {
                throw located(e, portal.sql);
            }
        }
        final CdbResult result = portal.result;
        if (!isQuery(result)) {
            complete(tag(portal.sql.sql(), result));
            return null;
        }
        final int end = maxRows > 0 ? (int) Math.min(result.rowCount(), (long) portal.next + maxRows)
                : result.rowCount();
        try {
            rows(result, portal.next, end, portal.formats);
        } catch (final RuntimeException e) {
            // nothing would count the rows it keeps
            portals.remove(name);
            drop(portal);
            throw e;
        }
        final int sent = end - portal.next;
        portal.next = end;
        if (end < result.rowCount()) {
            if (first) {
                if (keeping == null) {
                    // this Execute's own account, empty again once it ends: the session's from then on. Its client
                    // may be slow to fetch the rest, so no other query waits for it
                    keeping = AnswerMemory.current();
                    keeping.startSending();
                }
                portal.heldBytes = AnswerMemory.current().heldBytes();
            }
            return portal;
        }
        portal.sent = true;
        dropRows(portal);
        complete("SELECT " + sent);
        return null;
    }

    private void close(final ByteBuffer body) throws IOException {
        final char kind = (char) body.get();
        final String name = cstring(body);
        if (kind == 'S') {
            drop(statements.remove(name));
        } else {
            drop(portals.remove(name));
        }
        out.begin('3').end();
    }

    // a session row's one column is VARCHAR, whose binary form is its text, so the format asked changes nothing
    private void answer(final PgSql.Local local) throws IOException {
        switch (local.tag()) {
            case "BEGIN" -> transaction = 'T';
            case "COMMIT", "ROLLBACK" -> {
                transaction = 'I';
                dropPortals();
            }
            case "DEALLOCATE" -> {
                if (local.value() != null) {
                    drop(statements.remove(local.value()));
                }
            }
            case "DEALLOCATE ALL" -> dropStatements();
            case "DISCARD ALL" -> {
                dropPortals();
                dropStatements();
            }
            default -> {
                // the transaction status stays
            }
        }
        if (local.lag() != null) {
            maxLagMillis = local.lag().millis();
        }
        if (local.durable() != null) {
            durable = local.durable().on();
        }
        if ("SET".equals(local.tag()) && local.value() != null) {
            status("application_name", local.value());
        }
        if (local.hasRow()) {
            out.begin('D').int16(1);
            final byte[] value = local.value().getBytes(StandardCharsets.UTF_8);
            out.int32(value.length).bytes(value).end();
        }
        complete(local.tag());
    }

    private void description(final CdbResult result, final short[] formats) throws IOException {
        if (result.columnCount() == 0) {
            out.begin('n').end();
            return;
        }
        out.begin('T').int16(result.columnCount());
        for (int column = 0; column < result.columnCount(); column++) {
            out.cstring(result.columnName(column)).int32(0).int16(0).int32(PgTypes.oid(result.type(column)))
                    .int16(PgTypes.size(result.type(column))).int32(-1).int16(format(formats, column));
        }
        out.end();
    }

    private void localDescription(final PgSql.Local local, final short[] formats) throws IOException {
        if (!local.hasRow()) {
            out.begin('n').end();
            return;
        }
        out.begin('T').int16(1).cstring(local.column()).int32(0).int16(0).int32(PgTypes.VARCHAR).int16(-1).int32(-1)
                .int16(format(formats, 0)).end();
    }

    private void rows(final CdbResult result, final int from, final int to, final short[] formats) throws IOException {
        final int columns = result.columnCount();
        final short[] columnFormats = new short[columns];
        for (int column = 0; column < columns; column++) {
            columnFormats[column] = format(formats, column);
        }
        final CdbResult.Reader reader = result.reader();
        for (int row = from; row < to; row++) {
            reader.moveTo(row);
            out.begin('D').int16(columns);
            try {
                for (int column = 0; column < columns; column++) {
                    PgTypes.value(out, reader, column, columnFormats[column]);
                }
            } catch (final OutOfMemoryError e) {
                // the message needs its length first, so a row is held whole; the error takes its place in the buffer
                throw new Refused(PROGRAM_LIMIT_EXCEEDED, "cannot hold a row's message in memory [row=" + row
                        + ", error=" + e + ']', null);
            }
            out.end();
        }
    }

    private void complete(final String tag) throws IOException {
        out.begin('C').cstring(tag).end();
    }

    private void ready() throws IOException {
        if (transaction == 'I') {
            dropPortals();
        }
        out.begin('Z').int8(transaction).end();
        flush();
    }

    private void begun() {
        counting = true;
        countingSinceNanos = System.nanoTime();
    }

    // the statement begun last is answered, in the buffer at least; nothing to do when none is running, as after a
    // portal's later rows or an error in a Close
    private void ended(final String status) throws IOException {
        if (counting) {
            counting = false;
            unsent.add(new Ran(status, System.nanoTime() - countingSinceNanos, out.written()));
            if (unsent.size() >= MAX_UNSENT) {
                flush();
            }
        }
    }

    private void flush() throws IOException {
        final long startNanos = System.nanoTime();
        try {
            out.flush();
        } finally {
            count(System.nanoTime() - startNanos);
        }
    }

    // A statement whose answer was sent whole keeps its status, even when a later send failed; any other was cut. Its
    // time ends when its answer is written to the output, what that sends on the way included. The send after it is
    // added only when no other statement waits for it: one slow send must not make a whole batch look slow.
    private void count(final long sendNanos) {
        final long sent = out.sent();
        final long aloneNanos = unsent.size() == 1 ? sendNanos : 0L;
        for (final Ran statement : unsent) {
            policy.metrics().countPgStatement(statement.status(), statement.end() <= sent,
                    statement.nanos() + aloneNanos);
        }
        unsent.clear();
    }

    private void status(final String name, final String value) throws IOException {
        out.begin('S').cstring(name).cstring(value).end();
    }

    // an error in the extended protocol: answered, then every message up to the next Sync is passed over; any other
    // message, an unknown one included, has no Sync to come, so it is answered and the session made ready again
    private void failed(final char type, final String code, final String message, final int position)
            throws IOException {
        if (type == 'P' || type == 'B' || type == 'D') {
            // the statement ends here: its Execute, if sent, is passed over
            counting = true;
        }
        error(code, message, position);
        switch (type) {
            case 'P', 'B', 'D', 'E', 'C', 'H' -> skipping = true;
            default -> ready();
        }
    }

    // `position` is an offset in characters (code points) in the text the client sent (its query, or its parsed
    // statement), -1 for none; the P field counts from 1
    private void error(final String code, final String message, final int position) throws IOException {
        if (transaction != 'I') {
            transaction = 'E';
        }
        out.begin('E').int8('S').cstring("ERROR").int8('V').cstring("ERROR").int8('C').cstring(code).int8('M')
                .cstring(message == null ? "" : message);
        if (position >= 0) {
            out.int8('P').cstring(Integer.toString(position + 1));
        }
        out.int8(0).end();
        ended(code);
    }

    private void fatal(final String code, final String message) throws IOException {
        out.begin('E').int8('S').cstring("FATAL").int8('V').cstring("FATAL").int8('C').cstring(code)
                .int8('M').cstring(message).int8(0).end();
        ended(code);
        flush();
        LOG.log(Level.DEBUG, () -> "closed pg session [process=" + processId + ", reason=" + message + ']');
    }

    private byte[] read(final int length) throws IOException {
        final byte[] bytes = in.readNBytes(length);
        if (bytes.length < length) {
            throw new EOFException("connection closed inside a message [length=" + length + ']');
        }
        return bytes;
    }

    private static <V> void admit(final Map<String, V> map, final String name, final String what) {
        if (!name.isEmpty() && !map.containsKey(name) && map.size() >= MAX_PREPARED) {
            throw new CdbException("refuse " + what + " over the limit [name=" + name + ", limit=" + MAX_PREPARED
                    + ']', -1);
        }
    }

    // cdb's failure with its position moved from the bound text it ran to the statement the client parsed
    private static CdbException located(final CdbException e, final PgSql.Located sql) {
        return new CdbException(e.getMessage(), sql.offset(e.position()), e);
    }

    private static boolean isQuery(final CdbResult result) {
        return result.columnCount() > 0 || result.updateCount() < 0;
    }

    private static String tag(final String sql, final CdbResult result) {
        final long count = Math.max(0, result.updateCount());
        final String keyword = PgSql.keyword(sql);
        return switch (keyword) {
            case "INSERT" -> "INSERT 0 " + count;
            case "UPDATE", "DELETE" -> keyword + ' ' + count;
            case "CREATE", "ALTER", "DROP", "TRUNCATE" -> keyword + " TABLE";
            default -> keyword;
        };
    }

    // PostgreSQL's format codes: none for all text, one for every column or parameter, else one each
    private static short format(final short[] formats, final int index) {
        if (formats.length == 0) {
            return 0;
        }
        return formats.length == 1 ? formats[0] : index < formats.length ? formats[index] : 0;
    }

    // a message shorter than the `bytes` it claims to hold next is malformed, refused before anything is sized by it
    private static void need(final ByteBuffer body, final long bytes) {
        if (bytes > body.remaining()) {
            throw new BufferUnderflowException();
        }
    }

    private static short[] shorts(final ByteBuffer body) {
        final int count = body.getShort() & 0xFFFF;
        need(body, (long) count * Short.BYTES);
        final short[] values = new short[count];
        for (int i = 0; i < values.length; i++) {
            values[i] = body.getShort();
        }
        return values;
    }

    private static Map<String, String> parameters(final ByteBuffer body) {
        final Map<String, String> parameters = new HashMap<>();
        while (body.hasRemaining()) {
            final String key = cstring(body);
            if (key.isEmpty()) {
                break;
            }
            parameters.put(key, cstring(body));
        }
        return parameters;
    }

    private static String cstring(final ByteBuffer body) {
        final int start = body.position();
        int end = start;
        while (end < body.limit() && body.get(end) != 0) {
            end++;
        }
        if (end == body.limit()) {
            throw new CdbException("unterminated string in message [offset=" + start + ']', -1);
        }
        body.position(end + 1);
        return PgTypes.decodeText(body.array(), start, end - start);
    }

    /** Where a cancel request goes: the server, which knows every started session by its process id. */
    @FunctionalInterface
    interface Cancels {

        /** Cancels the statement of the session {@code processId} when {@code secretKey} is its key. */
        void cancel(int processId, int secretKey);
    }

    /** How a connection is secured: the server, which holds the TLS identity and the connection's socket. */
    @FunctionalInterface
    interface Upgrade {

        /** The connection's socket with its TLS handshake done, as a server; an IOException ends the connection. */
        Socket secure() throws IOException;
    }

    /** Where a statement's deadline is kept: the server, which owns the threads that time it. */
    @FunctionalInterface
    interface Deadlines {

        /**
         * Cancels {@code statement} once {@code deadlineMillis} pass, unless the returned action, the statement's end,
         * ran.
         */
        Runnable start(QueryDeadlines.Query statement, long deadlineMillis);
    }

    /**
     * What the server sets for each of its sessions: the secrets a password must match ({@code null}: no password
     * asked, every client the owner), how long a statement other than a {@code BACKUP} may run, how many rows a result
     * may hold, where its statements are counted, the bytes left for large messages, a permit each, which the
     * sessions share, and what all of them keep of their statements and portals.
     */
    record Policy(Secrets secrets, long deadlineMillis, int maxRows, Metrics metrics, Semaphore messages,
            AtomicLong kept) {

        /** The most all sessions keep together: a quarter of the heap, and no less than one of them may. */
        static final long MAX_KEPT_TOGETHER = Math.max(MAX_KEPT_LENGTH, Runtime.getRuntime().maxMemory() / 4L);

        @TestOnly
        Policy(final Secrets secrets, final long deadlineMillis, final int maxRows, final Metrics metrics) {
            this(secrets, deadlineMillis, maxRows, metrics, newMessageBudget(), new AtomicLong());
        }

        /** What a server's sessions draw from; fair, so that smaller messages do not pass a large one over. */
        static Semaphore newMessageBudget() {
            return new Semaphore(Limits.PG_MESSAGE_BUDGET_BYTES, true);
        }
    }

    /**
     * A parsed statement: its SQL with {@code $n} placeholders, a type per parameter (0 unspecified), the answer of one
     * answered here, and whether it is empty: spaces, comments and {@code ;} alone.
     */
    private record Prepared(String sql, int[] oids, PgSql.Local local, boolean empty) {

        private long keptBytes() {
            return (long) Integer.BYTES * oids.length;
        }
    }

    /**
     * A statement run: {@code ok} or the SQLSTATE of its error, how long it took up to its last message, and where that
     * message ends in the bytes {@link PgOutput#written}; {@link Long#MAX_VALUE} for one that never got there.
     */
    private record Ran(String status, long nanos, long end) {
    }

    /**
     * A statement refused or stopped with a SQLSTATE of its own: a cancel request or the deadline, the read-only
     * secret, the row limit, the memory of queries, a change whose durability is unknown, a name nothing has.
     */
    private static final class Refused extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final String code;

        Refused(final String code, final String message, final CdbException cause) {
            super(message, cause, false, false);
            this.code = code;
        }
    }

    /**
     * A bound statement: the SQL cdb runs, located in the parsed one, the result formats asked, how its text
     * constants read where an array or a BINARY goes, and, once run, its rows until the last is sent, the next to
     * send, and the bytes they hold.
     */
    private static final class Portal {

        private final short[] formats;
        private final PgSql.Located sql;
        private final Prepared statement;
        private final ParameterTexts texts;
        // what the first Execute's rows held as it ended, not counted yet
        private long heldBytes;
        // what the session's account counts for the rows kept
        private long keptBytes;
        private int next;
        private CdbResult result;
        // whether the last row was sent, and the rows let go
        private boolean sent;

        Portal(
                final Prepared statement,
                final PgSql.Located sql,
                final short[] formats,
                final ParameterTexts texts
        ) {
            this.statement = statement;
            this.sql = sql;
            this.formats = formats;
            this.texts = texts;
        }

        private long parameterBytes() {
            return statement.keptBytes() + (long) Integer.BYTES * sql.spans().length + texts.keptBytes();
        }
    }
}

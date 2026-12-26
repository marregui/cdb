package dev.marregui.cdb.server;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.security.SecureRandom;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.server.wire.Limits;
import dev.marregui.cdb.internal.server.wire.Metrics;
import dev.marregui.cdb.internal.server.wire.PgOutput;

/**
 * cdb over the PostgreSQL wire (protocol 3.0), with session behaviour defined by {@link PgSession}.
 * The listener, each admitted connection and one scheduler for startup and statement deadlines use platform
 * threads. They can accept and cancel queries while virtual-thread carriers are busy. Once all
 * {@link #MAX_CONNECTIONS} connection permits are in use, up to {@link #MAX_CANCEL_CONNECTIONS} extra connections
 * can each send a cancel request within {@link #CANCEL_STARTUP_TIMEOUT_MILLIS}, including any preceding SSL or
 * GSSENC negotiation. A connection that has not finished sending its startup packet and password within
 * {@link #STARTUP_TIMEOUT_MILLIS}, however it spreads the bytes, or sends nothing for
 * {@link #IDLE_TIMEOUT_MILLIS} once started, is closed and its place freed, and so is a started one whose client
 * takes nothing of what is sent to it for {@link Limits#RESPONSE_WRITE_MILLIS}, or takes as long to send a message that
 * holds a share of {@link Limits#PG_MESSAGE_BUDGET_BYTES}. A cancel
 * request naming a started session's process id and secret key cancels the statement that session runs, as
 * PostgreSQL's does. Served with {@link Secrets}, a client's password is the owner's or the
 * read-only secret, else it is refused; served without, any client is the owner. A query is cancelled at
 * {@link Limits#QUERY_DEADLINE_MILLIS}. The same deadline can stop a change reading its sources before commit; a
 * {@code BACKUP} has none.
 * A result is refused past {@link Limits#MAX_ROWS} rows. Started and stopped by its owner, beside {@link CdbServer};
 * one per Cdb.
 */
public final class PgServer implements AutoCloseable {

    /** Not measured: Cosa holds a few connections and Grafana a pool of a few more; the same bound as HTTP's. */
    static final int MAX_CONNECTIONS = Limits.MAX_REQUESTS;
    /**
     * A client sends its startup packet, and its password when asked, as soon as it connects; ten seconds frees a
     * place held by a connection that never does (PostgreSQL's {@code authentication_timeout} is 60 seconds).
     */
    static final int STARTUP_TIMEOUT_MILLIS = 10_000;
    /** QuestDB's {@code pg.net.connection.timeout} default: a started connection silent this long is closed. */
    static final int IDLE_TIMEOUT_MILLIS = 300_000;
    private static final System.Logger LOG = System.getLogger(PgServer.class.getName());
    /** A small reserve for overlapping cancels and silent clients without admitting another regular session. */
    private static final int MAX_CANCEL_CONNECTIONS = 4;
    /** A cancel and any preceding negotiation take a few short packets. Allow one second before freeing its slot. */
    static final int CANCEL_STARTUP_TIMEOUT_MILLIS = 1_000;
    /** Not measured: a query of the corpus runs in milliseconds; five seconds outlasts any of them. */
    private static final long DRAIN_MILLIS = 5_000L;
    /** The pause after a failed accept, so a lasting failure does not keep a core busy; not measured. */
    private static final long ACCEPT_RETRY_MILLIS = 100L;

    private final ExecutorService acceptor;
    // At saturation use the cancel-only reserve. Close further arrivals unanswered when that reserve is full.
    private final Semaphore cancelPermits = new Semaphore(MAX_CANCEL_CONNECTIONS);
    private final Cdb cdb;
    private final ExecutorService connections;
    private final ScheduledThreadPoolExecutor deadlines;
    private final int idleTimeoutMillis;
    // the secret key of each session's BackendKeyData, which a cancel request must repeat
    private final SecureRandom keys = new SecureRandom();
    // the started sessions by process id: added and removed by each session's thread, read by a cancel request's
    private final ConcurrentHashMap<Integer, PgSession> live = new ConcurrentHashMap<>();
    // Admission and the close transition use this monitor so no connection can escape the shutdown sweep.
    private final Set<Socket> open = new HashSet<>();
    private final Semaphore permits = new Semaphore(MAX_CONNECTIONS);
    private final PgSession.Policy policy;
    private final int port;
    // how long a started connection's client may take nothing of what is sent to it
    private final long responseWriteMillis;
    private final Set<CdbCancel> queries = ConcurrentHashMap.newKeySet();
    private final AtomicInteger sessions = new AtomicInteger();
    private final ServerSocket socket;
    private final int startupTimeoutMillis;
    // the TLS identity a client may secure its connection with, which every startup must then do; null: no TLS
    private final SSLContext tls;
    // Consecutive thread allocation failures, counted only by the listener.
    private long failedAdmissions;
    // Written by close, read by the listener, connection admission and statement deadline registration.
    private volatile boolean closed;

    private PgServer(
            final Cdb cdb,
            final ServerSocket socket,
            final int startupTimeoutMillis,
            final int idleTimeoutMillis,
            final long responseWriteMillis,
            final PgSession.Policy policy,
            final ThreadFactory connectionFactory,
            final SSLContext tls) {
        this.cdb = cdb;
        this.responseWriteMillis = responseWriteMillis;
        this.tls = tls;
        this.socket = socket;
        this.port = socket.getLocalPort();
        this.startupTimeoutMillis = startupTimeoutMillis;
        this.idleTimeoutMillis = idleTimeoutMillis;
        this.policy = policy;
        acceptor = Executors.newThreadPerTaskExecutor(Thread.ofPlatform().daemon()
                .name("cdb-pg-accept-" + port).factory());
        final ThreadFactory factory = connectionFactory == null
                ? Thread.ofPlatform().daemon().name("cdb-pg-session-" + port + '-', 1).factory()
                : connectionFactory;
        connections = Executors.newThreadPerTaskExecutor(factory);
        deadlines = new ScheduledThreadPoolExecutor(1,
                Thread.ofPlatform().daemon().name("cdb-pg-deadline-" + port).factory());
        deadlines.setRemoveOnCancelPolicy(true);
        deadlines.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    /** Serves {@code cdb} on {@code address} until {@link #close()}, to any client, as the owner. */
    public static PgServer start(final Cdb cdb, final InetSocketAddress address) {
        return start(cdb, address, null);
    }

    /**
     * Serves {@code cdb} on {@code address} until {@link #close()}, to a client whose password is one of
     * {@code secrets}; {@code secrets} null serves any client, as the owner.
     */
    public static PgServer start(final Cdb cdb, final InetSocketAddress address, final Secrets secrets) {
        return start(cdb, address, secrets, null);
    }

    /**
     * Serves {@code cdb} on {@code address} until {@link #close()}, to a client whose password is one of
     * {@code secrets}, over TLS with {@code tls}'s identity: a client must ask for TLS ({@code sslmode=require}) before
     * its startup. {@code tls} null serves without TLS.
     */
    public static PgServer start(final Cdb cdb, final InetSocketAddress address, final Secrets secrets,
            final SSLContext tls) {
        return start(cdb, address, secrets, tls, null);
    }

    /**
     * As {@link #start(Cdb, InetSocketAddress, Secrets, SSLContext)}, with this server's connections and statements
     * shown by {@code http}'s {@code GET /metrics}; {@code http} null shows them nowhere, as the other starts do.
     */
    public static PgServer start(final Cdb cdb, final InetSocketAddress address, final Secrets secrets,
            final SSLContext tls, final CdbServer http) {
        return start(cdb, address, secrets, STARTUP_TIMEOUT_MILLIS, IDLE_TIMEOUT_MILLIS, Limits.RESPONSE_WRITE_MILLIS,
                Limits.QUERY_DEADLINE_MILLIS, Limits.MAX_ROWS, tls, http == null ? new Metrics() : http.metrics());
    }

    // the timeouts and the bounds are the tests' to shorten
    static PgServer start(
            final Cdb cdb,
            final InetSocketAddress address,
            final Secrets secrets,
            final int startupTimeoutMillis,
            final int idleTimeoutMillis,
            final long deadlineMillis,
            final int maxRows) {
        return start(cdb, address, secrets, startupTimeoutMillis, idleTimeoutMillis, Limits.RESPONSE_WRITE_MILLIS,
                deadlineMillis, maxRows);
    }

    // the same with the time a client may take nothing of its answers
    static PgServer start(
            final Cdb cdb,
            final InetSocketAddress address,
            final Secrets secrets,
            final int startupTimeoutMillis,
            final int idleTimeoutMillis,
            final long responseWriteMillis,
            final long deadlineMillis,
            final int maxRows) {
        return start(cdb, address, secrets, startupTimeoutMillis, idleTimeoutMillis, responseWriteMillis,
                deadlineMillis, maxRows, null, new Metrics());
    }

    private static PgServer start(
            final Cdb cdb,
            final InetSocketAddress address,
            final Secrets secrets,
            final int startupTimeoutMillis,
            final int idleTimeoutMillis,
            final long responseWriteMillis,
            final long deadlineMillis,
            final int maxRows,
            final SSLContext tls,
            final Metrics metrics) {
        final ServerSocket socket;
        try {
            socket = new ServerSocket();
            try {
                socket.setReuseAddress(true);
                socket.bind(address);
            } catch (final IOException | RuntimeException | Error e) {
                closeListener(socket);
                throw e;
            }
        } catch (final IOException e) {
            throw new CdbException("could not serve cdb over pg wire [address=" + address + ']', e);
        }
        return startBound(cdb, socket, startupTimeoutMillis, idleTimeoutMillis, responseWriteMillis,
                new PgSession.Policy(secrets, deadlineMillis, maxRows, metrics, PgSession.Policy.newMessageBudget(),
                        new AtomicLong()),
                null, tls);
    }

    /** Takes ownership of a bound socket and lets tests control connection thread creation. */
    @TestOnly
    static PgServer start(
            final Cdb cdb,
            final ServerSocket socket,
            final ThreadFactory connectionFactory) {
        return startBound(cdb, socket, STARTUP_TIMEOUT_MILLIS, IDLE_TIMEOUT_MILLIS, Limits.RESPONSE_WRITE_MILLIS,
                new PgSession.Policy(null, Limits.QUERY_DEADLINE_MILLIS, Limits.MAX_ROWS, new Metrics(),
                        PgSession.Policy.newMessageBudget(),
                        new AtomicLong()), connectionFactory, null);
    }

    private static PgServer startBound(
            final Cdb cdb,
            final ServerSocket socket,
            final int startupTimeoutMillis,
            final int idleTimeoutMillis,
            final long responseWriteMillis,
            final PgSession.Policy policy,
            final ThreadFactory connectionFactory,
            final SSLContext tls) {
        final PgServer server;
        try {
            server = new PgServer(cdb, socket, startupTimeoutMillis, idleTimeoutMillis, responseWriteMillis, policy,
                    connectionFactory, tls);
        } catch (final RuntimeException | Error e) {
            closeListener(socket);
            throw e;
        }
        try {
            server.deadlines.prestartCoreThread();
            policy.metrics().servePg();
            server.acceptor.execute(server::accept);
        } catch (final RuntimeException | Error e) {
            server.close();
            throw e;
        }
        LOG.log(Level.INFO, "serving cdb over pg wire [address=" + socket.getLocalSocketAddress() + ']');
        return server;
    }

    /** The port served, the real one when started on port 0. */
    public int port() {
        return port;
    }

    /** Stops serving; idempotent. Open connections are closed; their threads get a bounded time to end. */
    @Override
    public synchronized void close() {
        final Socket[] closing;
        synchronized (open) {
            if (closed) {
                return;
            }
            closed = true;
            closing = open.toArray(Socket[]::new);
        }
        closeListener(socket);
        acceptor.shutdown();
        connections.shutdown();
        deadlines.shutdown();
        queries.forEach(CdbCancel::cancel);
        for (final Socket connection : closing) {
            quietly(connection);
        }
        final long drainNanos = TimeUnit.MILLISECONDS.toNanos(DRAIN_MILLIS);
        final long startNanos = System.nanoTime();
        try {
            final boolean accepted = acceptor.awaitTermination(drainNanos, TimeUnit.NANOSECONDS);
            final boolean drained = connections.awaitTermination(
                    Math.max(0L, drainNanos - (System.nanoTime() - startNanos)), TimeUnit.NANOSECONDS);
            final boolean stopped = deadlines.awaitTermination(
                    Math.max(0L, drainNanos - (System.nanoTime() - startNanos)), TimeUnit.NANOSECONDS);
            if (!accepted || !drained || !stopped) {
                LOG.log(Level.WARNING, "pg threads still running at close [port=" + port
                        + ", waitedMillis=" + DRAIN_MILLIS + ']');
            }
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
        } finally {
            // a session past the drain is left to end by itself, its query cancelled and its socket closed: an
            // interrupt during a log force would close the log's channel and fail the table's commits
            acceptor.shutdownNow();
            deadlines.shutdownNow();
        }
        LOG.log(Level.INFO, "stopped serving cdb over pg wire [port=" + port + ']');
    }

    private void accept() {
        boolean failing = false;
        try {
            while (!closed) {
                final Socket connection;
                try {
                    connection = socket.accept();
                } catch (final IOException | RuntimeException | Error e) {
                    if (closed || socket.isClosed()) {
                        return;
                    }
                    // the process out of file descriptors or memory, as a rule: the door stays open for when some is
                    // free
                    if (!failing) {
                        failing = true;
                        LOG.log(Level.WARNING, "cannot accept pg connections, retrying [port=" + port
                                + ", retryMillis=" + ACCEPT_RETRY_MILLIS + ']', e);
                    }
                    LockSupport.parkNanos(this, TimeUnit.MILLISECONDS.toNanos(ACCEPT_RETRY_MILLIS));
                    continue;
                }
                if (failing) {
                    failing = false;
                    LOG.log(Level.INFO, "resumed accepting pg connections [port=" + port + ']');
                }
                admit(connection);
            }
        } catch (final RuntimeException | Error e) {
            // closed first: a client is refused rather than left waiting on a door nobody answers
            closeListener(socket);
            LOG.log(Level.ERROR, "stopped accepting pg connections after a failure [port=" + port + ']', e);
        } finally {
            if (failedAdmissions > 1L) {
                LOG.log(Level.INFO, "ended pg admission after thread allocation failures [port=" + port
                        + ", suppressed=" + (failedAdmissions - 1L) + ']');
            }
        }
    }

    // the permit is taken before the connection's thread exists and released when the thread ends, on every path
    private void admit(final Socket connection) {
        final Semaphore admission;
        if (permits.tryAcquire()) {
            admission = permits;
        } else if (cancelPermits.tryAcquire()) {
            admission = cancelPermits;
        } else {
            LOG.log(Level.DEBUG, "refuse pg connection over the limit [sessionLimit=" + MAX_CONNECTIONS
                    + ", cancelLimit=" + MAX_CANCEL_CONNECTIONS + ']');
            policy.metrics().countPgRefused();
            quietly(connection);
            return;
        }
        policy.metrics().countPgOpened();
        boolean submitted = false;
        try {
            synchronized (open) {
                if (!closed) {
                    open.add(connection);
                }
            }
            if (closed) {
                return;
            }
            final int id = sessions.incrementAndGet();
            final Runnable task = () -> {
                try {
                    serve(connection, id, admission == cancelPermits);
                } finally {
                    release(connection, admission);
                }
            };
            try {
                connections.execute(task);
            } catch (final OutOfMemoryError e) {
                if (failedAdmissions++ == 0L) {
                    LOG.log(Level.WARNING, "could not start pg connection thread [port=" + port + ']', e);
                }
                return;
            }
            submitted = true;
            if (failedAdmissions != 0L) {
                final long suppressed = failedAdmissions - 1L;
                failedAdmissions = 0L;
                LOG.log(Level.INFO, "resumed admitting pg connections [port=" + port + ", suppressed="
                        + suppressed + ']');
            }
        } catch (final RejectedExecutionException e) {
            if (!closed) {
                throw e;
            }
        } finally {
            if (!submitted) {
                release(connection, admission);
            }
        }
    }

    private void release(final Socket connection, final Semaphore admission) {
        try {
            quietly(connection);
        } finally {
            synchronized (open) {
                open.remove(connection);
            }
            policy.metrics().countPgClosed();
            admission.release();
        }
    }

    private void serve(final Socket connection, final int id, final boolean cancelOnly) {
        final int timeoutMillis = cancelOnly ? CANCEL_STARTUP_TIMEOUT_MILLIS : startupTimeoutMillis;
        try {
            connection.setTcpNoDelay(true);
            connection.setSoTimeout(timeoutMillis);
            final DataInputStream in = new DataInputStream(new BufferedInputStream(connection.getInputStream()));
            final PgSession session = new PgSession(cdb, in, new PgOutput(connection.getOutputStream()), id,
                    cancelOnly ? 0 : keys.nextInt(), policy, this::cancel, this::watch,
                    tls == null ? null : () -> secure(connection));
            final long startNanos = System.nanoTime();
            final Runnable started = startupDeadline(connection, id, timeoutMillis);
            final boolean isStarted;
            try {
                isStarted = session.startup(cancelOnly);
            } catch (final IOException e) {
                // too slow for a place kept for cancel requests: the socket's timeout and the startup's deadline both
                // end it, each with its own exception, so the time tells it from a client that left
                if (cancelOnly && System.nanoTime() - startNanos >= TimeUnit.MILLISECONDS.toNanos(timeoutMillis)) {
                    policy.metrics().countPgRefused();
                }
                throw e;
            } finally {
                started.run();
            }
            if (isStarted) {
                connection.setSoTimeout(idleTimeoutMillis);
                live.put(id, session);
                final Runnable ended = writeDeadline(connection, id, session);
                try {
                    session.run();
                } finally {
                    ended.run();
                    live.remove(id);
                }
            }
        } catch (final SocketTimeoutException _) {
            LOG.log(Level.DEBUG, () -> "close silent pg connection [session=" + id + ", startupTimeoutMillis="
                    + timeoutMillis + ", idleTimeoutMillis=" + idleTimeoutMillis + ']');
        } catch (final SocketException | EOFException e) {
            LOG.log(Level.DEBUG, () -> "pg connection ended [session=" + id + ", reason=" + e.getMessage() + ']');
        } catch (final IOException e) {
            LOG.log(Level.DEBUG, () -> "pg connection failed [session=" + id + ']', e);
        }
    }

    // the connection as a TLS server socket over it, its handshake done within the socket's timeout; closing either
    // closes both, and the shutdown sweep closes the plain one
    private SSLSocket secure(final Socket connection) throws IOException {
        final SSLSocket secured = (SSLSocket) tls.getSocketFactory().createSocket(connection, null, true);
        secured.setUseClientMode(false);
        secured.startHandshake();
        return secured;
    }

    // a cancel request's connection names the session to cancel; an unknown process id or a wrong key does nothing,
    // as in PostgreSQL, and the request's connection is closed either way
    private void cancel(final int processId, final int secretKey) {
        final PgSession session = live.get(processId);
        if (session != null) {
            session.cancel(secretKey);
        }
    }

    // Register before checking close. A statement either sees close here or its cancel is in the shutdown sweep.
    private Runnable watch(final CdbCancel cancel, final long deadlineMillis) {
        queries.add(cancel);
        if (closed) {
            cancel.cancel();
            queries.remove(cancel);
            return () -> { };
        }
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

    // the startup's deadline, from the connection's start: the socket's timeout bounds each read only, so a client
    // trickling its startup packet and password a byte at a time would hold its place for as many reads as it has
    // bytes. Each connection has at most two scheduled deadlines: its startup's, then a statement's and its writes'.
    private Runnable startupDeadline(final Socket connection, final int id, final int timeoutMillis) {
        try {
            final ScheduledFuture<?> deadline = deadlines.schedule(() -> {
                quietly(connection);
                LOG.log(Level.DEBUG, () -> "close pg connection past its startup deadline [session=" + id
                        + ", startupTimeoutMillis=" + timeoutMillis + ']');
            }, timeoutMillis, TimeUnit.MILLISECONDS);
            return () -> deadline.cancel(false);
        } catch (final RejectedExecutionException _) {
            quietly(connection);
            return () -> { };
        }
    }

    // the deadline of each write to a started connection: a blocked write has no timeout of its own, so a client that
    // stops reading would hold its place and its query's memory for as long as it keeps the connection open. It looks
    // four times within the limit rather than being scheduled for each write, so it closes a quarter late at most. The
    // same look ends a large message that does not arrive, as the bytes it holds are taken from every session. It
    // closes the plain socket: closing the TLS one may wait for the write it is to end
    private Runnable writeDeadline(final Socket connection, final int id, final PgSession session) {
        final long limitNanos = TimeUnit.MILLISECONDS.toNanos(responseWriteMillis);
        final long periodNanos = Math.max(1L, limitNanos / 4L);
        try {
            final ScheduledFuture<?> deadline = deadlines.scheduleWithFixedDelay(() -> {
                if (session.stalledNanos() >= limitNanos && !connection.isClosed()) {
                    quietly(connection);
                    LOG.log(Level.DEBUG, () -> "close pg connection that stopped reading [session=" + id
                            + ", responseWriteMillis=" + responseWriteMillis + ']');
                } else if (session.readingNanos() >= limitNanos && !connection.isClosed()) {
                    quietly(connection);
                    LOG.log(Level.DEBUG, () -> "close pg connection that did not finish a large message [session=" + id
                            + ", limitMillis=" + responseWriteMillis + ']');
                }
            }, periodNanos, periodNanos, TimeUnit.NANOSECONDS);
            return () -> deadline.cancel(false);
        } catch (final RejectedExecutionException _) {
            quietly(connection);
            return () -> { };
        }
    }

    private static void closeListener(final ServerSocket socket) {
        try {
            socket.close();
        } catch (final IOException e) {
            LOG.log(Level.WARNING, "could not close the pg listener [port=" + socket.getLocalPort() + ']', e);
        }
    }

    private static void quietly(final Socket connection) {
        try {
            connection.close();
        } catch (final IOException e) {
            LOG.log(Level.DEBUG, () -> "could not close pg connection [remote="
                    + connection.getRemoteSocketAddress() + ']', e);
        }
    }
}

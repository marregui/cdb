import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * The clients of a soak, each on its own schedule. A request is due at a fixed moment whatever the server does, and its
 * latency counts from there: a stall shows in every request it held up. A client sends its batches in order and each
 * until it is acknowledged; the rows a gateway kept while it had no connection go beside its new ones.
 */
final class Load implements AutoCloseable {

    /** About as long as a restart takes, so a client is back soon after the server is. */
    private static final long BACKOFF_CAP_MILLIS = 1_000;
    private static final String GATEWAY_CUT_OFF = "gateway-1";
    /** Longer than a restart: a client that gives up sooner would lose rows a healthy server takes a moment later. */
    private static final Duration GIVE_UP = Duration.ofSeconds(180);
    private static final int HEAVY_EVERY_MILLIS = 30_000;
    private static final long HOUR_SECONDS = 3_600;
    private static final int REFUSED_EVERY_MILLIS = 10_000;
    /**
     * How many buffered batches the gateway puts in one request when it is back, and how often it sends one. A batch
     * comes every second, so what it kept in a run of 30 minutes, 180 batches, is sent in 3 s: well before the kill.
     * Chosen for that, not measured on a gateway.
     */
    private static final int REPLAY_BATCHES = 10;
    private static final int REPLAY_EVERY_MILLIS = 100;
    private static final int REPORT_EVERY_MILLIS = 2_000;
    /** The status of a write whose rows are all in the server's log. */
    private static final int ROWS_KEPT = 204;

    private final AtomicLongArray acknowledged;
    private final Faults faults;
    /** When the server last acknowledged a planned row for the first time, in milliseconds of the run. */
    private final AtomicLong lastAcknowledgedMillis = new AtomicLong();
    private final AtomicLong late = new AtomicLong();
    /** The oldest row that the gateway without a connection keeps, or will keep; the largest long once all are sent. */
    private final AtomicLong lateOpenMicros = new AtomicLong(Long.MAX_VALUE);
    private final Node node;
    /** The oldest batch of each lane that may not be acknowledged yet. */
    private final AtomicLongArray openBatches;
    private final Plan plan;
    private final AtomicLong refused = new AtomicLong();
    private final AtomicLong reportsAsked = new AtomicLong();
    private final AtomicLong sentTwice = new AtomicLong();
    private final boolean skipRow;
    private final long startNanos = System.nanoTime();
    private final AtomicBoolean stopped = new AtomicBoolean();
    private final List<Thread> threads = new ArrayList<>();
    private final Timeline timeline;
    private final Timings timings;

    /**
     * Starts the clients.
     *
     * @param skipRow leaves out one row planned just before the kill, to prove that the check of the rows finds it
     */
    Load(final Node node, final Plan plan, final Timeline timeline, final Timings timings, final Faults faults,
            final boolean skipRow) {
        this.node = node;
        this.plan = plan;
        this.timeline = timeline;
        this.timings = timings;
        this.faults = faults;
        this.skipRow = skipRow;
        openBatches = new AtomicLongArray(plan.lanes().size());
        acknowledged = new AtomicLongArray(Plan.Table.values().length);
        for (final Plan.Lane lane : plan.lanes()) {
            if (lane.source().equals(GATEWAY_CUT_OFF)) {
                final List<Long> kept = new ArrayList<>();
                for (long batch = 0; batch < lane.batchesIn(timeline.runMillis()); batch++) {
                    if (timeline.disconnected(lane.dueMillis(batch))) {
                        kept.add(batch);
                    }
                }
                lateOpenMicros.set(lane.firstMicros(kept.getFirst()));
                start("late-" + lane.source(), () -> runLate(lane, kept));
            }
            start("lane-" + lane.table().sqlName + '-' + lane.source(), () -> runLane(lane));
        }
        final Report[] reports = Report.values();
        for (final Report report : reports) {
            if (!report.wire) {
                final int everyMillis = report == Report.HEAVY_HISTORY ? HEAVY_EVERY_MILLIS : REPORT_EVERY_MILLIS;
                final long offsetMillis = everyMillis * (2L * report.ordinal() + 1) / (2L * reports.length);
                start("report-" + report.label, () -> runReport(report, offsetMillis, everyMillis));
            }
        }
        start("wire", this::runWire);
        start("refused", this::runRefused);
    }

    /** Ends the clients that still run. */
    @Override
    public void close() {
        stopped.set(true);
        for (final Thread thread : threads) {
            thread.interrupt();
        }
    }

    /** The rows acknowledged for {@code table} in the run, rows sent twice counted once. */
    long acknowledged(final Plan.Table table) {
        return acknowledged.get(table.ordinal());
    }

    /** Waits until every client has sent what it had to. */
    void await() throws InterruptedException {
        final long deadlineNanos = startNanos + Duration.ofMillis(timeline.runMillis()).plus(GIVE_UP).toNanos();
        for (final Thread thread : threads) {
            if (!thread.join(Duration.ofNanos(Math.max(1, deadlineNanos - System.nanoTime())))) {
                faults.unexpected(thread.getName(), "did not end in time");
            }
        }
    }

    /** Waits until {@code millis} of the run have passed. */
    void await(final long millis) throws InterruptedException {
        sleepUntil(millis);
    }

    long elapsedMillis() {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    /** When the last of the rows that {@link #acknowledged} counts was acknowledged; 0 when none was. */
    long lastAcknowledgedMillis() {
        return lastAcknowledgedMillis.get();
    }

    /** Rows that reached the server late, from the gateway's buffer. */
    long late() {
        return late.get();
    }

    /** Every row of {@code table} older than this has been acknowledged. */
    long oldestOpenMicros(final Plan.Table table) {
        long oldestMicros = Long.MAX_VALUE;
        for (final Plan.Lane lane : plan.lanes()) {
            if (lane.table() == table) {
                oldestMicros = Math.min(oldestMicros, lane.firstMicros(openBatches.get(lane.id())));
                if (lane.source().equals(GATEWAY_CUT_OFF)) {
                    oldestMicros = Math.min(oldestMicros, lateOpenMicros.get());
                }
            }
        }
        return oldestMicros;
    }

    long refused() {
        return refused.get();
    }

    long reportsAsked() {
        return reportsAsked.get();
    }

    /** Sends the rows from before the run: one request for each hour of each table. */
    static long sendHistory(final Node node, final Plan plan) throws IOException, InterruptedException {
        long sent = 0;
        for (long hour = -Plan.HISTORY_HOURS - 1L; hour <= 0; hour++) {
            for (final Plan.Table table : Plan.Table.values()) {
                final List<Plan.Row> rows = new ArrayList<>();
                final long fromMicros = Plan.START_MICROS + hour * Plan.HOUR_MICROS;
                plan.forEachRow(table, 0, fromMicros, fromMicros + Plan.HOUR_MICROS, rows::add);
                if (rows.isEmpty()) {
                    continue;
                }
                final Node.Reply reply = send(node, table, rows);
                if (reply.status() != ROWS_KEPT) {
                    throw new IOException("history refused [table=" + table.sqlName + ", " + reply.describe() + ']');
                }
                sent += rows.size();
            }
        }
        return sent;
    }

    long sentTwice() {
        return sentTwice.get();
    }

    private static Node.Reply send(final Node node, final Plan.Table table, final List<Plan.Row> rows)
            throws IOException, InterruptedException {
        return table == Plan.Table.TOOL_CALLS
                ? node.post("/write?precision=u&create=false", table.lines(rows), Node.REQUEST_TIMEOUT)
                : node.post("/ingest/" + table.sqlName + "?precision=u&create=false", table.objects(rows),
                        Node.REQUEST_TIMEOUT);
    }

    private void closeWire(final Wire[] held) {
        final Wire wire = held[0];
        held[0] = null;
        if (wire != null) {
            try {
                wire.close();
            } catch (final IOException e) {
                faults.unexpected("wire", "close failed: " + e);
            }
        }
    }

    /**
     * Makes {@code call} until it answers {@code status}, and notes how long that took from the moment it was due.
     * Returns {@code null} when the server refused it for good. A read refused because writes are not applied yet is
     * not made again. It is counted as refused, and its wait is not the time of a report.
     */
    private Node.Reply deliver(final String name, final long dueMillis, final int status, final Call call)
            throws InterruptedException {
        final long dueNanos = startNanos + dueMillis * 1_000_000;
        final long deadlineNanos = System.nanoTime() + GIVE_UP.toNanos();
        boolean cut = false;
        for (int attempt = 0; ; attempt++) {
            final long beganNanos = System.nanoTime();
            boolean again = true;
            boolean notApplied = false;
            String fault;
            try {
                final Node.Reply reply = call.run();
                if (reply.status() == status) {
                    timings.add(name, dueMillis, System.nanoTime() - dueNanos);
                    return reply;
                }
                again = reply.status() == 503;
                notApplied = reply.notApplied();
                fault = reply.describe();
            } catch (final Wire.Refused e) {
                notApplied = e.sqlState.equals(Wire.NOT_APPLIED);
                fault = e.toString();
            } catch (final IOException e) {
                fault = e.toString();
            }
            if (node.provoked(beganNanos)) {
                faults.cut(!cut);
                cut = true;
                again = true;
            } else if (notApplied) {
                faults.readNotApplied();
                return null;
            } else {
                faults.unexpected(name, fault);
            }
            if (!again || System.nanoTime() - deadlineNanos > 0) {
                return null;
            }
            final long backoffMillis = Math.min(BACKOFF_CAP_MILLIS, 50L << Math.min(attempt, 5));
            Thread.sleep(backoffMillis / 2 + ThreadLocalRandom.current().nextLong(backoffMillis / 2 + 1));
        }
    }

    private void deliverReport(final Report report, final long dueMillis, final Call call)
            throws InterruptedException {
        final String prefix = report == Report.HEAVY_HISTORY ? "heavy " : "report ";
        reportsAsked.incrementAndGet();
        final Node.Reply reply = deliver(prefix + report.label, dueMillis, 200, call);
        if (reply != null && reply.rows() == 0) {
            faults.unexpected(prefix + report.label, "answered no rows");
        }
    }

    /** Delivers planned rows for the first time; returns whether they were acknowledged. */
    private boolean deliverRows(final String name, final long dueMillis, final Plan.Lane lane,
            final List<Plan.Row> rows) throws InterruptedException {
        if (deliver(name, dueMillis, ROWS_KEPT, () -> send(node, lane.table(), rows)) == null) {
            return false;
        }
        acknowledged.addAndGet(lane.table().ordinal(), rows.size());
        lastAcknowledgedMillis.accumulateAndGet(elapsedMillis(), Math::max);
        return true;
    }

    private void runLane(final Plan.Lane lane) throws InterruptedException {
        final boolean disconnects = lane.source().equals(GATEWAY_CUT_OFF);
        final long end = lane.batchesIn(timeline.runMillis());
        final long shortened = skipRow && lane.id() == 0 ? lane.batchesIn(timeline.killMillis()) - 1 : -1;
        for (long batch = 0; batch < end; batch++) {
            final long dueMillis = lane.dueMillis(batch);
            if (disconnects && timeline.disconnected(dueMillis)) {
                continue;
            }
            sleepUntil(dueMillis);
            final List<Plan.Row> rows = plan.rows(lane, batch);
            deliverRows("ack " + lane.table().sqlName, dueMillis, lane,
                    batch == shortened ? rows.subList(0, rows.size() - 1) : rows);
            openBatches.set(lane.id(), batch + 1);
        }
    }

    /** Sends what the gateway kept, oldest first, and every third request twice, as after a lost reply. */
    private void runLate(final Plan.Lane lane, final List<Long> kept) throws InterruptedException {
        final String name = "replay " + lane.table().sqlName;
        long dueMillis = timeline.reconnectMillis();
        for (int first = 0; first < kept.size(); first += REPLAY_BATCHES) {
            final List<Plan.Row> rows = new ArrayList<>();
            for (final long batch : kept.subList(first, Math.min(first + REPLAY_BATCHES, kept.size()))) {
                rows.addAll(plan.rows(lane, batch));
            }
            sleepUntil(dueMillis);
            if (deliverRows(name, dueMillis, lane, rows)) {
                late.addAndGet(rows.size());
            }
            dueMillis += REPLAY_EVERY_MILLIS;
            if (first / REPLAY_BATCHES % 3 == 0) {
                sleepUntil(dueMillis);
                if (deliver(name, dueMillis, ROWS_KEPT, () -> send(node, lane.table(), rows)) != null) {
                    sentTwice.addAndGet(rows.size());
                }
                dueMillis += REPLAY_EVERY_MILLIS;
            }
        }
        lateOpenMicros.set(Long.MAX_VALUE);
    }

    private void runRefused() throws InterruptedException {
        for (long dueMillis = REFUSED_EVERY_MILLIS / 2; dueMillis < timeline.runMillis();
                dueMillis += REFUSED_EVERY_MILLIS) {
            sleepUntil(dueMillis);
            // the schema of the column requires a reason to stop
            final String body = "{\"ts\":" + Plan.rowMicros(dueMillis) + ",\"host\":\"host-001\","
                    + "\"session\":\"refused\",\"turn_id\":\"refused\",\"model\":\"small\","
                    + "\"input_tokens\":1,\"output_tokens\":1,\"duration_ms\":1,\"detail\":{\"cached\":1}}\n";
            if (deliver("refusal schema", dueMillis, 400, () -> node.post(
                    "/ingest/turns?precision=u&create=false", body, Node.REQUEST_TIMEOUT)) != null) {
                refused.incrementAndGet();
            }
        }
    }

    private void runReport(final Report report, final long offsetMillis, final int everyMillis)
            throws InterruptedException {
        for (long dueMillis = offsetMillis; dueMillis < timeline.runMillis(); dueMillis += everyMillis) {
            sleepUntil(dueMillis);
            final String sql = report.sql(dueMillis);
            deliverReport(report, dueMillis, () -> node.query(sql));
        }
    }

    // both reports share one connection, opened again when it breaks
    private void runWire() throws InterruptedException {
        final Wire[] held = new Wire[1];
        try {
            for (long dueMillis = REPORT_EVERY_MILLIS / 4; dueMillis < timeline.runMillis();
                    dueMillis += REPORT_EVERY_MILLIS / 2) {
                sleepUntil(dueMillis);
                final Report report = dueMillis / (REPORT_EVERY_MILLIS / 2) % 2 == 0 ? Report.GATEWAY_LOAD
                        : Report.NEWEST_READING;
                final String sql = report.sql(dueMillis);
                deliverReport(report, dueMillis, () -> {
                    if (held[0] != null && node.provoked(held[0].openedNanos())) {
                        closeWire(held);
                    }
                    try {
                        if (held[0] == null) {
                            held[0] = node.wire();
                        }
                        final long rows = held[0].query(sql, _ -> { });
                        return new Node.Reply(200, "", "", rows);
                    } catch (final IOException e) {
                        closeWire(held);
                        throw e;
                    }
                });
            }
        } finally {
            closeWire(held);
        }
    }

    private void sleepUntil(final long millis) throws InterruptedException {
        final long nanos = startNanos + millis * 1_000_000 - System.nanoTime();
        if (nanos > 0) {
            Thread.sleep(Duration.ofNanos(nanos));
        }
    }

    private void start(final String name, final Client client) {
        threads.add(Thread.ofVirtual().name("soak-" + name).start(() -> {
            try {
                client.run();
            } catch (final InterruptedException _) {
                if (!stopped.get()) {
                    faults.unexpected(name, "interrupted");
                }
            } catch (final Throwable e) {
                faults.unexpected(name, "ended early: " + e);
            }
        }));
    }

    /** The dashboard's reports; the ones marked {@code wire} go over the PostgreSQL wire, the rest over HTTP. */
    enum Report {
        LAST_HOUR("last_hour", false, 1, "SELECT ts, tool, count() AS calls, avg(duration_ms) AS avg_ms "
                + "FROM tool_calls WHERE ts >= '%s' SAMPLE BY 5m"),
        DAILY_TOKENS("daily_tokens", false, 72, "SELECT ts, model, sum(input_tokens) AS input, "
                + "sum(output_tokens) AS output FROM turns WHERE ts >= '%s' SAMPLE BY 1d"),
        NEWEST_CALL("newest_call", false, 1, "SELECT host, ts, tool, outcome FROM tool_calls WHERE ts >= '%s' "
                + "LATEST ON ts PARTITION BY host"),
        TOOL_PERCENTILES("tool_percentiles", false, 6, "SELECT tool, count() AS calls, "
                + "approx_percentile(duration_ms, 0.5) AS p50, approx_percentile(duration_ms, 0.99) AS p99 "
                + "FROM tool_calls WHERE ts >= '%s' GROUP BY tool ORDER BY tool"),
        FAILED_EXITS("failed_exits", false, 24, "SELECT tool, input ->> 'exit' AS exit_code, count() AS calls "
                + "FROM tool_calls WHERE ts >= '%s' AND outcome = 'error' GROUP BY tool, exit_code "
                + "ORDER BY calls DESC LIMIT 10"),
        FAILED_WITH_LOAD("failed_with_load", false, 6, "SELECT c.tool, count() AS calls, avg(r.load) AS avg_load "
                + "FROM tool_calls c ASOF JOIN readings r ON host TOLERANCE 10m "
                + "WHERE c.ts >= '%s' AND c.outcome = 'error' GROUP BY c.tool ORDER BY c.tool"),
        GATEWAY_LOAD("gateway_load", true, 1, "SELECT ts, gateway, avg(load) AS avg_load, max(celsius) AS hottest "
                + "FROM readings WHERE ts >= '%s' SAMPLE BY 5m"),
        NEWEST_READING("newest_reading", true, 72, "SELECT gateway, host, ts, load, celsius FROM readings "
                + "WHERE ts >= '%s' LATEST ON ts PARTITION BY gateway, host"),
        HEAVY_HISTORY("heavy_history", false, 72, "SELECT host, count() AS readings, avg(load) AS avg_load, "
                + "approx_percentile(load, 0.99) AS p99_load, max(celsius) AS hottest "
                + "FROM readings WHERE ts >= '%s' GROUP BY host ORDER BY p99_load DESC");

        final String label;
        final boolean wire;
        private final int hours;
        private final String template;

        Report(final String label, final boolean wire, final int hours, final String template) {
            this.label = label;
            this.wire = wire;
            this.hours = hours;
            this.template = template;
        }

        /** The report as the dashboard asks for it {@code millis} into the run. */
        String sql(final long millis) {
            final Instant now = Instant.EPOCH.plus(Plan.rowMicros(millis), ChronoUnit.MICROS);
            return template.formatted(now.minusSeconds(hours * HOUR_SECONDS).truncatedTo(ChronoUnit.SECONDS));
        }
    }

    /** One attempt at a request. */
    private interface Call {
        Node.Reply run() throws IOException, InterruptedException;
    }

    /** What one client does for the whole run. */
    private interface Client {
        void run() throws InterruptedException;
    }
}

import com.sun.management.OperatingSystemMXBean;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * Runs a soak against the server that {@code soak.sh} started, checks what the server holds at the end, and reports.
 * The report goes to the error stream and to {@code result.json}; the standard output carries the requests to the
 * script. The exit code is 0 when every check passed, 1 when one failed, and 3 when none failed but the machine was
 * too slow for the run to prove one.
 */
public final class Soak {

    /** A hundred times what the backup of this mix takes on an idle laptop. */
    private static final Duration BACKUP_TIMEOUT = Duration.ofSeconds(300);
    /** How much of the heap a collection may leave in use; this mix leaves 30% of 1 GiB, so over half is growth. */
    private static final double HEAP_SHARE = 0.5;
    private static final double MIB = 1_048_576.0;
    private static final int READ_BACK_HOURS = 6;
    /** How long the last commits and the last expired partition may take to show, on a machine shared with others. */
    private static final Duration SETTLE = Duration.ofSeconds(60);

    private final Checks checks = new Checks();
    private final Faults faults = new Faults();
    private final Map<String, Object> result = new LinkedHashMap<>();
    private final Settings settings;
    private final Timeline timeline;
    /** What the backup must hold; {@code null} until there is one. */
    private BackupBounds bounds;
    /** When the server was killed, in milliseconds of the run; the largest long until it is. */
    private long killedMillis = Long.MAX_VALUE;

    private Soak(final Settings settings) {
        this.settings = settings;
        timeline = new Timeline(settings.runMillis);
    }

    /** Runs the soak that the {@code name=value} arguments of {@code soak.sh} describe. */
    public static void main(final String[] args) throws IOException {
        final Soak soak = new Soak(Settings.parse(args));
        System.exit(soak.run());
    }

    /** Removes every row, to prove that the check of the backup finds it. */
    private static void empty(final Node node) throws IOException, InterruptedException {
        for (final Plan.Table table : Plan.Table.values()) {
            final Node.Reply reply = node.execute("TRUNCATE TABLE " + table.sqlName, Node.REQUEST_TIMEOUT);
            if (reply.status() != 200) {
                throw new IOException("table not emptied [table=" + table.sqlName + ", " + reply.describe() + ']');
            }
        }
    }

    /** Whether {@code table} holds {@code planned} rows; not yet, while the server still applies its last commits. */
    private static boolean holds(final Wire wire, final Plan.Table table, final long planned) throws IOException {
        try {
            return longOf(wire, "SELECT count() FROM " + table.sqlName) == planned;
        } catch (final Wire.Refused e) {
            if (e.sqlState.equals(Wire.NOT_APPLIED)) {
                return false;
            }
            throw e;
        }
    }

    private static String json(final Object value) {
        return switch (value) {
            case final Map<?, ?> map -> {
                final List<String> members = new ArrayList<>();
                map.forEach((name, member) -> members.add(json(name.toString()) + ": " + json(member)));
                yield "{" + String.join(", ", members) + "}";
            }
            case final List<?> list -> "[" + String.join(", ", list.stream().map(Soak::json).toList()) + "]";
            case final Double number -> String.format(Locale.ROOT, "%.3f", number);
            case final Number number -> number.toString();
            case final Boolean truth -> truth.toString();
            default -> quote(value.toString());
        };
    }

    private static double load() {
        return ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage();
    }

    private static long longOf(final Wire wire, final String sql) throws IOException {
        final long[] value = new long[1];
        wire.query(sql, row -> value[0] = row[0] == null ? Long.MIN_VALUE : Long.parseLong(row[0]));
        return value[0];
    }

    private static Map<String, Object> part(final Timings.Part part) {
        final Map<String, Object> one = new LinkedHashMap<>();
        one.put("count", part.count());
        one.put("p50_ms", part.p50Millis());
        one.put("p99_ms", part.p99Millis());
        one.put("max_ms", part.maxMillis());
        return one;
    }

    private static String quote(final String text) {
        final StringBuilder quoted = new StringBuilder("\"");
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            if (c == '"' || c == '\\') {
                quoted.append('\\').append(c);
            } else if (c < ' ') {
                quoted.append(' ');
            } else {
                quoted.append(c);
            }
        }
        return quoted.append('"').toString();
    }

    /** Passes the values of every row of {@code table}, the time as microseconds, in chunks that fit a result. */
    private static void readBack(final Wire wire, final Plan.Table table, final Consumer<String[]> rows)
            throws IOException {
        final StringBuilder names = new StringBuilder("ts::LONG");
        for (final Plan.Column column : table.columns.subList(1, table.columns.size())) {
            names.append(", ").append(column.name());
        }
        final long oldestMicros = longOf(wire, "SELECT min(ts)::LONG FROM " + table.sqlName);
        final long newestMicros = longOf(wire, "SELECT max(ts)::LONG FROM " + table.sqlName);
        for (long fromMicros = oldestMicros; fromMicros != Long.MIN_VALUE && fromMicros <= newestMicros;
                fromMicros += READ_BACK_HOURS * Plan.HOUR_MICROS) {
            wire.query("SELECT " + names + " FROM " + table.sqlName + " WHERE ts >= " + fromMicros
                    + "::TIMESTAMP AND ts < " + (fromMicros + READ_BACK_HOURS * Plan.HOUR_MICROS)
                    + "::TIMESTAMP", rows);
        }
    }

    /** Runs a step; one that throws is a failed check of that name, and the run still reports. */
    private boolean attempt(final String name, final Step step) {
        try {
            step.run();
            return true;
        } catch (final Throwable e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            e.printStackTrace();
            checks.add(name, false, "ended early: " + e);
            return false;
        }
    }

    /** Has the server write a backup, and notes which rows it must hold. */
    private void backUp(final Node node, final Load load) throws IOException, InterruptedException {
        final Map<Plan.Table, Long> cutoffsMicros = new EnumMap<>(Plan.Table.class);
        for (final Plan.Table table : Plan.Table.values()) {
            cutoffsMicros.put(table, load.oldestOpenMicros(table));
        }
        final Node.Reply backup = node.execute("BACKUP TO '" + settings.backup + "'", BACKUP_TIMEOUT);
        if (backup.status() != 200) {
            throw new IOException("no backup [" + backup.describe() + ']');
        }
        bounds = new BackupBounds(cutoffsMicros, Plan.rowMicros(load.elapsedMillis()));
        result.put("backup_mib", Watch.bytesUnder(settings.backup) / MIB);
    }

    /**
     * Compares the restored backup with the plan. Rows older than the table's cutoff were acknowledged before the
     * backup began, so each must be there; a younger one may be there, once, if the plan has it. What the time to live
     * may have removed follows from the clock at the backup's end, never from the rows found: those are in question.
     */
    private void checkBackup(final Node node, final Plan plan) throws IOException {
        final long firstKeptMicros = Plan.firstKeptMicros(bounds.newestMicros);
        final List<String> problems = new ArrayList<>();
        long held = 0;
        try (final Wire wire = node.wire()) {
            for (final Plan.Table table : Plan.Table.values()) {
                final long cutoffMicros = bounds.cutoffsMicros.get(table);
                final Map<String, Tally> expected = new TreeMap<>();
                final Set<Long> younger = new HashSet<>();
                final long endMicros = Math.max(cutoffMicros, bounds.newestMicros + 1);
                plan.forEachRow(table, settings.runMillis, firstKeptMicros, endMicros, row -> {
                    if (row.micros() < cutoffMicros) {
                        Tally.add(expected, table, row.values());
                    } else {
                        younger.add(Tally.hash(table.columns, row.values()));
                    }
                });
                final Map<String, Tally> actual = new TreeMap<>();
                final long[] strangers = new long[1];
                readBack(wire, table, values -> {
                    final long micros = Long.parseLong(values[0]);
                    if (micros < cutoffMicros && micros >= firstKeptMicros) {
                        Tally.add(actual, table, values);
                    } else if (micros >= cutoffMicros && !younger.remove(Tally.hash(table.columns, values))) {
                        strangers[0]++;
                    }
                });
                held += Tally.total(actual).rows();
                final String difference = Tally.difference(expected, actual);
                if (!difference.isEmpty()) {
                    problems.add(table.sqlName + ": " + difference);
                }
                if (strangers[0] > 0) {
                    problems.add(table.sqlName + ": " + strangers[0] + " rows nobody sent, or held twice");
                }
            }
        }
        checks.add("backup", problems.isEmpty(), problems.isEmpty()
                ? held + " rows acknowledged before the backup are in it, once" : String.join("; ", problems));
    }

    private void checkDrift(final String what, final Map<String, Timings.Summary> summaries,
            final Set<String> prefixes) {
        if (killedMillis == Long.MAX_VALUE) {
            checks.addNotProven("drift of " + what, "the run ended before the kill");
            return;
        }
        if (killedMillis > timeline.lastQuarterMillis()) {
            checks.addNotProven("drift of " + what, String.format(Locale.ROOT,
                    "the backup was not over when the last quarter began, %.0f s into a run of %d s; "
                            + "use a longer run", timeline.lastQuarterMillis() / 1e3, settings.runMillis / 1_000));
            return;
        }
        checks.addDrift(what, summaries, prefixes, settings.driftFloorMillis);
    }

    private void checkErrors() throws IOException {
        for (final Path log : Watch.serverLogs(settings.work)) {
            for (final String error : Watch.loggedErrors(log)) {
                faults.unexpected(log.getFileName().toString(), error);
            }
        }
        final List<String> kept = faults.kept();
        checks.add("errors", kept.isEmpty(), kept.isEmpty() ? "none but the " + faults.cutRequests()
                + " requests the kill cut short" : faults.unexpectedCount() + " unexpected, first " + kept);
    }

    /** Has the backup restored and served, and compares it. A refusal is this check's, and so is what its log says. */
    private void checkRestored(final Node node, final Plan plan) throws IOException, InterruptedException {
        final boolean restored = node.restore();
        final List<String> logged = Watch.loggedErrors(settings.work.resolve("restore.log"));
        if (!restored) {
            checks.add("backup", false, "it was not restored; see restore.log"
                    + (logged.isEmpty() ? "" : ": " + logged.getFirst()));
            return;
        }
        for (final String error : logged) {
            faults.unexpected("restore.log", error);
        }
        if ("restore".equals(settings.spoil)) {
            empty(node);
        }
        checkBackup(node, plan);
    }

    /** Compares every row the server holds with every row the plan says it was sent and its time to live keeps. */
    private void checkRows(final Node node, final Plan plan) throws IOException, InterruptedException {
        final List<String> problems = new ArrayList<>();
        final List<String> overdue = new ArrayList<>();
        final Map<String, Object> tables = new LinkedHashMap<>();
        result.put("sources", tables);
        long rows = 0;
        try (final Wire wire = node.wire()) {
            for (final Plan.Table table : Plan.Table.values()) {
                final long firstKeptMicros = Plan.firstKeptMicros(plan.newestMicros(table, settings.runMillis));
                final Map<String, Tally> expected = new TreeMap<>();
                plan.forEachRow(table, settings.runMillis, firstKeptMicros, Long.MAX_VALUE,
                        row -> Tally.add(expected, table, row.values()));
                final long planned = Tally.total(expected).rows();
                final long deadlineNanos = System.nanoTime() + SETTLE.toNanos();
                while (!holds(wire, table, planned) && System.nanoTime() - deadlineNanos < 0) {
                    Thread.sleep(500);
                }
                final Map<String, Tally> actual = new TreeMap<>();
                final long[] expired = new long[1];
                readBack(wire, table, values -> {
                    if (Long.parseLong(values[0]) < firstKeptMicros) {
                        expired[0]++;
                    } else {
                        Tally.add(actual, table, values);
                    }
                });
                final String difference = Tally.difference(expected, actual);
                if (!difference.isEmpty()) {
                    problems.add(table.sqlName + ": " + difference);
                }
                if (expired[0] > 0) {
                    overdue.add(table.sqlName + " holds " + expired[0] + " rows past their time to live");
                }
                final Map<String, Object> sources = new LinkedHashMap<>();
                actual.forEach((source, tally) -> {
                    final Map<String, Object> one = new LinkedHashMap<>();
                    one.put("rows", tally.rows());
                    one.put("checksum", tally.checksum());
                    sources.put(source, one);
                });
                tables.put(table.sqlName, sources);
                rows += Tally.total(actual).rows();
            }
        }
        result.put("rows_held", rows);
        checks.add("rows", problems.isEmpty(), problems.isEmpty()
                ? rows + " rows held, each acknowledged one once" : String.join("; ", problems));
        checks.add("retention", overdue.isEmpty(), overdue.isEmpty()
                ? "nothing older than " + Plan.TTL_HOURS + " hours is left" : String.join("; ", overdue));
    }

    private void checkUse(final Watch watch) throws IOException {
        final long heapMib = Watch.peakHeapMib(settings.work);
        final long heapBudgetMib = (long) (settings.heapMib * HEAP_SHARE);
        checks.add("heap", heapMib > 0 && heapMib <= heapBudgetMib,
                heapMib + " MiB in use after a collection at most, budget " + heapBudgetMib + " MiB");
        final long residentMib = watch.peakResidentKib() / 1_024;
        checks.add("resident memory", residentMib > 0 && residentMib <= settings.residentMib,
                residentMib + " MiB at most, budget " + settings.residentMib + " MiB");
        final double dataMib = watch.peakDataBytes() / MIB;
        checks.add("data folder", dataMib > 0 && dataMib <= settings.storageMib,
                String.format(Locale.ROOT, "%.0f MiB at most, budget %d MiB", dataMib, settings.storageMib));
        result.put("peak_heap_after_collection_mib", heapMib);
        result.put("peak_resident_mib", residentMib);
        result.put("peak_data_mib", dataMib);
        result.put("peak_temporary_mib", watch.peakTemporaryBytes() / MIB);
        result.put("peak_wal_lag_seconds", watch.peakWalLagSeconds());
        if (watch.peakSuspended() > 0) {
            faults.unexpected("watch", "a table was suspended");
        }
    }

    /** Kills the server and has it started again, once the backup is over. */
    private void crash(final Node node, final Load load, final double backupSeconds)
            throws IOException, InterruptedException {
        final boolean met = load.elapsedMillis() < settings.runMillis;
        killedMillis = load.elapsedMillis();
        final Node.Outage outage = node.killAndRestart();
        result.put("recovery_seconds", outage.recoveryMillis() / 1_000);
        result.put("down_seconds", outage.downMillis() / 1_000);
        if (met) {
            checks.add("kill", true, String.format(Locale.ROOT, "%d requests cut short, ready %.1f s after the start",
                    faults.cutRequests(), outage.recoveryMillis() / 1_000));
        } else {
            checks.addNotProven("kill", String.format(Locale.ROOT,
                    "the backup took %.0f s of a run of %d s; use a longer run", backupSeconds,
                    settings.runMillis / 1_000));
        }
    }

    private void noteLoad(final Load load) {
        final Map<String, Object> rates = new LinkedHashMap<>();
        final double seconds = Math.max(1, load.lastAcknowledgedMillis()) / 1_000.0;
        for (final Plan.Table table : Plan.Table.values()) {
            rates.put(table.sqlName, load.acknowledged(table) / seconds);
        }
        result.put("rows_per_second", rates);
        result.put("late_rows", load.late());
        result.put("rows_sent_twice", load.sentTwice());
        result.put("refusals_provoked", load.refused());
        result.put("requests_cut_by_the_kill", faults.cutRequests());
        result.put("attempts_cut_by_the_kill", faults.cutAttempts());
        result.put("reports_asked", load.reportsAsked());
        result.put("reads_refused_not_applied", faults.readsNotApplied());
        checks.addReadsRefused(faults.readsNotApplied(), load.reportsAsked(),
                killedMillis != Long.MAX_VALUE && killedMillis > timeline.lastQuarterMillis());
    }

    private void noteMachine() {
        final Map<String, Object> machine = new LinkedHashMap<>();
        machine.put("system", System.getProperty("os.name") + ' ' + System.getProperty("os.version") + ' '
                + System.getProperty("os.arch"));
        machine.put("processors", Runtime.getRuntime().availableProcessors());
        if (ManagementFactory.getOperatingSystemMXBean()
                instanceof final OperatingSystemMXBean system) {
            machine.put("memory_mib", system.getTotalMemorySize() >> 20);
        }
        machine.put("java", System.getProperty("java.vm.version"));
        result.put("machine", machine);
    }

    private void noteTimings(final Map<String, Timings.Summary> summaries) {
        final Map<String, Object> all = new LinkedHashMap<>();
        summaries.forEach((name, summary) -> {
            final Map<String, Object> one = part(summary.run());
            one.put("second_quarter", part(summary.secondQuarter()));
            one.put("last_quarter", part(summary.lastQuarter()));
            all.put(name, one);
        });
        result.put("latency", all);
    }

    private void printReport(final Map<String, Timings.Summary> summaries) {
        final StringBuilder out = new StringBuilder(String.format(Locale.ROOT, "%n%-26s %8s %9s %9s %9s %9s %9s%n",
                "request", "count", "p50 ms", "p99 ms", "max ms", "p50 2nd q", "p50 4th q"));
        summaries.forEach((name, s) -> out.append(String.format(Locale.ROOT,
                "%-26s %8d %9.1f %9.1f %9.1f %9.1f %9.1f%n", name, s.run().count(), s.run().p50Millis(),
                s.run().p99Millis(), s.run().maxMillis(), s.secondQuarter().p50Millis(),
                s.lastQuarter().p50Millis())));
        out.append(System.lineSeparator());
        result.forEach((name, value) -> {
            if (!name.equals("latency") && !name.equals("sources") && !name.equals("checks")) {
                out.append(String.format(Locale.ROOT, "%-32s %s%n", name, json(value)));
            }
        });
        out.append(System.lineSeparator());
        out.append(checks.table());
        System.err.print(out);
    }

    /** Runs every step, whatever became of the ones before it, and reports; returns the exit code. */
    private int run() throws IOException {
        final Plan plan = new Plan(settings.seed);
        final Timings timings = new Timings(timeline);
        result.put("jar", settings.jar);
        result.put("seed", settings.seed);
        result.put("run_seconds", settings.runMillis / 1_000);
        result.put("heap_mib", settings.heapMib);
        noteMachine();
        final BufferedReader answers = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        attempt("server", () -> {
            try (final Node node = new Node(answers, settings.secret)) {
                if (attempt("history", () -> sendHistory(node, plan))) {
                    attempt("load", () -> runTimeline(node, plan, timings));
                    attempt("rows", () -> checkRows(node, plan));
                    if (bounds != null) {
                        attempt("backup", () -> checkRestored(node, plan));
                    }
                }
            }
        });
        final Map<String, Timings.Summary> summaries = timings.summaries();
        checkDrift("writes", summaries, Set.of("ack"));
        checkDrift("reports", summaries, Set.of("report", "heavy"));
        attempt("errors", this::checkErrors);
        noteTimings(summaries);
        result.put("checks", checks.values());
        // printed first: a full disk may be why a check failed, and would take the file
        printReport(summaries);
        Files.writeString(settings.work.resolve("result.json"), json(result) + System.lineSeparator());
        return checks.exitCode();
    }

    /** Runs the clients, and the backup and the kill between them. */
    private void runTimeline(final Node node, final Plan plan, final Timings timings)
            throws IOException, InterruptedException {
        final List<Double> loads = new ArrayList<>(List.of(load()));
        result.put("load_average_start_middle_end", loads);
        final Watch watch = new Watch(node, settings.data, faults);
        try (watch; final Load load = new Load(node, plan, timeline, timings, faults,
                "row".equals(settings.spoil))) {
            watch.start();
            load.await(timeline.backupMillis());
            loads.add(load());
            final long beganNanos = System.nanoTime();
            attempt("backup", () -> backUp(node, load));
            final double backupSeconds = (System.nanoTime() - beganNanos) / 1e9;
            result.put("backup_seconds", backupSeconds);
            load.await(timeline.killMillis());
            if (attempt("kill", () -> crash(node, load, backupSeconds))) {
                load.await();
            }
            loads.add(load());
            noteLoad(load);
        }
        checkUse(watch);
    }

    private void sendHistory(final Node node, final Plan plan) throws IOException, InterruptedException {
        for (final Plan.Table table : Plan.Table.values()) {
            final Node.Reply reply = node.execute(table.ddl(), Node.REQUEST_TIMEOUT);
            if (reply.status() != 200) {
                throw new IOException("table not made [table=" + table.sqlName + ", " + reply.describe() + ']');
            }
        }
        result.put("history_rows", Load.sendHistory(node, plan));
        System.err.println("The history is in. The run takes " + settings.runMillis / 1_000 + " s.");
    }

    /** Rows older than a table's cutoff must be in the backup; none can be younger than {@code newestMicros}. */
    private record BackupBounds(Map<Plan.Table, Long> cutoffsMicros, long newestMicros) {
    }

    private record Settings(Path work, Path data, Path backup, Path secret, String jar, long runMillis, long seed,
            long heapMib, long storageMib, long residentMib, double driftFloorMillis, String spoil) {

        private static Settings parse(final String[] args) {
            final Map<String, String> values = new LinkedHashMap<>();
            for (final String arg : args) {
                final int equals = arg.indexOf('=');
                if (equals < 0) {
                    throw new IllegalArgumentException("argument has no value [argument=" + arg + ']');
                }
                values.put(arg.substring(0, equals), arg.substring(equals + 1));
            }
            return new Settings(Path.of(values.get("work")), Path.of(values.get("data")),
                    Path.of(values.get("backup")), Path.of(values.get("secret")), values.get("jar"),
                    Long.parseLong(values.get("seconds")) * 1_000,
                    Long.parseLong(values.get("seed")), Long.parseLong(values.get("heap-mib")),
                    Long.parseLong(values.get("storage-mib")), Long.parseLong(values.get("resident-mib")),
                    Double.parseDouble(values.get("drift-floor-ms")), values.get("break"));
        }
    }

    /** One step of a run. */
    private interface Step {
        void run() throws IOException, InterruptedException;
    }
}

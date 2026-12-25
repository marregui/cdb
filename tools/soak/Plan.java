import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.function.Consumer;

/**
 * What a soak sends, as a pure function of its seed: the same seed gives the same rows, so the rows a server must hold
 * at the end are computed again rather than remembered. The time in the rows starts at a fixed instant and runs
 * {@value #SPEED} times as fast as the clock, so a run of minutes sees hours of partitions come and expire.
 */
final class Plan {

    static final int HISTORY_HOURS = 50;
    static final long HOUR_MICROS = ChronoUnit.HOURS.getDuration().toMillis() * 1_000L;
    static final int SPEED = 60;
    /** The instant in the rows when the run starts; the history lies before it. */
    static final long START_MICROS = ChronoUnit.MICROS.between(Instant.EPOCH, Instant.parse("2026-03-04T00:00:00Z"));
    /** Two days: the history is longer, so partitions expire from the first minute on. */
    static final int TTL_HOURS = 48;

    private static final String[] AGENT_TYPES = {"builder", "reviewer", "searcher"};
    private static final int GATEWAYS = 4;
    private static final long GOLDEN_GAMMA = 0x9E3779B97F4A7C15L;
    private static final int HARNESSES = 8;
    private static final int HOSTS_PER_GATEWAY = 25;
    private static final String[] MODELS = {"large", "medium", "small"};
    private static final long MICROS_PER_MILLI = 1_000L;
    private static final String[] TOOLS = {"build", "edit", "fetch", "read", "search", "test"};

    private final List<Lane> lanes = new ArrayList<>();
    private final long seed;

    Plan(final long seed) {
        this.seed = seed;
        for (int host = 1; host <= HARNESSES; host++) {
            addLane(Table.TOOL_CALLS, hostName(host), 500, 8);
            addLane(Table.TURNS, hostName(host), 1_000, 4);
            addLane(Table.AGENT_RUNS, hostName(host), 5_000, 2);
        }
        for (int gateway = 1; gateway <= GATEWAYS; gateway++) {
            addLane(Table.READINGS, "gateway-" + gateway, 1_000, 4 * HOSTS_PER_GATEWAY);
        }
    }

    /** The oldest instant that a table's time to live keeps, once {@code newestMicros} is its newest row. */
    static long firstKeptMicros(final long newestMicros) {
        final long oldest = newestMicros - TTL_HOURS * HOUR_MICROS;
        return oldest - Math.floorMod(oldest, HOUR_MICROS);
    }

    /** The instant in the rows, in microseconds, {@code millis} after the run's start. */
    static long rowMicros(final long millis) {
        return START_MICROS + millis * MICROS_PER_MILLI * SPEED;
    }

    /**
     * Passes every row of {@code table} that the run and its history hold in {@code [fromMicros, toMicros)}, with its
     * source: the lane's name.
     */
    void forEachRow(final Table table, final long runMillis, final long fromMicros, final long toMicros,
            final Consumer<Row> consumer) {
        for (final Lane lane : lanes) {
            if (lane.table != table) {
                continue;
            }
            for (long batch = lane.firstBatch(), end = lane.batchesIn(runMillis); batch < end; batch++) {
                if (rowMicros(lane.dueMillis(batch)) < fromMicros || lane.firstMicros(batch) >= toMicros) {
                    continue;
                }
                for (final Row row : rows(lane, batch)) {
                    if (row.micros >= fromMicros && row.micros < toMicros) {
                        consumer.accept(row);
                    }
                }
            }
        }
    }

    List<Lane> lanes() {
        return List.copyOf(lanes);
    }

    /** The newest row of {@code table} once the run has ended, in microseconds. */
    long newestMicros(final Table table, final long runMillis) {
        long newest = Long.MIN_VALUE;
        for (final Lane lane : lanes) {
            if (lane.table == table) {
                newest = Math.max(newest, rowMicros(lane.dueMillis(lane.batchesIn(runMillis) - 1)));
            }
        }
        return newest;
    }

    /** The rows of one batch, oldest first; batches below 0 are the history. */
    List<Row> rows(final Lane lane, final long batch) {
        final SplittableRandom random = new SplittableRandom(
                seed * GOLDEN_GAMMA ^ (long) lane.id << 40 ^ batch - lane.firstBatch());
        final List<Row> rows = new ArrayList<>(lane.rowsPerBatch);
        final long newest = rowMicros(lane.dueMillis(batch));
        for (int i = 0; i < lane.rowsPerBatch; i++) {
            final long micros = newest - (lane.rowsPerBatch - 1 - i) * lane.stepMicros();
            final String id = lane.id + "-" + (batch - lane.firstBatch()) + "-" + i;
            rows.add(new Row(lane.source, micros, switch (lane.table) {
                case TOOL_CALLS -> toolCall(random, lane, micros, id);
                case TURNS -> turn(random, lane, micros, id);
                case AGENT_RUNS -> agentRun(random, lane, micros, id);
                case READINGS -> reading(random, lane, micros, i);
            }));
        }
        return rows;
    }

    private static String[] agentRun(final SplittableRandom random, final Lane lane, final long micros,
            final String id) {
        final boolean done = random.nextInt(100) < 92;
        return new String[] {Long.toString(micros), lane.source, session(lane, micros), "a" + id,
            pick(random, AGENT_TYPES), done ? "done" : "stopped", Long.toString(spread(random, 240_000)),
            Long.toString(spread(random, 60_000)),
            "{\"files\":" + random.nextInt(12) + ",\"findings\":[" + (done ? "\"checked\"" : "") + "]}"};
    }

    private static String hostName(final int host) {
        return "host-%03d".formatted(host);
    }

    private static String pick(final SplittableRandom random, final String[] values) {
        return values[random.nextInt(values.length)];
    }

    private static String[] reading(final SplittableRandom random, final Lane lane, final long micros,
            final int index) {
        final int gateway = lane.source.charAt(lane.source.length() - 1) - '1';
        final double load = random.nextInt(10_000) / 100.0;
        return new String[] {Long.toString(micros), lane.source,
            hostName(gateway * HOSTS_PER_GATEWAY + index % HOSTS_PER_GATEWAY + 1), Double.toString(load),
            Double.toString((3_500 + random.nextInt(4_500)) / 100.0)};
    }

    private static String session(final Lane lane, final long micros) {
        return "s" + lane.source.substring(lane.source.length() - 2) + "-"
                + (Math.floorDiv(micros - START_MICROS, HOUR_MICROS) + HISTORY_HOURS + 1);
    }

    // a long-tailed positive number around the median; StrictMath gives the same digits on every machine
    private static long spread(final SplittableRandom random, final long median) {
        return Math.max(1L, (long) (median * StrictMath.exp(random.nextGaussian())));
    }

    private static String[] toolCall(final SplittableRandom random, final Lane lane, final long micros,
            final String id) {
        final int dice = random.nextInt(100);
        final String outcome = dice < 94 ? "ok" : dice < 98 ? "error" : "denied";
        final String tool = pick(random, TOOLS);
        return new String[] {Long.toString(micros), lane.source, session(lane, micros), "c" + id, tool, outcome,
            Long.toString(spread(random, 350)),
            "{\"target\": \"module-" + random.nextInt(40) + "/file-" + random.nextInt(400) + "\", \"bytes\": "
                    + spread(random, 2_000) + ", \"exit\": " + ("ok".equals(outcome) ? 0 : 1 + random.nextInt(3))
                    + ", \"flags\": [\"" + tool + "\", \"quiet\"]}"};
    }

    private static String[] turn(final SplittableRandom random, final Lane lane, final long micros, final String id) {
        final long input = spread(random, 30_000);
        return new String[] {Long.toString(micros), lane.source, session(lane, micros), "t" + id,
            pick(random, MODELS), Long.toString(input), Long.toString(spread(random, 600)),
            Long.toString(spread(random, 9_000)),
            "{\"stop\":\"" + (random.nextInt(10) == 0 ? "limit" : "end") + "\",\"cached\":"
                    + input * random.nextInt(100) / 100 + "}"};
    }

    private void addLane(final Table table, final String source, final int intervalMillis, final int rowsPerBatch) {
        // the lanes' batches are spread over the interval, as clients that know nothing of each other send
        final int id = lanes.size();
        lanes.add(new Lane(id, table, source, intervalMillis, (id * 37L) % intervalMillis, rowsPerBatch));
    }

    /** How a column travels in a request and is read back. */
    enum Kind { DOUBLE, JSON, LONG, SYMBOL, TIME, VARCHAR }

    /** The tables, with the statement that makes each and its columns in the order of a row's values. */
    enum Table {
        AGENT_RUNS("agent_runs", "host", "run_id", List.of(new Column("ts", Kind.TIME),
                new Column("host", Kind.SYMBOL), new Column("session", Kind.VARCHAR),
                new Column("run_id", Kind.VARCHAR), new Column("type", Kind.SYMBOL),
                new Column("outcome", Kind.SYMBOL), new Column("duration_ms", Kind.LONG),
                new Column("tokens", Kind.LONG), new Column("result", Kind.JSON)),
                "{\"type\":\"object\",\"required\":[\"files\"],"
                        + "\"properties\":{\"files\":{\"type\":\"integer\",\"minimum\":0},"
                        + "\"findings\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}}}}"),
        READINGS("readings", "gateway", "gateway, host", List.of(new Column("ts", Kind.TIME),
                new Column("gateway", Kind.SYMBOL), new Column("host", Kind.SYMBOL),
                new Column("load", Kind.DOUBLE), new Column("celsius", Kind.DOUBLE)), ""),
        TOOL_CALLS("tool_calls", "host", "call_id", List.of(new Column("ts", Kind.TIME),
                new Column("host", Kind.SYMBOL), new Column("session", Kind.VARCHAR),
                new Column("call_id", Kind.VARCHAR), new Column("tool", Kind.SYMBOL),
                new Column("outcome", Kind.SYMBOL), new Column("duration_ms", Kind.LONG),
                new Column("input", Kind.JSON)),
                "{\"type\":\"object\",\"required\":[\"target\",\"exit\"],"
                        + "\"properties\":{\"target\":{\"type\":\"string\"},\"bytes\":{\"type\":\"integer\"},"
                        + "\"exit\":{\"type\":\"integer\"},"
                        + "\"flags\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}}}}"),
        TURNS("turns", "host", "turn_id", List.of(new Column("ts", Kind.TIME),
                new Column("host", Kind.SYMBOL), new Column("session", Kind.VARCHAR),
                new Column("turn_id", Kind.VARCHAR), new Column("model", Kind.SYMBOL),
                new Column("input_tokens", Kind.LONG), new Column("output_tokens", Kind.LONG),
                new Column("duration_ms", Kind.LONG), new Column("detail", Kind.JSON)),
                "{\"type\":\"object\",\"required\":[\"stop\"],"
                        + "\"properties\":{\"stop\":{\"type\":\"string\"},\"cached\":{\"type\":\"integer\"}}}");

        final List<Column> columns;
        final String sourceColumn;
        final String sqlName;
        private final String keys;
        private final String schema;

        Table(final String sqlName, final String sourceColumn, final String keys, final List<Column> columns,
                final String schema) {
            this.sqlName = sqlName;
            this.sourceColumn = sourceColumn;
            this.keys = keys;
            this.columns = columns;
            this.schema = schema;
        }

        String ddl() {
            final StringBuilder sql = new StringBuilder("CREATE TABLE ").append(sqlName).append(" (");
            for (final Column column : columns) {
                sql.append(column == columns.getFirst() ? "" : ", ").append(column.name).append(' ')
                        .append(column.kind == Kind.TIME ? "TIMESTAMP" : column.kind.name());
                if (column.kind == Kind.JSON) {
                    sql.append(" SCHEMA (").append(schema).append(')');
                }
            }
            return sql.append(") TIMESTAMP(ts) PARTITION BY HOUR TTL ").append(TTL_HOURS)
                    .append(" HOURS DEDUP UPSERT KEYS(ts, ").append(keys).append(')').toString();
        }

        /** Line protocol for {@code /write}, times in microseconds. */
        String lines(final List<Row> rows) {
            final StringBuilder body = new StringBuilder();
            for (final Row row : rows) {
                body.append(sqlName);
                for (int c = 1; c < columns.size(); c++) {
                    if (columns.get(c).kind == Kind.SYMBOL) {
                        body.append(',').append(columns.get(c).name).append('=').append(row.values[c]);
                    }
                }
                char separator = ' ';
                for (int c = 1; c < columns.size(); c++) {
                    final Column column = columns.get(c);
                    if (column.kind == Kind.SYMBOL) {
                        continue;
                    }
                    body.append(separator).append(column.name).append('=');
                    separator = ',';
                    switch (column.kind) {
                        case LONG -> body.append(row.values[c]).append('i');
                        case DOUBLE -> body.append(row.values[c]);
                        default -> body.append('"')
                                .append(row.values[c].replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
                    }
                }
                body.append(' ').append(row.micros).append('\n');
            }
            return body.toString();
        }

        /** JSON lines for {@code /ingest}, times in microseconds. */
        String objects(final List<Row> rows) {
            final StringBuilder body = new StringBuilder();
            for (final Row row : rows) {
                for (int c = 0; c < columns.size(); c++) {
                    final Column column = columns.get(c);
                    final String quote = column.kind == Kind.SYMBOL || column.kind == Kind.VARCHAR ? "\"" : "";
                    body.append(c == 0 ? '{' : ',').append('"').append(column.name).append("\":").append(quote)
                            .append(row.values[c]).append(quote);
                }
                body.append("}\n");
            }
            return body.toString();
        }
    }

    /** A column's name and kind. */
    record Column(String name, Kind kind) {
    }

    /**
     * One client's stream into one table: a batch every {@code intervalMillis}, the first {@code offsetMillis} into the
     * run. A batch holds the rows since the one before.
     */
    record Lane(int id, Table table, String source, int intervalMillis, long offsetMillis, int rowsPerBatch) {

        /** How many batches fall due in the run's first {@code millis}. */
        long batchesIn(final long millis) {
            return Math.max(0L, Math.ceilDiv(millis - offsetMillis, (long) intervalMillis));
        }

        long dueMillis(final long batch) {
            return offsetMillis + batch * intervalMillis;
        }

        /** The first batch of the history. */
        long firstBatch() {
            return -HISTORY_HOURS * HOUR_MICROS / (SPEED * MICROS_PER_MILLI * intervalMillis);
        }

        /** The time of the batch's oldest row. */
        long firstMicros(final long batch) {
            return rowMicros(dueMillis(batch)) - (rowsPerBatch - 1) * stepMicros();
        }

        private long stepMicros() {
            return intervalMillis * MICROS_PER_MILLI * SPEED / rowsPerBatch;
        }
    }

    /** One row: its source, its time, and every column's value as text, the time first. */
    record Row(String source, long micros, String[] values) {
    }
}

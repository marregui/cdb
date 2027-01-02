package dev.marregui.cdb.internal.sql;

import java.util.StringJoiner;

/** The statements that the benchmarks and the counting tests of this package share. */
public enum SqlLoad {

    /** What a dashboard asks again and again: a common table expression, conditions, hourly means. */
    DASHBOARD("""
            WITH recent AS (
                SELECT ts, device, temperature, vibration
                FROM readings
                WHERE ts >= dateadd('h', -24, now()) AND device IN ('press-1', 'press-2', 'press-3')
            )
            SELECT ts, device, avg(temperature) AS mean, max(vibration) AS worst, count() AS readings -- an hour
            FROM recent
            WHERE temperature IS NOT NULL AND vibration BETWEEN 0.5 AND 80
            SAMPLE BY 1h FILL(NULL) ALIGN TO CALENDAR
            ORDER BY ts DESC, device
            LIMIT 500"""),

    /** What a client sends that writes in batches: 100 rows of six values. */
    INSERT(insert(100)),

    /** JSON in SQL: paths, lambdas, and a literal that the lexer reads whole. */
    JSON("""
            SELECT ts, device, doc->>'state' AS state,
                json_filter(doc->'alarms', a => a.level >= floor AND NOT a.cleared) AS active
            FROM events
            WHERE doc->'tags' = ["night", {"line": 4, "shift": "b"}]
                AND json_any(doc->'alarms', a => a.code IN ('E17', 'E18') OR a.text LIKE 'over%')""");

    final String sql;

    SqlLoad(final String sql) {
        this.sql = sql;
    }

    /** An INSERT of {@code rows} rows, each of about the same length. */
    static String insert(final int rows) {
        final StringJoiner values = new StringJoiner(",\n", "INSERT INTO readings VALUES\n", "");
        for (int row = 0; row < rows; row++) {
            values.add("('2026-01-01T00:00:00Z', 'device-" + row % 64 + "', " + row * 0.5 + ", " + row
                    + ", true, 'running, step " + row + "')");
        }
        return values.toString();
    }
}

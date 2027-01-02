// Writes one compatibility fixture with the cdb jar on jshell's class path: a data root holding table `compat` and
// the EXPECTED file CompatTest checks it against. Run by tools/compat/make-fixtures.sh, which sets
// CDB_COMPAT_ROOT (the data root, must not exist), CDB_COMPAT_EXPECTED (the file to write) and CDB_COMPAT_RELEASE.
// Features are found by trying them: JSON, JSON SCHEMA, UUID, arrays, generated columns, BINARY, DETACH ... TO
// PARQUET, COMPRESS PARTITION and CREATE MATERIALIZED VIEW are each used when the release accepts them;
// make-fixtures.sh says which release must.

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbResult;

String[] DAYS = {"2026-01-01", "2026-01-02", "2026-01-03"};
int ROWS_PER_DAY = 20;
// reads no column CompatTest drops
String VIEW_QUERY = "SELECT ts, sym, count() AS n, sum(l) AS total FROM compat SAMPLE BY 1d";
// the types read as their text: a release before them has no method for their values
List<String> AS_TEXT = List.of("UUID", "DOUBLE_ARRAY", "LONG_ARRAY", "BINARY");

boolean tryRun(Cdb cdb, String sql) {
    try {
        cdb.run(sql);
        return true;
    } catch (RuntimeException e) {
        System.out.println("refused [sql=" + sql.substring(0, Math.min(sql.length(), 100)) + "..., error="
                + e.getMessage() + "]");
        return false;
    }
}

String cell(CdbResult r, int row, int col) {
    if (r.isNull(row, col)) {
        return "null";
    }
    return switch (r.type(col).name()) {
        case "TIMESTAMP", "LONG" -> Long.toString(r.getLong(row, col));
        case "DOUBLE" -> Double.toString(r.getDouble(row, col));
        case "BOOLEAN" -> Boolean.toString(r.getBoolean(row, col));
        default -> r.getText(row, col);
    };
}

String digest(CdbResult r, int col) throws Exception {
    MessageDigest md = MessageDigest.getInstance("SHA-256");
    for (int row = 0; row < r.rowCount(); row++) {
        md.update((cell(r, row, col) + "\n").getBytes(StandardCharsets.UTF_8));
    }
    return HexFormat.of().formatHex(md.digest());
}

// every column of the table, CompatTest's own list: those of AS_TEXT cast
String selected(CdbResult all) {
    StringBuilder sb = new StringBuilder();
    for (int c = 0; c < all.columnCount(); c++) {
        String name = all.columnName(c);
        sb.append(c == 0 ? "" : ", ").append(name);
        if (AS_TEXT.contains(all.type(c).name())) {
            sb.append("::VARCHAR AS ").append(name);
        }
    }
    return sb.toString();
}

String dayQuery(int day, String selected) {
    String next = day + 1 < DAYS.length ? DAYS[day + 1] : "2026-01-04";
    return "SELECT " + selected + " FROM compat WHERE ts >= '" + DAYS[day] + "T00:00:00.000000Z' AND ts < '" + next
            + "T00:00:00.000000Z' ORDER BY ts";
}

String row(int n, boolean json, boolean schema, boolean rich, boolean binary) {
    int day = n / ROWS_PER_DAY;
    int hour = n % ROWS_PER_DAY;
    StringBuilder sb = new StringBuilder("(");
    sb.append('\'').append(DAYS[day]).append(String.format("T%02d:00:00.000000Z'", hour));
    sb.append(", 's").append(n % 4).append('\'');
    sb.append(", ").append(n % 11 == 0 ? "NULL" : Double.toString(n * 1.25));
    sb.append(", ").append(n * 1000L + 7L);
    // a release before 1.17.0 stores false for the missing one
    sb.append(", ").append(n % 13 == 6 ? "NULL" : Boolean.toString(n % 3 == 0));
    sb.append(", ").append(n % 7 == 0 ? "NULL" : "'v-" + n + "'");
    if (json && rich && n % 10 == 9) {
        // no member for the generated column, which is then NULL
        sb.append(", '{\"tags\": []}'");
    } else if (json) {
        sb.append(", '{\"n\": ").append(n).append(", \"tags\": [\"a\", \"b\"]}'");
    }
    if (schema) {
        sb.append(", '{\"k\": ").append(n).append("}'");
    }
    if (rich) {
        sb.append(n % 5 == 0 ? ", NULL" : String.format(", '00000000-0000-4000-8000-%012x'", n));
        sb.append(n % 6 == 0 ? ", NULL" : n % 6 == 1 ? ", ARRAY[]::DOUBLE[]" : ", ARRAY[" + n + ".5, NULL, -1.0]");
        sb.append(n % 8 == 0 ? ", NULL" : n % 8 == 1 ? ", ARRAY[]::LONG[]" : ", ARRAY[" + n + ", NULL]");
    }
    if (binary) {
        sb.append(n % 9 == 0 ? ", NULL" : n % 9 == 1 ? ", '\\x'::BINARY" : String.format(", '\\x00ff%02x'::BINARY", n));
    }
    return sb.append(')').toString();
}

void make() throws Exception {
    Path root = Path.of(System.getenv("CDB_COMPAT_ROOT"));
    Path expected = Path.of(System.getenv("CDB_COMPAT_EXPECTED"));
    String release = System.getenv("CDB_COMPAT_RELEASE");
    String base = "ts TIMESTAMP, sym SYMBOL, d DOUBLE, l LONG, b BOOLEAN, v VARCHAR";
    String tail = ") TIMESTAMP(ts) PARTITION BY DAY";
    boolean json;
    boolean schema;
    boolean rich = false;
    boolean binary = false;
    String since112 = ", j JSON, js JSON SCHEMA ({\"type\":\"object\",\"required\":[\"k\"]})"
            + ", u UUID, da DOUBLE[], la LONG[]";
    String generated = ", g LONG GENERATED ALWAYS AS (j ->> 'n') STORED";
    try (Cdb cdb = Cdb.open(root)) {
        if (tryRun(cdb, "CREATE TABLE compat (" + base + since112 + ", bin BINARY" + generated + tail)) {
            json = true;
            schema = true;
            rich = true;
            binary = true;
        } else if (tryRun(cdb, "CREATE TABLE compat (" + base + since112 + generated + tail)) {
            json = true;
            schema = true;
            rich = true;
        } else if (tryRun(cdb, "CREATE TABLE compat (" + base
                + ", j JSON, js JSON SCHEMA ({\"type\":\"object\",\"required\":[\"k\"]})" + tail)) {
            json = true;
            schema = true;
        } else if (tryRun(cdb, "CREATE TABLE compat (" + base + ", j JSON" + tail)) {
            json = true;
            schema = false;
        } else {
            cdb.run("CREATE TABLE compat (" + base + tail);
            json = false;
            schema = false;
        }
        StringBuilder insert = new StringBuilder("INSERT INTO compat VALUES ");
        for (int n = 0; n < DAYS.length * ROWS_PER_DAY; n++) {
            insert.append(n == 0 ? "" : ", ").append(row(n, json, schema, rich, binary));
        }
        if (!tryRun(cdb, insert.toString())) {
            for (int n = 0; n < DAYS.length * ROWS_PER_DAY; n++) {
                cdb.run("INSERT INTO compat VALUES " + row(n, json, schema, rich, binary));
            }
        }
    }
    List<String> lines = new ArrayList<>();
    lines.add("# written by cdb " + release + " through tools/compat/make-fixtures.sh; checked by CompatTest");
    lines.add("release=" + release);
    lines.add("table=compat");
    String parquet = "none";
    String compressed = "none";
    String view = "none";
    try (Cdb cdb = Cdb.open(root)) {
        CdbResult all = cdb.run("SELECT * FROM compat");
        StringBuilder columns = new StringBuilder();
        for (int c = 0; c < all.columnCount(); c++) {
            columns.append(c == 0 ? "" : ",").append(all.columnName(c)).append(':').append(all.type(c).name());
        }
        lines.add("columns=" + columns);
        lines.add("days=" + String.join(",", DAYS));
        lines.add("rows=" + all.rowCount());
        for (int day = 0; day < DAYS.length; day++) {
            CdbResult r = cdb.run(dayQuery(day, selected(all)));
            lines.add("rows." + DAYS[day] + "=" + r.rowCount());
            long sumL = 0L;
            for (int row = 0; row < r.rowCount(); row++) {
                sumL += r.getLong(row, 3);
            }
            lines.add("sum_l." + DAYS[day] + "=" + sumL);
            for (int c = 0; c < r.columnCount(); c++) {
                lines.add("digest." + DAYS[day] + "." + r.columnName(c) + "=" + digest(r, c));
            }
        }
        // stored for the first two days only: the first keeps its rows once its partition is detached below, the last
        // is left for a read to compute
        if (tryRun(cdb, "CREATE MATERIALIZED VIEW compat_daily AS " + VIEW_QUERY)) {
            view = "compat_daily";
            cdb.run("REFRESH MATERIALIZED VIEW compat_daily RANGE '" + DAYS[0] + "' TO '" + DAYS[1] + "'");
            // its query, not the view: a read of the view has the last day stored in the background
            CdbResult r = cdb.run("SELECT * FROM (" + VIEW_QUERY + ") ORDER BY ts, sym");
            lines.add("view_query=" + VIEW_QUERY);
            lines.add("view_rows=" + r.rowCount());
            for (int c = 0; c < r.columnCount(); c++) {
                lines.add("view_digest." + r.columnName(c) + "=" + digest(r, c));
            }
        }
        if (tryRun(cdb, "ALTER TABLE compat DETACH PARTITION LIST '" + DAYS[0] + "' TO PARQUET")) {
            parquet = DAYS[0];
        }
        // the last day too, which CompatTest updates while it is compressed
        if (tryRun(cdb, "ALTER TABLE compat SET COMPRESSION ON")) {
            cdb.run("ALTER TABLE compat COMPRESS PARTITION LIST '" + DAYS[1] + "', '" + DAYS[2] + "'");
            CdbResult written = cdb.run("SELECT name FROM table_partitions('compat') WHERE format = 'compressed'"
                    + " ORDER BY name");
            List<String> names = new ArrayList<>();
            for (int row = 0; row < written.rowCount(); row++) {
                names.add(written.getText(row, 0));
            }
            compressed = names.isEmpty() ? "none" : String.join(",", names);
        }
    }
    lines.add("parquet=" + parquet);
    // the compressed days, or none
    lines.add("compressed=" + compressed);
    // the materialised view over the table, or none
    lines.add("view=" + view);
    lines.add("json=" + json);
    // the column computed from another, or none
    lines.add("generated=" + (rich ? "g" : "none"));
    // the column whose schema requires member "k", or none
    lines.add("json_schema=" + (schema ? "js" : "none"));
    Files.write(expected, lines);
}

int code = 1;
try {
    make();
    code = 0;
} catch (Throwable t) {
    t.printStackTrace();
}
/exit code

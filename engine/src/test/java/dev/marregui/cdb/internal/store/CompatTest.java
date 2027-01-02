package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.io.Reader;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Every release's data root opens under the current build: the folders under `compat/` in the test resources were
/// written by the released jars (`tools/compat/make-fixtures.sh`), each beside an `EXPECTED` file with its rows, sums
/// and per-day column digests. A case reads the root, attaches its Parquet partition, writes to it (an insert, an
/// update of one column on the last day, a dropped column), reopens it and reads it again. The roots from
/// 1.12.0 on hold UUID, array and generated columns, those from 1.14.0 on a BINARY one too. From 1.15.0 on every day
/// but the Parquet one is compressed, the updated day included. From 1.16.0 on a materialised view reads the table: one
/// of its days is stored and its rows detached, one stored, one left to compute. From 1.17.0 on the BOOLEAN column
/// holds NULL.
class CompatTest {

    private static final String TABLE = "compat";
    // the column the case updates, and the one it drops
    private static final String UPDATED = "l";
    private static final String DROPPED = "v";
    // added to the updated column from the last fixture day on, so an updated value differs from every written one
    private static final long BUMP = 1_000_000L;
    private static final String NEW_DAY = "2026-01-04";
    private static final int NEW_ROWS = 5;
    // the member `n` of every JSON value inserted, which the generated column reads
    private static final long NEW_NUMBER = 41L;
    // the types whose digest is over their text, as tools/compat/fixture.jsh reads them
    private static final Set<CdbType> AS_TEXT = EnumSet.of(CdbType.UUID, CdbType.DOUBLE_ARRAY, CdbType.LONG_ARRAY,
            CdbType.BINARY);

    /// The release folders under the test resources, one case each.
    static List<String> releases() throws IOException, URISyntaxException {
        try (final Stream<Path> children = Files.list(compatFolder())) {
            return children.filter(Files::isDirectory).map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    /// The release's data root reads as it wrote it, takes an attach, an insert, an update and a dropped column, and
    /// reads as expected after a reopen.
    @ParameterizedTest(name = "cdb {0}")
    @MethodSource("releases")
    void opensAndWritesARootOfEveryRelease(final String release, @TempDir final Path scratch)
            throws IOException, URISyntaxException {
        final Path fixture = compatFolder().resolve(release);
        final Expected expected = Expected.read(fixture.resolve("EXPECTED"));
        final Path root = scratch.resolve("root");
        copy(fixture.resolve("root"), root);
        try {
            check(release, expected, root);
        } catch (final RuntimeException e) {
            throw new AssertionError("cannot use a data root written by an earlier release [release=" + release
                    + ", error=" + e.getMessage() + ']', e);
        }
    }

    /// The release's BOOLEAN column still keeps what it kept for a missing value, inserted or updated: false, or NULL
    /// when the release made it to hold one. Its other answers stand, also after a BOOLEAN that can be NULL joins it
    /// and moves the table to that column's format.
    @ParameterizedTest(name = "cdb {0}")
    @MethodSource("releases")
    void aBooleanKeepsTheMissingValueOfItsRelease(final String release, @TempDir final Path scratch)
            throws IOException, URISyntaxException {
        final Path fixture = compatFolder().resolve(release);
        final Expected expected = Expected.read(fixture.resolve("EXPECTED"));
        final Path root = scratch.resolve("root");
        copy(fixture.resolve("root"), root);
        final String lastDay = expected.days().getLast();
        final Path meta = root.resolve(TABLE).resolve("_meta");
        final boolean nullable = Files.readString(meta).contains("\ncol=b:BOOLEAN:nullable\n");
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run(insert(expected, NEW_DAY, 0).replace("true", "NULL"));
            cdb.run("UPDATE " + TABLE + " SET b = NULL WHERE ts >= '" + lastDay + "T00:00:00.000000Z'");
            assertBoolean(release, cdb, expected, lastDay, nullable);
            cdb.run("ALTER TABLE " + TABLE + " ADD COLUMN fresh BOOLEAN");
        }
        assertThat(Files.readString(meta)).startsWith("format=11\n")
                .contains(nullable ? "\ncol=b:BOOLEAN:nullable\n" : "\ncol=b:BOOLEAN\n",
                        "\ncol=fresh:BOOLEAN:nullable\n");
        try (final Cdb cdb = Cdb.open(root)) {
            assertBoolean(release, cdb, expected, lastDay, nullable);
            assertThat(cdb.run("SELECT fresh FROM " + TABLE + " WHERE fresh IS NOT NULL").rowCount()).isZero();
        }
    }

    /// Rows put into a day the release wrote and into a new one are all there after the store closes and opens again,
    /// twice: every row, old and new, reads as it did before the close.
    @ParameterizedTest(name = "cdb {0}")
    @MethodSource("releases")
    void keepsOldAndNewRowsOverEveryReopen(final String release, @TempDir final Path scratch)
            throws IOException, URISyntaxException {
        final Path fixture = compatFolder().resolve(release);
        final Expected expected = Expected.read(fixture.resolve("EXPECTED"));
        final Path root = scratch.resolve("root");
        copy(fixture.resolve("root"), root);
        // a detached day takes no rows
        final List<String> days = new ArrayList<>(expected.days());
        days.remove(expected.parquet());
        final String firstDay = days.getFirst();
        final List<String> all = new ArrayList<>();
        try (final Cdb cdb = Cdb.open(root)) {
            for (final String day : days) {
                assertDay(release, "opened", cdb, expected, day, List.of());
            }
            all.addAll(lines(cdb, days));
        }
        days.add(NEW_DAY);
        for (int n = 0; n < 2; n++) {
            try (final Cdb cdb = Cdb.open(root)) {
                assertThat(lines(cdb, days)).as("cdb %s: rows at open %s", release, n).isEqualTo(all);
                for (final String day : List.of(firstDay, NEW_DAY)) {
                    final List<String> before = lines(cdb, List.of(day));
                    cdb.run(insert(expected, day, n));
                    final List<String> added = lines(cdb, List.of(day));
                    before.forEach(added::remove);
                    assertThat(added).as("cdb %s: the row inserted on %s", release, day).singleElement().asString()
                            .contains("ts=" + StoreRows.micros(day + "T0" + n + ":00:00Z"), "l=" + n + '|');
                    all.addAll(added);
                }
                all.sort(null);
            }
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(lines(cdb, days)).as("cdb %s: rows at the last open", release).isEqualTo(all);
            assertThat(cdb.run("SELECT * FROM " + TABLE).rowCount()).as("cdb %s: rows in all", release)
                    .isEqualTo(all.size());
        }
    }

    // every row of the days as `column=value|` and so on, sorted
    private static List<String> lines(final Cdb cdb, final List<String> days) {
        final List<String> lines = new ArrayList<>();
        for (final String day : days) {
            final CdbResult rows = dayRows(cdb, day);
            for (int row = 0; row < rows.rowCount(); row++) {
                final StringBuilder line = new StringBuilder();
                for (int c = 0; c < rows.columnCount(); c++) {
                    line.append(rows.columnName(c)).append('=').append(cell(rows, row, c)).append('|');
                }
                lines.add(line.toString());
            }
        }
        lines.sort(null);
        return lines;
    }

    private static void assertBoolean(final String release, final Cdb cdb, final Expected expected,
            final String lastDay, final boolean nullable) {
        final String missing = nullable ? "null" : "false";
        for (final String day : expected.days()) {
            if (day.equals(expected.parquet())) {
                continue;
            }
            final CdbResult rows = dayRows(cdb, day);
            final int b = index(rows, "b");
            if (!day.equals(lastDay)) {
                assertThat(digest(rows, b)).as("cdb %s: b on %s", release, day).isEqualTo(expected.digest(day, "b"));
                continue;
            }
            for (int row = 0; row < rows.rowCount(); row++) {
                assertThat(cell(rows, row, b)).as("cdb %s: b updated to NULL", release).isEqualTo(missing);
            }
        }
        final CdbResult inserted = dayRows(cdb, NEW_DAY);
        assertThat(inserted.rowCount()).isOne();
        assertThat(cell(inserted, 0, index(inserted, "b"))).as("cdb %s: b inserted as NULL", release)
                .isEqualTo(missing);
        final int nulls = cdb.run("SELECT b FROM " + TABLE + " WHERE b IS NULL").rowCount();
        if (nullable) {
            // a NULL on a day the test does not write to is the release's own
            assertThat(nulls).as("cdb %s: NULLs of b", release).isGreaterThan(expected.rows(lastDay) + 1);
        } else {
            assertThat(nulls).as("cdb %s: NULLs of b", release).isZero();
        }
    }

    private static void check(final String release, final Expected expected, final Path root) {
        final String lastDay = expected.days().getLast();
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.tables()).as("cdb %s: tables", release).contains(TABLE);
            assertColumns(release, "opened", cdb, expected.columns());
            final int detached = expected.parquet() == null ? 0 : expected.rows(expected.parquet());
            assertThat(cdb.run("SELECT * FROM " + TABLE).rowCount()).as("cdb %s: rows attached", release)
                    .isEqualTo(expected.rows() - detached);
            for (final String day : expected.days()) {
                if (day.equals(expected.parquet())) {
                    assertThat(dayRows(cdb, day).rowCount()).as("cdb %s: rows of detached %s", release, day)
                            .isZero();
                } else {
                    assertDay(release, "opened", cdb, expected, day, List.of());
                }
            }
            assertView(release, "opened", cdb, expected);
            if (expected.parquet() != null) {
                cdb.run("ALTER TABLE " + TABLE + " ATTACH PARTITION LIST '" + expected.parquet() + '\'');
                for (final String day : expected.days()) {
                    assertDay(release, "attached", cdb, expected, day, List.of());
                }
                assertView(release, "attached", cdb, expected);
            }
            if (expected.schemaColumn() != null) {
                final String refused = insert(expected, NEW_DAY, 0).replace("\"k\": 0, ", "");
                assertThatThrownBy(() -> cdb.run(refused)).as("cdb %s: schema of %s", release, expected.schemaColumn())
                        .isInstanceOf(CdbException.class);
            }
            for (int n = 0; n < NEW_ROWS; n++) {
                cdb.run(insert(expected, NEW_DAY, n));
            }
            final CdbResult updated = cdb.run("UPDATE " + TABLE + " SET " + UPDATED + " = " + UPDATED + " + " + BUMP
                    + " WHERE ts >= '" + lastDay + "T00:00:00.000000Z'");
            assertThat(updated.updateCount()).as("cdb %s: rows updated", release)
                    .isEqualTo(expected.rows(lastDay) + NEW_ROWS);
            cdb.run("ALTER TABLE " + TABLE + " DROP COLUMN " + DROPPED);
        }
        final List<String> kept = new ArrayList<>(expected.columns());
        kept.removeIf(column -> column.startsWith(DROPPED + ':'));
        try (final Cdb cdb = Cdb.open(root)) {
            assertColumns(release, "reopened", cdb, kept);
            assertThat(cdb.run("SELECT * FROM " + TABLE).rowCount()).as("cdb %s: rows after writes", release)
                    .isEqualTo(expected.rows() + NEW_ROWS);
            for (final String day : expected.days()) {
                assertDay(release, "reopened", cdb, expected, day,
                        day.equals(lastDay) ? List.of(DROPPED, UPDATED) : List.of(DROPPED));
            }
            final CdbResult last = dayRows(cdb, lastDay);
            assertThat(sum(last, index(last, UPDATED))).as("cdb %s: sum of updated %s on %s", release, UPDATED, lastDay)
                    .isEqualTo(expected.sumL(lastDay) + expected.rows(lastDay) * BUMP);
            final CdbResult added = dayRows(cdb, NEW_DAY);
            assertThat(added.rowCount()).as("cdb %s: rows inserted", release).isEqualTo(NEW_ROWS);
            assertThat(sum(added, index(added, UPDATED))).as("cdb %s: sum of inserted %s", release, UPDATED)
                    .isEqualTo(NEW_ROWS * (NEW_ROWS - 1L) / 2L + NEW_ROWS * BUMP);
            if (expected.generatedColumn() != null) {
                assertThat(sum(added, index(added, expected.generatedColumn())))
                        .as("cdb %s: %s computed for the inserted rows", release, expected.generatedColumn())
                        .isEqualTo(NEW_ROWS * NEW_NUMBER);
            }
            if (expected.view() != null) {
                assertViewIsItsQuery(release, cdb, expected);
                cdb.run("REFRESH MATERIALIZED VIEW " + expected.view());
                assertViewIsItsQuery(release, cdb, expected);
            }
        }
    }

    private static void assertColumns(final String release, final String stage, final Cdb cdb,
            final List<String> columns) {
        final CdbResult result = cdb.run("SELECT * FROM " + TABLE + " LIMIT 1");
        final List<String> actual = new ArrayList<>();
        for (int c = 0; c < result.columnCount(); c++) {
            actual.add(result.columnName(c) + ':' + result.type(c).name());
        }
        assertThat(actual).as("cdb %s %s: columns", release, stage).isEqualTo(columns);
    }

    private static void assertDay(final String release, final String stage, final Cdb cdb, final Expected expected,
            final String day, final List<String> skipped) {
        final CdbResult result = dayRows(cdb, day);
        assertThat(result.rowCount()).as("cdb %s %s: rows on %s", release, stage, day).isEqualTo(expected.rows(day));
        for (int c = 0; c < result.columnCount(); c++) {
            final String column = result.columnName(c);
            if (!skipped.contains(column)) {
                assertThat(digest(result, c)).as("cdb %s %s: column %s on %s", release, stage, column, day)
                        .isEqualTo(expected.digest(day, column));
            }
        }
    }

    // the view, when the release wrote one, reads as its query did in that release
    private static void assertView(final String release, final String stage, final Cdb cdb, final Expected expected) {
        if (expected.view() == null) {
            return;
        }
        final CdbResult rows = viewRows(cdb, expected.view());
        assertThat(rows.rowCount()).as("cdb %s %s: rows of the view", release, stage).isEqualTo(expected.viewRows());
        for (int c = 0; c < rows.columnCount(); c++) {
            assertThat(digest(rows, c)).as("cdb %s %s: column %s of the view", release, stage, rows.columnName(c))
                    .isEqualTo(expected.viewDigest(rows.columnName(c)));
        }
    }

    private static void assertViewIsItsQuery(final String release, final Cdb cdb, final Expected expected) {
        final CdbResult listed = cdb.run("SELECT state FROM materialized_views() WHERE view_name = '" + expected.view()
                + '\'');
        assertThat(listed.getText(0, 0)).as("cdb %s: state of the view", release).isNotEqualTo("invalid");
        final CdbResult rows = viewRows(cdb, expected.view());
        final CdbResult truth = viewRows(cdb, '(' + expected.viewQuery() + ')');
        assertThat(rows.rowCount()).as("cdb %s: rows of the view after writes", release).isEqualTo(truth.rowCount());
        for (int c = 0; c < truth.columnCount(); c++) {
            assertThat(digest(rows, c)).as("cdb %s: column %s of the view after writes", release, truth.columnName(c))
                    .isEqualTo(digest(truth, c));
        }
    }

    private static CdbResult viewRows(final Cdb cdb, final String from) {
        return cdb.run("SELECT * FROM " + from + " ORDER BY ts, sym");
    }

    private static CdbResult dayRows(final Cdb cdb, final String day) {
        final CdbResult all = cdb.run("SELECT * FROM " + TABLE + " LIMIT 1");
        final StringBuilder selected = new StringBuilder();
        for (int c = 0; c < all.columnCount(); c++) {
            final String column = all.columnName(c);
            selected.append(c == 0 ? "" : ", ").append(column);
            if (AS_TEXT.contains(all.type(c))) {
                selected.append("::VARCHAR AS ").append(column);
            }
        }
        return cdb.run("SELECT " + selected + " FROM " + TABLE + " WHERE ts >= '" + day
                + "T00:00:00.000000Z' AND ts < '" + LocalDate.parse(day).plusDays(1L)
                + "T00:00:00.000000Z' ORDER BY ts");
    }

    // one row of NEW_DAY at hour n, a value for each column by its type but the generated one, which takes none; a JSON
    // value satisfies the fixture's schema
    private static String insert(final Expected expected, final String day, final int n) {
        final List<String> columns = new ArrayList<>(expected.columns());
        columns.removeIf(column -> column.startsWith(expected.generatedColumn() + ':'));
        final StringBuilder sql = new StringBuilder("INSERT INTO " + TABLE + " VALUES (");
        for (int c = 0; c < columns.size(); c++) {
            sql.append(c == 0 ? "" : ", ");
            final String type = columns.get(c).substring(columns.get(c).indexOf(':') + 1);
            switch (type) {
                case "TIMESTAMP" -> sql.append('\'').append(day).append("T0").append(n).append(":00:00.000000Z'");
                case "SYMBOL" -> sql.append("'new'");
                case "DOUBLE" -> sql.append("0.5");
                case "LONG" -> sql.append(n);
                case "BOOLEAN" -> sql.append("true");
                case "VARCHAR" -> sql.append("'new-").append(n).append('\'');
                case "JSON" -> sql.append("'{\"k\": 0, \"n\": ").append(NEW_NUMBER).append("}'");
                case "UUID" -> sql.append("'00000000-0000-4000-8000-0000000000ff'");
                case "DOUBLE_ARRAY", "LONG_ARRAY" -> sql.append("ARRAY[1, NULL]");
                case "BINARY" -> sql.append("'\\xff'::BINARY");
                default -> throw new AssertionError("no insert value for a column type [type=" + type + ']');
            }
        }
        return sql.append(')').toString();
    }

    private static int index(final CdbResult result, final String column) {
        for (int c = 0; c < result.columnCount(); c++) {
            if (result.columnName(c).equals(column)) {
                return c;
            }
        }
        throw new AssertionError("no such column [column=" + column + ']');
    }

    private static long sum(final CdbResult result, final int column) {
        long sum = 0L;
        for (int row = 0; row < result.rowCount(); row++) {
            sum += result.getLong(row, column);
        }
        return sum;
    }

    // the digest tools/compat/fixture.jsh records: SHA-256 over each row's value as text, one per line, "null" for none
    private static String digest(final CdbResult result, final int column) {
        final MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (final NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
        for (int row = 0; row < result.rowCount(); row++) {
            md.update((cell(result, row, column) + "\n").getBytes(StandardCharsets.UTF_8));
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static String cell(final CdbResult result, final int row, final int column) {
        if (result.isNull(row, column)) {
            return "null";
        }
        return switch (result.type(column).name()) {
            case "TIMESTAMP", "LONG" -> Long.toString(result.getLong(row, column));
            case "DOUBLE" -> Double.toString(result.getDouble(row, column));
            case "BOOLEAN" -> Boolean.toString(result.getBoolean(row, column));
            default -> result.getText(row, column);
        };
    }

    private static Path compatFolder() throws URISyntaxException {
        final URL url = CompatTest.class.getResource("/compat");
        assertThat(url).as("compat fixtures on the test class path").isNotNull();
        return Path.of(url.toURI());
    }

    private static void copy(final Path source, final Path target) throws IOException {
        final List<Path> paths;
        try (final Stream<Path> entries = Files.walk(source)) {
            paths = entries.sorted().toList();
        }
        for (final Path path : paths) {
            Files.copy(path, target.resolve(source.relativize(path).toString()));
        }
    }

    /// What a release wrote, as its EXPECTED file records it.
    private record Expected(Properties properties, List<String> columns, List<String> days) {

        static Expected read(final Path file) throws IOException {
            final Properties properties = new Properties();
            try (final Reader reader = Files.newBufferedReader(file)) {
                properties.load(reader);
            }
            return new Expected(properties, List.of(required(properties, "columns").split(",")),
                    List.of(required(properties, "days").split(",")));
        }

        int rows() {
            return Integer.parseInt(required(properties, "rows"));
        }

        int rows(final String day) {
            return Integer.parseInt(required(properties, "rows." + day));
        }

        long sumL(final String day) {
            return Long.parseLong(required(properties, "sum_l." + day));
        }

        String digest(final String day, final String column) {
            return required(properties, "digest." + day + '.' + column);
        }

        // the materialised view over the table, or null when the release wrote none; the earliest files do not say
        String view() {
            final String view = properties.getProperty("view", "none");
            return view.equals("none") ? null : view;
        }

        String viewQuery() {
            return required(properties, "view_query");
        }

        int viewRows() {
            return Integer.parseInt(required(properties, "view_rows"));
        }

        String viewDigest(final String column) {
            return required(properties, "view_digest." + column);
        }

        // the detached Parquet day, or null when the release wrote none
        String parquet() {
            final String day = required(properties, "parquet");
            return day.equals("none") ? null : day;
        }

        // the JSON column with a schema, or null when the release wrote none
        String schemaColumn() {
            final String column = required(properties, "json_schema");
            return column.equals("none") ? null : column;
        }

        // the column computed from another, or null when the release wrote none, as those before 1.12.0
        String generatedColumn() {
            final String column = properties.getProperty("generated", "none");
            return column.equals("none") ? null : column;
        }

        private static String required(final Properties properties, final String key) {
            final String value = properties.getProperty(key);
            if (value == null) {
                throw new AssertionError("EXPECTED misses a key [key=" + key + ']');
            }
            return value;
        }
    }
}

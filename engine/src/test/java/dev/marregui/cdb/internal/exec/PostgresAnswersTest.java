package dev.marregui.cdb.internal.exec;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;

import static org.assertj.core.api.Assertions.assertThat;

/// cdb answers as PostgreSQL 18.6 does. `tools/postgres/answers.py` asked PostgreSQL every statement of
/// `postgres/answers.tsv` and wrote what it answered; here cdb is asked the same. A statement on which the two differ
/// stands in `postgres/differences.txt`, under the reason it may and with what cdb answers, a tab between them: another
/// answer is a fault like any other, and one that no longer differs has to leave that file.
///
/// `cdb.postgres.answers` names another file of answers, as `answers.py random` writes one: there none may differ.
class PostgresAnswersTest {

    private static final Path RESOURCES = Path.of("src/test/resources/postgres");
    private static final String OTHER_ANSWERS = System.getProperty("cdb.postgres.answers");
    // a commit is answered before its log is forced: the test data need not survive a power cut
    private static final long LOG_FORCE_MILLIS = 1_000L;
    // a DOUBLE holds 15 digits, and the two add in another order: what a sum of 140,000 of them loses leaves 12
    private static final double CLOSE = 1e-12;
    private static final MathContext SORTED_DIGITS = new MathContext(9);
    private static final String FAULT = "fault";
    private static final Pattern ESCAPE = Pattern.compile("\\\\(.)");

    @TempDir
    Path root;

    /// Every stored statement is answered alike, or is one of those that may differ and still does.
    @Test
    void everyStatementIsAnsweredAsPostgresDoes() throws IOException {
        final List<String> lines = Files.readAllLines(
                OTHER_ANSWERS == null ? RESOURCES.resolve("answers.tsv") : Path.of(OTHER_ANSWERS));
        final Map<String, String> listed = OTHER_ANSWERS == null
                ? listed(Files.readAllLines(RESOURCES.resolve("differences.txt"))) : Map.of();
        final Map<String, String> found = new LinkedHashMap<>();
        final List<Answer> answers = new ArrayList<>();
        try (final Cdb cdb = Cdb.open(root, new CdbOptions(LOG_FORCE_MILLIS))) {
            for (final String line : lines) {
                final String[] fields = line.split("\t", -1);
                if (fields[0].equals("setup")) {
                    cdb.run(unescaped(fields[1]));
                } else {
                    final Answer answer = Answer.of(fields);
                    answers.add(answer);
                    final String difference = difference(cdb, answer);
                    if (difference != null) {
                        found.put(answer.statement(), difference);
                    }
                }
            }
        }
        assertThat(answers).isNotEmpty();
        final List<String> wrong = wrong(answers, found, listed);
        // the whole list goes to the test's output, as the message of a failure is cut
        wrong.forEach(System.out::println);
        assertThat(wrong).as("statements that differ, by group: %s", byGroup(answers, found, listed)).isEmpty();
    }

    /// A number is the same to 12 digits and a LONG to its last one; NULL is only NULL; the kinds have to agree.
    @Test
    void aDifferenceInAValueOrAKindIsSeen() {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(difference(cdb, answer("SELECT 0.1 + 0.2 AS x", "any", "floating", "0.3"))).isNull();
            assertThat(difference(cdb, answer("SELECT 0.1 + 0.2 AS x", "any", "number", "0.3"))).isNull();
            assertThat(difference(cdb, answer("SELECT 0.3 AS x", "any", "floating", "0.30000000001"))).contains("0.3");
            assertThat(difference(cdb, answer("SELECT 9007199254740993 AS x", "any", "whole", "9007199254740992")))
                    .contains("9007199254740993");
            assertThat(difference(cdb, answer("SELECT 1 AS x", "any", "whole", "\\N"))).contains("null");
            assertThat(difference(cdb, answer("SELECT 1 AS x", "any", "floating", "1"))).contains("whole");
            assertThat(difference(cdb, answer("SELECT 'a|b' AS x, true AS y", "any", "text|boolean", "a\\pb|true")))
                    .isNull();
        }
    }

    /// The order of the rows counts where the statement gives one, and only there.
    @Test
    void theOrderOfTheRowsCountsWhereTheStatementGivesIt() {
        final String both = "SELECT 2 AS x UNION ALL SELECT 1 ORDER BY x";
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(difference(cdb, answer(both, "ordered", "whole", "1", "2"))).isNull();
            assertThat(difference(cdb, answer(both, "ordered", "whole", "2", "1"))).contains("[[2], [1]]");
            assertThat(difference(cdb, answer(both, "any", "whole", "2", "1"))).isNull();
            assertThat(difference(cdb, answer(both, "any", "whole", "1", "1"))).contains("[[1], [1]]");
            assertThat(difference(cdb, answer(both, "any", "whole", "1"))).contains("[[1]]");
        }
    }

    /// A statement both refuse is the same, for whatever reason; one that only one of them refuses is not.
    @Test
    void aRefusalIsAnAnswer() {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(difference(cdb, answer("SELECT x FROM nosuch", "any", "error", "42P01"))).isNull();
            assertThat(difference(cdb, answer("SELECT x FROM nosuch", "any", "whole", "1"))).startsWith("refused");
            assertThat(difference(cdb, answer("SELECT 1 AS x", "any", "error", "22012"))).contains("22012");
        }
    }

    /// The list of those that may differ is kept exact: a statement that no longer differs, one that differs in another
    /// way, and one that is not asked fail as one that differs and is not listed does; a fault is never excused.
    @Test
    void theListOfDifferencesIsExact() {
        final List<Answer> answers = List.of(answer("a", "any", "whole"), answer("b", "any", "whole"),
                answer("c", "any", "whole"), answer("d", "any", "whole"), answer("e", "any", "whole"));
        final Map<String, String> listed = listed(List.of("# one reason", "a\trows: [[1]]", "b\trows: [[1]]",
                "# another", "d\trows: [[1]]", "e\trefused", "gone\trefused"));
        assertThat(listed).containsEntry("b", "rows: [[1]]").containsEntry("e", "refused").hasSize(5);
        assertThat(wrong(answers, Map.of("a", "rows: [[1]], PostgreSQL's [[2]]", "c", "rows: [[1]]", "d",
                FAULT + ": broken", "e", "rows: [[1]], PostgreSQL's [[2]]"), listed))
                .satisfiesExactlyInAnyOrder(
                        text -> assertThat(text).contains("no longer differs").endsWith("\tb"),
                        text -> assertThat(text).contains("rows").endsWith("\tc"),
                        text -> assertThat(text).contains("broken").endsWith("\td"),
                        text -> assertThat(text).contains("rows: [[1]]").endsWith("\te"),
                        text -> assertThat(text).contains("not asked").endsWith("\tgone"));
    }

    private static Answer answer(final String statement, final String way, final String kinds, final String... rows) {
        final List<String> fields = new ArrayList<>(List.of("group", statement, way, kinds));
        fields.addAll(List.of(rows));
        return Answer.of(fields.toArray(String[]::new));
    }

    // what is wrong, a line each: how it differs, then its group and the statement as the files write it
    private static List<String> wrong(final List<Answer> answers, final Map<String, String> found,
            final Map<String, String> listed) {
        final List<String> wrong = new ArrayList<>();
        final Map<String, String> unasked = new LinkedHashMap<>(listed);
        for (final Answer answer : answers) {
            final String difference = found.get(answer.statement());
            final String known = unasked.remove(answer.statement());
            if (difference != null && (known == null || !known.equals(own(difference)))) {
                wrong.add(difference + '\t' + answer.group() + '\t' + answer.statement());
            } else if (difference == null && known != null) {
                wrong.add("listed, and no longer differs\t" + answer.group() + '\t' + answer.statement());
            }
        }
        unasked.keySet().forEach(statement -> wrong.add("listed, and not asked\t\t" + statement));
        return wrong;
    }

    // how many of each group differ and are not listed
    private static Map<String, Long> byGroup(final List<Answer> answers, final Map<String, String> found,
            final Map<String, String> listed) {
        final Map<String, Long> counts = new TreeMap<>();
        for (final Answer answer : answers) {
            if (found.containsKey(answer.statement()) && !listed.containsKey(answer.statement())) {
                counts.merge(answer.group(), 1L, Long::sum);
            }
        }
        return counts;
    }

    // what cdb answers to each statement listed: a line "# reason" holds for the lines under it
    private static Map<String, String> listed(final List<String> lines) {
        final Map<String, String> listed = new LinkedHashMap<>();
        String reason = null;
        for (final String line : lines) {
            if (line.startsWith("# ")) {
                reason = line.substring(2);
            } else {
                assertThat(reason).as("the reason of %s", line).isNotBlank();
                final String[] fields = line.split("\t", -1);
                assertThat(fields).as(line).hasSize(2);
                assertThat(listed.put(fields[0], fields[1])).as("the other line of %s", line).isNull();
            }
        }
        return listed;
    }

    // cdb's part of a difference; what a refusal says may change
    private static String own(final String difference) {
        return difference.startsWith("refused: ") ? "refused" : difference.split(", PostgreSQL's ", 2)[0];
    }

    // null when cdb answers alike; a statement of several parts is answered by its last, or by the first that fails
    private static String difference(final Cdb cdb, final Answer answer) {
        CdbResult result = null;
        try {
            for (final String part : unescaped(answer.statement()).split("; ")) {
                result = cdb.run(part);
            }
        } catch (final CdbException e) {
            return answer.isError() ? null : "refused: " + e.getMessage();
        } catch (final RuntimeException | Error e) {
            return FAULT + ": " + e;
        }
        if (answer.isError()) {
            return "rows: " + rows(result) + ", PostgreSQL's error " + answer.rows();
        }
        return difference(result, answer);
    }

    private static String difference(final CdbResult result, final Answer answer) {
        final List<String> kinds = IntStream.range(0, result.columnCount())
                .mapToObj(column -> kind(result.type(column))).toList();
        if (!sameKinds(kinds, answer.kinds())) {
            return "kinds: " + kinds + ", PostgreSQL's " + answer.kinds();
        }
        final List<List<Object>> actual = rows(result);
        final List<List<Object>> expected = new ArrayList<>();
        for (final String row : answer.rows()) {
            final String[] values = row.split("\\|", -1);
            final List<Object> cells = new ArrayList<>();
            for (int column = 0; column < values.length; column++) {
                cells.add(values[column].equals("\\N") ? null : value(values[column], result.type(column)));
            }
            expected.add(cells);
        }
        if (!answer.ordered()) {
            actual.sort(Comparator.comparing(PostgresAnswersTest::sortKey));
            expected.sort(Comparator.comparing(PostgresAnswersTest::sortKey));
        }
        return sameRows(actual, expected) ? null : "rows: " + actual + ", PostgreSQL's " + expected;
    }

    private static List<List<Object>> rows(final CdbResult result) {
        final List<List<Object>> rows = new ArrayList<>();
        for (int row = 0; row < result.rowCount(); row++) {
            final List<Object> cells = new ArrayList<>();
            for (int column = 0; column < result.columnCount(); column++) {
                cells.add(result.isNull(row, column) ? null : cell(result, row, column));
            }
            rows.add(cells);
        }
        return rows;
    }

    private static boolean sameKinds(final List<String> actual, final List<String> expected) {
        return actual.size() == expected.size() && IntStream.range(0, actual.size())
                .allMatch(column -> actual.get(column).equals(expected.get(column))
                        // a NUMERIC, which cdb has not: an exact sum is a LONG there, an average a DOUBLE
                        || expected.get(column).equals("number") && List.of("whole", "floating")
                                .contains(actual.get(column)));
    }

    private static boolean sameRows(final List<List<Object>> actual, final List<List<Object>> expected) {
        return actual.size() == expected.size() && IntStream.range(0, actual.size()).allMatch(row -> {
            final List<Object> cells = actual.get(row);
            final List<Object> others = expected.get(row);
            return IntStream.range(0, cells.size()).allMatch(column -> same(cells.get(column), others.get(column)));
        });
    }

    private static boolean same(final Object actual, final Object expected) {
        if (actual instanceof final Double one && expected instanceof final Double other) {
            return one.equals(other)
                    || Math.abs(one - other) <= CLOSE * Math.max(1.0, Math.max(Math.abs(one), Math.abs(other)));
        }
        return actual == null || expected == null ? actual == expected : actual.equals(expected);
    }

    // rows that are the same have the same key, but for a DOUBLE whose 9 digits round apart
    private static String sortKey(final List<Object> row) {
        return row.stream().map(cell -> cell instanceof final Double number && Double.isFinite(number)
                ? new BigDecimal(number).round(SORTED_DIGITS).stripTrailingZeros() : cell).toList().toString();
    }

    private static String kind(final CdbType type) {
        return switch (type) {
            case LONG -> "whole";
            case DOUBLE -> "floating";
            case BOOLEAN -> "boolean";
            case TIMESTAMP, TIMESTAMP_NS -> "timestamp";
            case SYMBOL, VARCHAR -> "text";
            case JSON, UUID, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> type.name();
        };
    }

    private static Object cell(final CdbResult result, final int row, final int column) {
        return switch (result.type(column)) {
            case LONG -> BigDecimal.valueOf(result.getLong(row, column));
            case DOUBLE -> result.getDouble(row, column);
            case BOOLEAN -> result.getBoolean(row, column);
            case TIMESTAMP -> Instant.EPOCH.plus(result.getLong(row, column), ChronoUnit.MICROS);
            case TIMESTAMP_NS -> Instant.EPOCH.plus(result.getLong(row, column), ChronoUnit.NANOS);
            case SYMBOL, VARCHAR -> result.getText(row, column);
            case JSON, UUID, DOUBLE_ARRAY, LONG_ARRAY, BINARY ->
                    throw new AssertionError("PostgreSQL has no kind like it [type=" + result.type(column) + ']');
        };
    }

    // PostgreSQL's value as cdb's type holds it
    private static Object value(final String text, final CdbType type) {
        return switch (type) {
            case LONG -> new BigDecimal(text);
            case DOUBLE -> Double.valueOf(text);
            case BOOLEAN -> Boolean.valueOf(text);
            case TIMESTAMP, TIMESTAMP_NS -> Instant.parse(text + 'Z');
            case SYMBOL, VARCHAR -> unescaped(text);
            case JSON, UUID, DOUBLE_ARRAY, LONG_ARRAY, BINARY ->
                    throw new AssertionError("PostgreSQL has no kind like it [type=" + type + ']');
        };
    }

    private static String unescaped(final String text) {
        return ESCAPE.matcher(text).replaceAll((final MatchResult code) -> switch (code.group(1)) {
            case "n" -> "\n";
            case "t" -> "\t";
            case "p" -> "|";
            default -> "\\\\";
        });
    }

    /// A line of the file of answers.
    ///
    /// @param group what the statement is about
    /// @param statement the statement, escaped as in the file
    /// @param ordered whether the statement orders its rows
    /// @param kinds the kinds of the columns, or `error`
    /// @param rows a row each, or the SQLSTATE
    private record Answer(String group, String statement, boolean ordered, List<String> kinds, List<String> rows) {

        static Answer of(final String... fields) {
            return new Answer(fields[0], fields[1], fields[2].equals("ordered"), List.of(fields[3].split("\\|")),
                    List.of(fields).subList(4, fields.length));
        }

        boolean isError() {
            return kinds.equals(List.of("error"));
        }
    }
}

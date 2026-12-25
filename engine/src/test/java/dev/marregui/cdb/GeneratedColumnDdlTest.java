package dev.marregui.cdb;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The statements that declare a generated column, what they accept and refuse, and how `SHOW CREATE TABLE` gives them
/// back.
class GeneratedColumnDdlTest {

    private static final String ALLOWED = "allowed=one lookup with constant steps in a JSON column of the table: ->, "
            + "->>, json_extract or json_extract_json, alone or in a CAST to the column's type]";
    private static final String BY_DAY = ") TIMESTAMP(ts) PARTITION BY DAY";

    @TempDir
    private Path root;
    private Cdb cdb;

    @BeforeEach
    void open() {
        cdb = Cdb.open(root);
        cdb.run("CREATE TABLE t (ts TIMESTAMP, doc JSON, other JSON, name VARCHAR, "
                + "v LONG GENERATED ALWAYS AS (doc ->> 'v') STORED" + BY_DAY);
    }

    @AfterEach
    void close() {
        cdb.close();
    }

    /// `SHOW CREATE TABLE` gives a statement that creates the same table, every sample column and column option
    /// included, and that shows the same again.
    @Test
    void showCreateTableCreatesTheSameTable() {
        GeneratedSamples.create(cdb, "samples", "TIMESTAMP(ts) PARTITION BY DAY TTL 3 DAYS DEDUP UPSERT KEYS(ts, s1)");
        cdb.run("ALTER TABLE samples ADD COLUMN tag SYMBOL CAPACITY 512 NOCACHE INDEX CAPACITY 128 "
                + "GENERATED ALWAYS AS (doc -> 'a' -> 1 ->> 'x.y') STORED");
        final String shown = cdb.run("SHOW CREATE TABLE samples").getText(0, 0);
        assertThat(shown).contains("GENERATED ALWAYS AS (json_extract(doc, '$.v')) STORED")
                .contains("GENERATED ALWAYS AS (json_extract_json(doc, '$.a')) STORED");
        cdb.run(shown.replace("samples", "again"));
        assertThat(cdb.run("SHOW CREATE TABLE again").getText(0, 0)).isEqualTo(shown.replace("samples", "again"));
        for (final String table : List.of("samples", "again")) {
            cdb.run("INSERT INTO " + table + " (ts, doc) VALUES (1, "
                    + "'{\"v\":\"é\",\"odd ''name\":2,\"a\":[1,{\"v\":3,\"x.y\":\"last\"}]}')");
        }
        for (final String column : List.of("tag", "s1", "v4", "l2", "j4")) {
            assertThat(GeneratedSamples.values(cdb.run("SELECT " + column + " FROM again"))).as(column)
                    .isEqualTo(GeneratedSamples.values(cdb.run("SELECT " + column + " FROM samples")))
                    .doesNotContainNull();
        }
    }

    /// Names that read as names only in quotes have them in `SHOW CREATE TABLE`, wherever it writes them, and its
    /// statement creates the same table.
    @ParameterizedTest
    @ValueSource(strings = {"my doc", "select", "Order", "a\"b", "a.b", "x-y", "9a", "a'b", "a)b", "$a", "null"})
    void showCreateTableQuotesNames(final String name) {
        final String quoted = '"' + name.replace("\"", "\"\"") + '"';
        final String stamp = "\"" + name.replace("\"", "\"\"") + " ts\"";
        cdb.run("CREATE TABLE q (" + stamp + " TIMESTAMP, " + quoted + " JSON, k LONG GENERATED ALWAYS AS (" + quoted
                + " ->> 'k') STORED) TIMESTAMP(" + stamp + ") PARTITION BY DAY DEDUP UPSERT KEYS(" + stamp + ", k)");
        assertRecreated("q");
    }

    /// Words of the grammar that are not reserved stay as they are, and read back as names at any place.
    @ParameterizedTest
    @ValueSource(strings = {"index", "timestamp", "schema", "generated", "stored", "cache", "capacity", "partition",
            "dedup", "key", "cast", "json", "json_extract", "ttl", "desc", "Value", "año", "_x", "a$1"})
    void showCreateTableLeavesOtherNames(final String name) {
        cdb.run("CREATE TABLE q (ts TIMESTAMP, \"" + name + "\" JSON, k LONG GENERATED ALWAYS AS (\"" + name
                + "\" ->> 'k') STORED) TIMESTAMP(ts) PARTITION BY DAY");
        assertThat(cdb.run("SHOW CREATE TABLE q").getText(0, 0)).doesNotContain("\"");
        assertRecreated("q");
    }

    // the statement SHOW CREATE TABLE prints creates, once the table is gone, a table it prints the same for
    private void assertRecreated(final String table) {
        final String shown = cdb.run("SHOW CREATE TABLE " + table).getText(0, 0);
        cdb.run("DROP TABLE " + table);
        cdb.run(shown);
        assertThat(cdb.run("SHOW CREATE TABLE " + table).getText(0, 0)).isEqualTo(shown);
    }

    /// The clause in any case; a document declared after the columns that read it; `ADD COLUMN IF NOT EXISTS` over the
    /// same lookup, written another way, changes nothing and over another one is refused.
    @Test
    void acceptedForms() {
        cdb.run("create table c (ts timestamp, a symbol generated always as (DOC ->> 'a') stored, doc json) "
                + "timestamp(ts) partition by day");
        cdb.run("INSERT INTO c (ts, doc) VALUES (1, '{\"a\":\"x\"}')");
        assertThat(cdb.run("SELECT * FROM c").columnCount()).isEqualTo(3);
        assertThat(cdb.run("SELECT a FROM c").getText(0, 0)).isEqualTo("x");
        cdb.run("ALTER TABLE t ADD COLUMN IF NOT EXISTS v LONG GENERATED ALWAYS AS (json_extract(doc, '$.v')) STORED");
        cdb.run("ALTER TABLE t ADD COLUMN IF NOT EXISTS v LONG");
        assertRefused("ALTER TABLE t ADD COLUMN IF NOT EXISTS v LONG GENERATED ALWAYS AS (doc ->> 'w') STORED",
                "cannot add existing column generated another way [table=t, column=v]");
    }

    /// Any expression but one lookup with constant steps is refused, saying what is allowed, by CREATE and by ALTER.
    @ParameterizedTest
    @ValueSource(strings = {"1", "doc", "ts", "upper(doc ->> 'a')", "doc ->> name", "json_extract(doc, name)",
            "(doc ->> 'a') || 'x'", "coalesce(doc ->> 'a', 'b')", "json_length(doc, '$.a')", "doc ->> 'a' ->> 'b'",
            "'{}' ->> 'a'", "json_object('a', 1) ->> 'a'", "CAST(CAST(doc ->> 'a' AS LONG) AS VARCHAR)",
            "doc ->> 1.5", "now()"})
    void otherExpressionsAreRefused(final String expression) {
        final String column = "g VARCHAR GENERATED ALWAYS AS (" + expression + ") STORED";
        final String message = "cannot generate column by this expression [column=g, " + ALLOWED;
        assertRefused("ALTER TABLE t ADD COLUMN " + column, message);
        assertRefused("CREATE TABLE n (ts TIMESTAMP, doc JSON, name VARCHAR, " + column + BY_DAY, message);
        assertThat(cdb.run("SELECT * FROM t").columnCount()).isEqualTo(5);
    }

    /// A lookup in a column that is missing, not JSON or generated itself, a cast to another type, one no query has and
    /// an index that names nothing are refused, naming the column.
    @Test
    void otherSourcesAndTypesAreRefused() {
        assertRefusedLookup("LONG", "gone ->> 'a'",
                "cannot find source of generated column [column=g, source=gone]");
        assertRefusedLookup("LONG", "g ->> 'a'", "cannot find source of generated column [column=g, source=g]");
        assertRefusedLookup("LONG", "name ->> 'a'",
                "cannot generate column from a column other than JSON [column=g, source=name, type=VARCHAR]");
        assertRefusedLookup("LONG", "(doc ->> 'a')::DOUBLE",
                "cannot generate column by a cast to another type [column=g, type=LONG, cast=DOUBLE]");
        assertRefusedLookup("UUID", "doc -> 'a'", "cannot cast between types [type=JSON, target=UUID]");
        assertRefusedLookup("LONG", "doc -> 'a' ->> -1",
                "cannot generate column by an index that names no element [column=g]");
    }

    /// A column generated from a generated one, a generated designated timestamp and a generated column with a schema
    /// are refused.
    @Test
    void otherColumnsAreRefused() {
        cdb.run("ALTER TABLE t ADD COLUMN part JSON GENERATED ALWAYS AS (doc -> 'part') STORED");
        assertRefused("ALTER TABLE t ADD COLUMN g LONG GENERATED ALWAYS AS (part ->> 'a') STORED",
                "cannot generate column from a generated column [column=g, source=part]");
        assertRefused("CREATE TABLE n (ts TIMESTAMP GENERATED ALWAYS AS (doc ->> 'ts') STORED, doc JSON" + BY_DAY,
                "cannot designate a generated column [column=ts]");
        assertThatThrownBy(() -> cdb.run("ALTER TABLE t ADD COLUMN g JSON SCHEMA ({\"type\":\"object\"}) "
                + "GENERATED ALWAYS AS (doc -> 'g') STORED")).isInstanceOf(CdbException.class)
                .hasMessageContaining("cannot give a generated column a JSON schema");
        assertRefused("ALTER TABLE t ALTER COLUMN part SET SCHEMA ({\"type\":\"object\"})",
                "cannot change schema of a generated column [table=t, column=part]");
    }

    /// The clause needs all its words.
    @ParameterizedTest
    @ValueSource(strings = {"GENERATED", "GENERATED AS (doc ->> 'a') STORED", "GENERATED ALWAYS (doc ->> 'a') STORED",
            "GENERATED ALWAYS AS doc ->> 'a' STORED", "GENERATED ALWAYS AS (doc ->> 'a')",
            "GENERATED ALWAYS AS (doc ->> 'a') VIRTUAL", "GENERATED ALWAYS AS () STORED"})
    void anIncompleteClauseIsRefused(final String clause) {
        assertThatThrownBy(() -> cdb.run("ALTER TABLE t ADD COLUMN g LONG " + clause))
                .isInstanceOf(CdbException.class);
        assertThat(cdb.run("SELECT * FROM t").columnCount()).isEqualTo(5);
    }

    /// SQL refuses a value for a generated column by name, and a row without a column list has one value for each other
    /// column.
    @Test
    void valuesAreRefused() {
        assertRefused("INSERT INTO t (ts, v) VALUES (1, 2)", "cannot insert into generated column [table=t, column=v]");
        assertRefused("INSERT INTO t (ts, v) SELECT ts, v FROM t",
                "cannot insert into generated column [table=t, column=v]");
        assertThatThrownBy(() -> cdb.run("INSERT INTO t VALUES (1, '{}', '{}', 'x', 3)"))
                .isInstanceOf(CdbException.class);
        cdb.run("INSERT INTO t VALUES (1, '{\"v\":9}', '{}', 'x')");
        assertRefused("UPDATE t SET v = 5", "cannot update generated column [table=t, column=v]");
        assertRefused("UPDATE t SET doc = '{}', v = 5", "cannot update generated column [table=t, column=v]");
        assertThat(cdb.run("SELECT v FROM t").getLong(0, 0)).isEqualTo(9L);
    }

    /// The document stays while a generated column reads it, and goes once that column went; a document a
    /// deduplication key is generated from keeps its values.
    @Test
    void theDocumentStaysWhileRead() {
        assertRefused("ALTER TABLE t DROP COLUMN doc",
                "cannot drop a column a generated column reads [table=t, column=doc, generated=v]");
        cdb.run("ALTER TABLE t DROP COLUMN other");
        cdb.run("ALTER TABLE t DROP COLUMN v");
        cdb.run("ALTER TABLE t DROP COLUMN doc");
        cdb.run("CREATE TABLE k (ts TIMESTAMP, doc JSON, k SYMBOL GENERATED ALWAYS AS (doc ->> 'k') STORED"
                + BY_DAY + " DEDUP UPSERT KEYS(ts, k)");
        assertRefused("UPDATE k SET doc = '{}'",
                "cannot update column a deduplication key is generated from [table=k, column=doc, key=k]");
    }

    /// With a partition detached, a generated column cannot be added, as its document cannot be updated; the table is
    /// left as it was, and takes the column once the partition is back.
    @Test
    void aDetachedPartitionRefusesTheColumn() {
        cdb.run("INSERT INTO t (ts, doc) VALUES (1, '{\"w\":1}'), (86400000000, '{\"w\":2}')");
        cdb.run("ALTER TABLE t DETACH PARTITION LIST '1970-01-01'");
        final String add = "ALTER TABLE t ADD COLUMN w LONG GENERATED ALWAYS AS (doc ->> 'w') STORED";
        assertRefused(add, "cannot add generated column with detached partitions [table=t, column=w]");
        assertThat(cdb.run("SELECT * FROM t").columnCount()).isEqualTo(5);
        cdb.run("ALTER TABLE t ATTACH PARTITION LIST '1970-01-01'");
        cdb.run(add);
        assertThat(GeneratedSamples.values(cdb.run("SELECT w FROM t ORDER BY ts"))).containsExactly(1L, 2L);
    }

    private void assertRefusedLookup(final String type, final String expression, final String message) {
        assertRefused("ALTER TABLE t ADD COLUMN g " + type + " GENERATED ALWAYS AS (" + expression + ") STORED",
                message);
    }

    private void assertRefused(final String sql, final String message) {
        assertThatThrownBy(() -> cdb.run(sql)).as(sql).isInstanceOf(CdbException.class).hasMessage(message);
    }
}

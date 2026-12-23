package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;

import static dev.marregui.cdb.internal.exec.SqlRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// PostgreSQL's `information_schema.columns`, which a PostgreSQL client reads to learn a schema in one query.
/// - one row per column of every table, tables in name order, columns in table order from 1, in catalogue `cdb` and
///   schema `public`, every column nullable and without a default
/// - `data_type` is PostgreSQL's name for the type the wire sends the column as
/// - the query a schema loader sends runs: a filter on the schema, the columns it names, an order by two columns
/// - another schema-qualified name is not a table
class InformationSchemaColumnsTest {

    @TempDir
    private Path root;

    /// Two tables, every cdb type among their columns, listed with PostgreSQL's type names.
    @Test
    void listsEveryColumnOfEveryTableWithPostgresTypeNames() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE b (ts TIMESTAMP, s SYMBOL, \"Mixed Case\" VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("CREATE TABLE a (ts TIMESTAMP, n LONG, d DOUBLE, ok BOOLEAN, j JSON) TIMESTAMP(ts)");
            assertThat(rows(cdb.run("SELECT * FROM information_schema.columns"))).containsExactly(
                    "cdb|public|a|ts|1||YES|timestamp without time zone",
                    "cdb|public|a|n|2||YES|bigint",
                    "cdb|public|a|d|3||YES|double precision",
                    "cdb|public|a|ok|4||YES|boolean",
                    "cdb|public|a|j|5||YES|json",
                    "cdb|public|b|ts|1||YES|timestamp without time zone",
                    "cdb|public|b|s|2||YES|character varying",
                    "cdb|public|b|Mixed Case|3||YES|character varying"
            );
        }
    }

    /// The statement comando's schema loader sends answers the table's columns in order.
    @Test
    void answersASchemaLoadersQuery() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, v DOUBLE) TIMESTAMP(ts)");
            assertThat(rows(cdb.run("SELECT table_name, column_name, data_type FROM information_schema.columns "
                    + "WHERE table_schema NOT IN ('pg_catalog', 'information_schema') "
                    + "ORDER BY table_name, ordinal_position"))).containsExactly(
                    "t|ts|timestamp without time zone",
                    "t|v|double precision"
            );
            assertThat(rows(cdb.run("SELECT columns.column_name FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE columns.table_name = 't' AND ordinal_position = 2"))).containsExactly("v");
        }
    }

    /// A table whose quoted name is `information_schema.columns` is a table: a quoted or string name reads its rows,
    /// and only the unquoted qualified name reads the view.
    @Test
    void aQuotedNameWithTheViewsTextIsATable() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE \"information_schema.columns\" (ts TIMESTAMP, v LONG) TIMESTAMP(ts)");
            cdb.run("INSERT INTO \"information_schema.columns\" VALUES ('2026-12-17T00:00:00.000000Z', 42)");
            assertThat(rows(cdb.run("SELECT v FROM \"information_schema.columns\""))).containsExactly("42");
            assertThat(rows(cdb.run("SELECT v FROM 'information_schema.columns'"))).containsExactly("42");
            assertThat(rows(cdb.run("SELECT column_name FROM information_schema.columns")))
                    .containsExactly("ts", "v");
        }
    }

    /// A schema-qualified name other than `information_schema.columns` is refused as a table that does not exist.
    @Test
    void anotherQualifiedNameIsNoTable() {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThatThrownBy(() -> cdb.run("SELECT * FROM information_schema.tables"))
                    .isInstanceOf(CdbException.class)
                    .hasMessage("cannot find table [table=information_schema.tables]");
        }
    }
}

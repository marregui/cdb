package dev.marregui.cdb.internal.sql;

import java.util.List;

import dev.marregui.cdb.internal.store.schema.PartitionAction;

/**
 * The parse tree of one statement, as written: names unresolved, types unchecked. Identifiers keep the case they were
 * written in, without their double quotes; keywords and function names are lower case. A field that can be absent is
 * null, a list that can be absent is empty. {@code pos} is the offset in the SQL text the node starts at.
 */
public sealed interface Ast {

    /** A statement {@link Parser#parse} returns. */
    sealed interface Statement extends Ast permits Query, CreateTable, Update, Show, Insert,
            AlterTable, SetCompression, DropTable, Truncate, DropPartition, Delete, Explain, DropColumn, RenameColumn,
            SetJsonSchema, Backup, CreateView, DropView, AlterView, RefreshView {
    }

    /** A query: a select, a set operation, or a {@code WITH}. */
    sealed interface QueryBody extends Ast permits Select, SetOp, With {
    }

    /** Something a query reads from. */
    sealed interface From extends Ast permits TableName, TableFunction, Subquery, Join, AsOfJoin {
    }

    /** An expression. */
    sealed interface Expr extends Ast permits Literal, Ident, Star, Unary, Binary, Call, Cast, Case, In, Between,
            IsNull,
            Like, ScalarQuery {
        int pos();
    }

    /** {@code SELECT …} or any query as a statement. */
    record Query(QueryBody body) implements Statement {
    }

    record Select(
            boolean distinct,
            List<SelectItem> items,
            From from,
            Expr where,
            LatestOn latestOn,
            SampleBy sampleBy,
            List<Expr> groupBy,
            Expr having,
            List<OrderItem> orderBy,
            Limit limit,
            int pos
    ) implements QueryBody {
    }

    /** {@code op} is {@code union}, {@code union all}, {@code except} or {@code intersect}. */
    record SetOp(String op, QueryBody left, QueryBody right, List<OrderItem> orderBy, Limit limit, int pos)
            implements QueryBody {
    }

    record With(List<Cte> ctes, QueryBody body) implements QueryBody {
    }

    record Cte(String name, QueryBody body) {
    }

    /** One output column; {@code alias} null when not given. */
    record SelectItem(Expr expr, String alias) {
    }

    record TableName(String name, String alias, int pos) implements From {
    }

    /**
     * {@code tables()}, {@code table_columns('t')}, {@code long_sequence(10)}; {@code columns} those
     * {@code json_each(x COLUMNS(…))} names, empty when it names none.
     */
    record TableFunction(String name, List<Expr> args, List<EachColumn> columns, String alias, int pos)
            implements From {
    }

    /** One column of {@code json_each(x COLUMNS(name TYPE, …))}, its type as written, upper case. */
    record EachColumn(String name, String type, int pos) {
    }

    record Subquery(QueryBody body, String alias, int pos) implements From {
    }

    /** {@code kind} is {@code inner}, {@code left}, {@code cross}; {@code on} null for a cross join. */
    record Join(From left, From right, String kind, Expr on, int pos) implements From {
    }

    /** A time join with optional column names or an equality condition; a negative tolerance means unlimited. */
    record AsOfJoin(
            AsOfInput left,
            AsOfInput right,
            List<String> names,
            Expr on,
            long toleranceMicros,
            int pos
    ) implements From {
    }

    /** A FROM item and its optional explicit timestamp designation. */
    record AsOfInput(From from, String timestamp) {
    }

    /** {@code LATEST ON ts PARTITION BY a, b}. */
    record LatestOn(String timestamp, List<String> partitionBy) {
    }

    /** {@code SAMPLE BY 1h [FILL(…)] [ALIGN TO CALENDAR]}: {@code unit} one of n, U, T, s, m, h, d, M, y. */
    record SampleBy(long count, String unit, List<String> fill, boolean alignToCalendar) {
    }

    /** {@code x [ASC|DESC] [NULLS FIRST|LAST]}. */
    record OrderItem(Expr expr, boolean descending, boolean nullsFirst) {

        /** An item that does not say where its NULLs go: last ascending, first descending. */
        public OrderItem(final Expr expr, final boolean descending) {
            this(expr, descending, descending);
        }
    }

    /**
     * {@code LIMIT n} has {@code hi} null; {@code LIMIT a, b} both. A negative {@code n} counts from the end.
     * {@code LIMIT ALL}, and {@code OFFSET m} alone, have {@code lo} null; without {@code OFFSET}, {@code offset} is.
     */
    record Limit(Expr lo, Expr hi, Expr offset) {

        /** A limit without {@code OFFSET}. */
        public Limit(final Expr lo, final Expr hi) {
            this(lo, hi, null);
        }
    }

    /**
     * One column of {@code CREATE TABLE}: its name and type as written, upper case ({@code SYMBOL}, {@code INT}), and a
     * SYMBOL's options as written: {@code CAPACITY n} ({@code capacity}, -1 when absent), {@code NOCACHE}
     * ({@code noCache}), {@code INDEX} ({@code index}) and its {@code CAPACITY n} ({@code indexCapacity}, -1 when
     * absent). {@code generated} is the expression of {@code GENERATED ALWAYS AS (…) STORED}, null when absent.
     */
    record ColumnSpec(
            String name,
            String type,
            long capacity,
            boolean noCache,
            boolean index,
            long indexCapacity,
            String schema,
            boolean pending,
            Expr generated
    ) {

        public ColumnSpec(
                final String name,
                final String type,
                final long capacity,
                final boolean noCache,
                final boolean index,
                final long indexCapacity
        ) {
            this(name, type, capacity, noCache, index, indexCapacity, null, false, null);
        }

        /** A column written without options. */
        public ColumnSpec(final String name, final String type) {
            this(name, type, -1, false, false, -1);
        }

        ColumnSpec withGenerated(final Expr value) {
            return new ColumnSpec(name, type, capacity, noCache, index, indexCapacity, schema, pending, value);
        }
    }

    /**
     * {@code CREATE TABLE [IF NOT EXISTS] t (…) [TIMESTAMP(ts)] [PARTITION BY DAY] [TTL n UNIT] [WAL|BYPASS WAL]
     * [DEDUP UPSERT KEYS(…)]}, {@code COMPRESSION ON|OFF} after the TTL; {@code ttl} as written ({@code 30 DAYS}) or
     * null; other clauses ({@code CAPACITY}, {@code WAL}) are read and dropped.
     */
    record CreateTable(
            String name,
            boolean ifNotExists,
            List<ColumnSpec> columns,
            String timestamp,
            String partitionBy,
            String ttl,
            boolean compression,
            List<String> dedupKeys,
            int pos
    ) implements Statement {

        /** A table written without compression. */
        public CreateTable(final String name, final boolean ifNotExists, final List<ColumnSpec> columns,
                final String timestamp, final String partitionBy, final String ttl, final List<String> dedupKeys,
                final int pos) {
            this(name, ifNotExists, columns, timestamp, partitionBy, ttl, false, dedupKeys, pos);
        }
    }

    record Assignment(String column, Expr value) {
    }

    record Update(String table, List<Assignment> assignments, Expr where, int pos) implements Statement {
    }

    /**
     * {@code INSERT INTO t [(c, …)] VALUES (…)[, (…)]} or {@code INSERT INTO t [(c, …)] SELECT …}: {@code columns}
     * empty when not listed (every column, in table order); exactly one of {@code rows} and {@code query} is set.
     * {@code replaced} is the condition of {@code REPLACE WHERE}, null without it.
     */
    record Insert(String table, List<String> columns, Expr replaced, List<List<Expr>> rows, QueryBody query, int pos)
            implements Statement {
    }

    record AddColumn(ColumnSpec column, boolean ifNotExists) {
    }

    /**
     * {@code ALTER TABLE t ADD [COLUMN] [IF NOT EXISTS] c type[, …]} ({@code ttl} null) or
     * {@code ALTER TABLE t SET TTL n UNIT} ({@code addColumns} empty, {@code ttl} as written).
     */
    record AlterTable(String table, List<AddColumn> addColumns, String ttl, int pos) implements Statement {
    }

    /** {@code ALTER TABLE t SET COMPRESSION ON|OFF}. */
    record SetCompression(String table, boolean on, int pos) implements Statement {
    }

    /**
     * SET checks history at commit, SET_PENDING ({@code FOR NEW WRITES}) checks new writes, VALIDATE checks history
     * against the pending schema, and DROP removes it.
     */
    enum JsonSchemaAction {
        SET, SET_PENDING, VALIDATE, DROP
    }

    /** {@code ALTER TABLE t ALTER COLUMN c} with a JSON schema action. {@code schema} is null for VALIDATE and DROP. */
    record SetJsonSchema(String table, String column, JsonSchemaAction action, String schema, int pos)
            implements Statement {
    }

    /** {@code DROP TABLE [IF EXISTS] t}. */
    record DropTable(String table, boolean ifExists, int pos) implements Statement {
    }

    /** {@code TRUNCATE TABLE t}. */
    record Truncate(String table, int pos) implements Statement {
    }

    /**
     * {@code ALTER TABLE t DROP PARTITION LIST 'p'[, 'q']} ({@code names} the partition names as written, {@code where}
     * null) or {@code ALTER TABLE t DROP PARTITION WHERE <predicate on the designated timestamp>} ({@code names}
     * empty). Attach, detach, detached drop, compress and decompress use the same list form.
     */
    record DropPartition(String table, List<String> names, Expr where, int pos, PartitionAction action)
            implements Statement {

        public DropPartition(final String table, final List<String> names, final Expr where, final int pos) {
            this(table, names, where, pos, PartitionAction.DROP);
        }
    }

    /** {@code DELETE FROM t [WHERE …]}: {@code where} null deletes every row. */
    record Delete(String table, Expr where, int pos) implements Statement {
    }

    /** {@code EXPLAIN <statement>}. */
    record Explain(Statement statement, int pos) implements Statement {
    }

    /** {@code ALTER TABLE t DROP COLUMN [IF EXISTS] c}. */
    record DropColumn(String table, String column, boolean ifExists, int pos) implements Statement {
    }

    /** {@code ALTER TABLE t RENAME COLUMN c TO d}. */
    record RenameColumn(String table, String from, String to, int pos) implements Statement {
    }

    /** {@code BACKUP TO 'folder'}: every table, into a folder that does not exist yet. */
    record Backup(String folder, int pos) implements Statement {
    }

    /**
     * The {@code REFRESH} clause of a materialised view: {@code kind} is {@code on read}, {@code on commit},
     * {@code on close} or {@code every}. {@code micros} is the period of {@code every} and the {@code DELAY} of
     * {@code on close}, 0 without one and for the others.
     */
    record Refresh(String kind, long micros, int pos) {
    }

    /**
     * {@code CREATE MATERIALIZED VIEW [IF NOT EXISTS] v [REFRESH …] [FULL REFRESH] [PARTITION BY DAY] AS <query>}:
     * {@code refresh} null when absent, which means {@code on read}; {@code partitionBy} upper case, null when absent;
     * {@code fullRefresh} when every change recomputes all of it; {@code queryText} the query as written, from its
     * first token to its last, the comments between them included.
     */
    record CreateView(
            String name,
            boolean ifNotExists,
            Refresh refresh,
            boolean fullRefresh,
            String partitionBy,
            QueryBody query,
            String queryText,
            int pos
    ) implements Statement {
    }

    /** {@code DROP MATERIALIZED VIEW [IF EXISTS] v}, {@code pos} that of {@code DROP}. */
    record DropView(String name, boolean ifExists, int pos) implements Statement {
    }

    /** {@code ALTER MATERIALIZED VIEW v SET REFRESH …}. */
    record AlterView(String name, Refresh refresh, int pos) implements Statement {
    }

    /**
     * {@code REFRESH MATERIALIZED VIEW v [RANGE <from> TO <to> | FULL]}: the output between {@code from} and
     * {@code to}, both null without a range; {@code full} for all of it; neither for what the inputs' changes touched.
     */
    record RefreshView(String name, Expr from, Expr to, boolean full, int pos) implements Statement {
    }

    /**
     * {@code SHOW TABLES} has {@code table} null; {@code SHOW COLUMNS FROM t}, {@code SHOW CREATE TABLE t},
     * {@code SHOW PARTITIONS FROM t} ({@code what} {@code partitions}), {@code SHOW WAL [FROM t]} ({@code what}
     * {@code wal}, {@code table} null for every table), {@code SHOW STORAGE} ({@code what} {@code storage}).
     */
    record Show(String what, String table, int pos) implements Statement {
    }

    /** A Long, Double, Boolean, String or JsonLiteral; null for {@code NULL}. */
    record Literal(Object value, int pos) implements Expr {
    }

    /** Inline JSON as written, with its outer whitespace and any SQL prefix left out. */
    record JsonLiteral(String text) {

        /** The literal as SQL spells it: a container as written, a scalar after {@code JSON: }. */
        public String sql() {
            return text.charAt(0) == '{' || text.charAt(0) == '[' ? text : "JSON: " + text;
        }

        @Override
        public String toString() {
            return sql();
        }
    }

    /** {@code a} or {@code t.a}. */
    record Ident(List<String> parts, int pos) implements Expr {
    }

    /** {@code *} or {@code t.*}; {@code qualifier} null for {@code *}. */
    record Star(String qualifier, int pos) implements Expr {
    }

    /** {@code -}, {@code not}. */
    record Unary(String op, Expr operand, int pos) implements Expr {
    }

    /**
     * {@code + - * / % || -> ->> = != <> < <= > >= and or}; {@code <>} is written {@code !=}. {@code distinct_from} and
     * {@code not_distinct_from} are {@code IS [NOT] DISTINCT FROM}, and {@code IS [NOT] TRUE}, {@code FALSE} and
     * {@code UNKNOWN} with that constant of type BOOLEAN to the right, NULL for {@code UNKNOWN}.
     */
    record Binary(String op, Expr left, Expr right, int pos) implements Expr {
    }

    /**
     * A function call; {@code count(*)} has {@code star} and no args; {@code over} non-null for a window function.
     */
    record Call(String name, List<Expr> args, boolean distinct, boolean star, Over over, int pos) implements Expr {
    }

    record Over(List<Expr> partitionBy, List<OrderItem> orderBy) {
    }

    /** {@code CAST(x AS T)} and {@code x::T}; {@code type} upper case. */
    record Cast(Expr operand, String type, int pos) implements Expr {
    }

    /** {@code CASE [operand] WHEN … THEN … [ELSE …] END}. */
    record Case(Expr operand, List<When> whens, Expr otherwise, int pos) implements Expr {
    }

    record When(Expr condition, Expr value) {
    }

    /**
     * {@code x [NOT] IN (a, b)} or {@code x IN (SELECT …)} ({@code query} non-null with its tokens in
     * {@code queryText}, {@code values} empty).
     */
    record In(Expr operand, List<Expr> values, QueryBody query, String queryText, boolean not, int pos)
            implements Expr {

        /** The form with a list of values. */
        public In(final Expr operand, final List<Expr> values, final boolean not, final int pos) {
            this(operand, values, null, null, not, pos);
        }
    }

    record Between(Expr operand, Expr low, Expr high, boolean not, int pos) implements Expr {
    }

    record IsNull(Expr operand, boolean not, int pos) implements Expr {
    }

    /** {@code [NOT] LIKE} or {@code ILIKE}. */
    record Like(Expr operand, Expr pattern, boolean not, boolean caseInsensitive, int pos) implements Expr {
    }

    /** {@code (SELECT …)} as a value; {@code text} its tokens as written, a space between two. */
    record ScalarQuery(QueryBody body, String text, int pos) implements Expr {
    }
}

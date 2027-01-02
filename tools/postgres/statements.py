"""The statements cdb and PostgreSQL are asked alike: a fixed list, and random ones from a seed.

A statement is a template. {long}, {double}, {text}, {symbol}, {bool} and {time} stand for the name a database has for
the type, {partitions} for the end of a CREATE TABLE, {numbers} for the rows 1 to MANY in a column x. In a statement of
several parts, "; " stands between two, and the last part's rows are the answer. To add a statement, add it to
corpus() under its group and make the answers anew (answers.py).
"""

import random
from pathlib import Path

# two frames of a scan (65,536 rows each) and a part of a third, so the parallel operators have work to share
MANY = 140_000
CDB = {"long": "LONG", "double": "DOUBLE", "text": "VARCHAR", "symbol": "SYMBOL", "bool": "BOOLEAN",
       "time": "TIMESTAMP", "partitions": " TIMESTAMP(ts) PARTITION BY DAY", "numbers": f"long_sequence({MANY})"}
POSTGRES = {"long": "bigint", "double": "double precision", "text": "text", "symbol": "text", "bool": "boolean",
            "time": "timestamp", "partitions": "", "numbers": f"generate_series(1, {MANY}) AS g(x)"}
GUIDE = Path(__file__).resolve().parent / "guide.sql"

COLUMNS = "id {long}, k {long}, j {long}, d {double}, e {double}, s {text}, u {text}, b {bool}, c {bool}, ts {time}"
ROWS = """(1, 1, 1, 1.5, 1.5, 'a', 'a', true, true, '2026-06-01T00:00:00Z'),
(2, 2, 3, 2.5, -1, 'b', 'a', false, true, '2026-06-01T01:00:00Z'),
(3, NULL, 2, NULL, 2.5, NULL, 'b', NULL, false, '2026-06-01T02:00:00Z'),
(4, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, '2026-06-02T00:00:00Z'),
(5, 3, NULL, 0, NULL, '', NULL, true, NULL, '2026-06-02T01:00:00Z'),
(6, 2, 2, -3.5, 0, 'B', 'b', false, false, NULL),
(7, -4, 7, 100, 100, 'a%', 'xyz', true, false, '2026-06-03T00:00:00Z'),
(8, 1, 2, 2.5, 3, 'abc', 'c', NULL, true, '2026-06-03T00:00:00Z')"""
MANY_ROWS = ("SELECT x, CASE WHEN x % 7 = 0 THEN NULL ELSE x % 1000 END, "
             "CASE WHEN x % 5 = 0 THEN NULL ELSE x % 11 END, "
             "CASE WHEN x % 3 = 0 THEN NULL ELSE (x % 101) * 0.5 END, "
             "CASE WHEN x % 13 = 0 THEN NULL ELSE 'g' || (x % 17)::{text} END, "
             "CASE WHEN x % 4 = 0 THEN NULL ELSE x % 4 = 1 END FROM {numbers}")


def named(statement: str, names: dict[str, str]) -> str:
    """The statement with the names of one database."""
    for key, name in names.items():
        statement = statement.replace("{" + key + "}", name)
    return statement


def guide() -> tuple[list[str], list[str]]:
    """The guide's statements: those that make its tables, and its queries."""
    lines = [line for line in GUIDE.read_text(encoding="utf-8").splitlines() if not line.startswith("-- ")]
    statements = [part.strip() for part in "\n".join(lines).replace(";\n", ";\0").rstrip(";").split(";\0")]
    return ([s for s in statements if s.startswith(("CREATE", "INSERT"))],
            [s for s in statements if not s.startswith(("CREATE", "INSERT"))])


def setup() -> list[str]:
    """The statements that make the tables of corpus()."""
    return [f"CREATE TABLE t ({COLUMNS})", "INSERT INTO t VALUES " + ROWS, f"CREATE TABLE w ({COLUMNS})",
            "CREATE TABLE many (id {long}, k {long}, j {long}, d {double}, s {text}, b {bool})",
            "INSERT INTO many " + MANY_ROWS, *guide()[0]]


def conditions() -> list[str]:
    """Each comparison, with a NULL in a column, in the constant and in a list."""
    out = []
    for left, right, constant in (("k", "j", "2"), ("d", "e", "2.5"), ("s", "u", "'a'"), ("b", "c", "true"),
                                  ("ts", "ts", "'2026-06-02T00:00:00Z'")):
        for op in ("=", "<>", "<", "<=", ">", ">="):
            out += [f"{left} {op} {right}", f"{left} {op} {constant}", f"{left} {op} NULL"]
        out += [f"{left} IN ({constant}, NULL)", f"{left} NOT IN ({constant}, NULL)", f"{left} NOT IN ({constant})",
                f"{left} IS DISTINCT FROM {right}", f"{left} IS NOT DISTINCT FROM {constant}"]
    return [*out, "k BETWEEN 1 AND 2", "k NOT BETWEEN 1 AND 2", "k BETWEEN j AND 3", "k NOT BETWEEN j AND 1",
            "k BETWEEN 3 AND 1", "k NOT BETWEEN NULL AND 1", "s LIKE 'a%'", "s NOT LIKE 'a%'", "s LIKE ''", "s LIKE u",
            "s NOT ILIKE 'B'", "s LIKE NULL"]


def corpus() -> list[tuple[str, str]]:
    """The fixed statements, each once and with its group."""
    groups: dict[str, str] = {}

    def add(group: str, *statements: str) -> None:
        for text in statements:
            groups.setdefault(text, group)

    predicates = []
    for left, right, constant in (("k", "j", "2"), ("d", "e", "2.5"), ("k", "d", "1.5"), ("s", "u", "'a'"),
                                  ("b", "c", "true"), ("ts", "ts", "'2026-06-02T00:00:00Z'")):
        for op in ("=", "<>", "<", "<=", ">", ">="):
            predicates += [f"{left} {op} {right}", f"{left} {op} {constant}", f"{constant} {op} {left}",
                           f"{left} {op} NULL"]
        predicates += [f"{left} IN ({constant}, NULL)", f"{left} NOT IN ({constant}, NULL)",
                       f"{left} IN ({constant})", f"{left} NOT IN ({constant})", f"{left} IN ({right}, {constant})",
                       f"{left} IS NULL", f"{left} IS NOT NULL", f"{left} IS DISTINCT FROM {right}",
                       f"{left} IS NOT DISTINCT FROM {right}", f"{left} IS DISTINCT FROM {constant}"]
    predicates += ["k BETWEEN 1 AND 2", "k NOT BETWEEN 1 AND 2", "k BETWEEN 3 AND 1", "k BETWEEN NULL AND 2",
                   "k NOT BETWEEN NULL AND 1", "k BETWEEN j AND 3", "d BETWEEN 0 AND 2.5", "d NOT BETWEEN 0 AND 2.5",
                   "s BETWEEN 'a' AND 'b'", "s NOT BETWEEN 'a' AND 'b'", "k BETWEEN SYMMETRIC 3 AND 1",
                   "ts BETWEEN '2026-06-01T01:00:00Z' AND '2026-06-02T00:00:00Z'",
                   "ts NOT BETWEEN '2026-06-01T01:00:00Z' AND '2026-06-02T00:00:00Z'",
                   "s LIKE 'a%'", "s NOT LIKE 'a%'", "s LIKE ''", "s NOT LIKE ''", "s LIKE NULL", "s NOT LIKE NULL",
                   "s ILIKE 'b'", "s NOT ILIKE 'b'", "s LIKE u", "s LIKE 'a\\%'", "s LIKE 'a!%' ESCAPE '!'",
                   "k IN (SELECT j FROM t)", "k NOT IN (SELECT j FROM t)",
                   "k NOT IN (SELECT j FROM t WHERE j IS NOT NULL)", "s IN (SELECT u FROM t)",
                   "s NOT IN (SELECT u FROM t)", "s NOT IN (SELECT u FROM t WHERE u IS NOT NULL)",
                   "d NOT IN (SELECT e FROM t)", "k NOT IN (SELECT j FROM t WHERE false)",
                   "k IN (SELECT j FROM t WHERE false)", "b", "NOT b", "b AND c", "b OR c", "NOT (b AND c)",
                   "b IS TRUE", "b IS NOT TRUE", "b IS FALSE", "b IS UNKNOWN", "NULL", "k = 1 OR k <> 1",
                   "NOT (k = 1 AND d > 1)", "NOT (k = 1 OR d > 1)", "k + j > 3", "NOT (k + j > 3)", "s || u = 'aa'",
                   "length(s) <> 1", "k % 2 = 0", "k % 2 <> 0", "(k = 1) = (d > 1)", "(k = 1) IS NULL",
                   "(k = 1) IS NOT NULL", "coalesce(k = 1, true)", "k > 1 AND NULL", "k > 1 OR NULL", "1 = 1", "1 <> 1",
                   "EXISTS (SELECT 1 FROM t)", "k = ANY (SELECT j FROM t)", "k = (SELECT max(j) FROM t)",
                   "k <> (SELECT max(j) FROM t WHERE false)", "(k, j) = (1, 1)", "(k, j) IN ((1, 1), (2, 2))"]
    for text in predicates:
        add("where", f"SELECT id FROM t WHERE {text} ORDER BY id")
        add("negated", f"SELECT id FROM t WHERE NOT ({text}) ORDER BY id")
        add("value", f"SELECT id, {text} AS x FROM t ORDER BY id")
    for text in ("a.k = b.j", "a.k <> b.j", "a.k < b.j", "a.s = b.u", "a.d = b.e", "a.b = b.c", "a.ts = b.ts",
                 "a.k = b.j AND a.s = b.u", "a.k = b.j AND b.d > 1", "a.k = b.j OR a.s = b.u", "a.k = b.d",
                 "a.k IS NOT DISTINCT FROM b.j"):
        add("join", f"SELECT a.id, b.id AS o FROM t a JOIN t b ON {text} ORDER BY a.id, b.id",
            f"SELECT a.id, b.id AS o FROM t a LEFT JOIN t b ON {text} ORDER BY a.id, coalesce(b.id, 0)",
            f"SELECT a.id, count(*) AS n FROM t a JOIN t b ON {text} GROUP BY a.id ORDER BY a.id")
    add("join", "SELECT a.id, b.id AS o FROM t a RIGHT JOIN t b ON a.k = b.j ORDER BY b.id, coalesce(a.id, 0)",
        "SELECT a.id, b.id AS o FROM t a FULL JOIN t b ON a.k = b.j ORDER BY coalesce(a.id, 0), coalesce(b.id, 0)",
        "SELECT a.id, b.id AS o FROM t a, t b WHERE a.k = b.j ORDER BY a.id, b.id",
        "SELECT id FROM t a JOIN (SELECT j AS k FROM t) b USING (k) ORDER BY id")
    for column in ("k", "d", "s", "b", "ts"):
        for tail in ("", " DESC", " NULLS FIRST", " NULLS LAST", " DESC NULLS LAST", " DESC NULLS FIRST"):
            add("order", f"SELECT id FROM t ORDER BY {column}{tail}, id",
                f"SELECT id FROM t ORDER BY {column}{tail}, id LIMIT 3")
        add("order", f"SELECT {column} FROM t GROUP BY {column} ORDER BY {column}",
            f"SELECT DISTINCT {column} FROM t ORDER BY {column} DESC",
            f"SELECT {column}, count(*) AS n FROM t GROUP BY {column} ORDER BY n DESC, {column}")
        for function in ("row_number()", "rank()", "dense_rank()", "lag(id)", "lead(id)", "first_value(id)",
                         "count(*)", "sum(id)"):
            for tail in ("", " DESC"):
                add("window", f"SELECT id, {function} OVER (ORDER BY {column}{tail}, id) AS w FROM t ORDER BY id")
        add("window", f"SELECT id, count(*) OVER (PARTITION BY {column}) AS w FROM t ORDER BY id")
    add("limit", "SELECT id FROM t ORDER BY id LIMIT 2 OFFSET 1", "SELECT id FROM t ORDER BY id OFFSET 6",
        "SELECT id FROM t ORDER BY id OFFSET 2 LIMIT 3", "SELECT id FROM t ORDER BY id LIMIT 0",
        "SELECT id FROM t ORDER BY id LIMIT ALL", "SELECT id FROM t ORDER BY id FETCH FIRST 2 ROWS ONLY",
        "SELECT id FROM t ORDER BY id LIMIT NULL", "SELECT id FROM t ORDER BY id LIMIT 2 OFFSET 100",
        "SELECT id FROM t ORDER BY id LIMIT 1 + 1")
    for text in ("9223372036854775807 + 1", "9223372036854775807 * 2", "-9223372036854775807 - 2",
                 "k * 9223372036854775807", "k + 9223372036854775807", "-k", "k / 2", "k / 0", "k % 0", "-7 / 2",
                 "-7 % 3", "7.0 / 2", "1 / 3.0", "d / 0", "abs(k)", "abs(-9223372036854775807)", "round(2.5)",
                 "round(-2.5)", "round(3.5)", "round(d)", "floor(d)", "ceil(d)", "sqrt(4)", "sqrt(-1)", "power(2, 10)",
                 "ln(1)", "exp(0)", "sign(d)", "trunc(d)", "greatest(k, j)", "least(k, j)", "nullif(k, 2)",
                 "nullif(s, 'a')", "coalesce(k, j, 0)", "mod(7, 3)", "k & 1", "k | 1", "1 << 3", "2 ^ 3", "1e3", "1e",
        "0x10", "0X1f", "0x1_F", "-0x10", "0o17", "0b101", "0x1G", "1_000", ".5", "5.", "round(2.5::{double})",
        "round(-2.5::{double} + 1)"):
        add("number", f"SELECT id, {text} AS x FROM t ORDER BY id")
    for text in ("s || 'x'", "'x' || NULL", "s || u", "s || k", "k || s", "concat(s, 'x')", "concat(s, NULL, u)",
                 "length(s)", "length('')", "upper(s)", "lower(s)", "trim('  a ')", "ltrim('  a ')", "rtrim('  a ')",
                 "left('abc', 2)", "right('abc', 2)", "substring('abcdef', 2, 3)", "substr('abcdef', 2)",
                 "replace('aba', 'a', 'x')", "strpos('abc', 'c')", "position('c' in 'abc')",
                 "split_part('a,b,c', ',', 2)", "starts_with(s, 'a')", "reverse('abc')", "lpad('a', 3, 'x')",
                 "repeat('ab', 2)", "'it''s'", "E'a\\nb'", "char_length('é')", "initcap('ab cd')", "s < u",
                 "s COLLATE \"C\" < 'b'", "substring('abc' from 2 for 1)", "concat_ws('-', s, u)", "md5('a')",
        "ascii('a')", "chr(65)", "s ~ 'a'", "regexp_replace('abc', 'b', 'x')"):
        add("text", f"SELECT id, {text} AS x FROM t ORDER BY id")
    casts = [("3.9", "long"), ("3.5", "long"), ("2.5", "long"), ("-2.5", "long"), ("-3.9", "long"),
             ("2.5::{double}", "long"), ("-2.5::{double}", "long"), ("2.5::{double} + 1", "long"),
             ("CASE WHEN id > 0 THEN 2.5::{double} ELSE 1 END", "long"), ("'2.5'::{double}", "long"), ("'12'", "long"),
             ("' 12 '", "long"), ("'x'", "long"), ("'3.9'", "long"), ("''", "long"), ("'1.5'", "double"),
             ("'x'", "double"), ("'NaN'", "double"), ("'inf'", "double"),
             ("'1f'", "double"), ("'1D'", "double"), ("d", "long"), ("k", "double"),
             ("true", "long"), ("0", "bool"), ("2", "bool"), ("'true'", "bool"), ("'t'", "bool"), ("'yes'", "bool"),
             ("'on'", "bool"), ("'x'", "bool"), ("b", "text"), ("k", "text"), ("d", "text"), ("1e20", "text"),
             ("1.0", "text"), ("100.0::{double}", "text"), ("ts", "text"), ("'2026-06-01'", "time"), ("'x'", "time"),
             ("1e19", "long"), ("s", "text"), ("'9223372036854775808'", "long")]
    for value, kind in casts:
        add("cast", f"SELECT CAST({value} AS {{{kind}}}) AS x FROM t WHERE id < 7 ORDER BY id",
            f"SELECT ({value})::{{{kind}}} AS x FROM t WHERE id < 7 ORDER BY id")
    for name in ("bigint", "int8", "int", "integer", "smallint", "double precision", "float8", "real", "float", "text",
                 "varchar", "varchar(10)", "char(3)", "boolean", "bool", "numeric", "decimal"):
        value = "true" if name.startswith("bool") else "12"
        add("type name", f"SELECT CAST('{value}' AS {name}) AS x", f"SELECT '{value}'::{name} AS x")
    add("type name", "SELECT CAST('2026-06-01' AS timestamp) AS x", "SELECT TIMESTAMP '2026-06-01' AS x",
        "SELECT CAST('2026-06-01' AS timestamp without time zone) AS x", "SELECT DATE '2026-06-01' AS x")
    for text in ("count(*)", "count(k)", "count(b)", "sum(k)", "sum(d)", "avg(k)", "avg(d)", "min(k)", "max(k)",
                 "min(s)", "max(s)", "min(d)", "max(d)", "min(ts)", "max(ts)", "count(DISTINCT k)", "count(DISTINCT s)",
                 "sum(DISTINCT k)", "stddev(d)", "stddev_samp(d)", "stddev_pop(d)", "variance(d)", "var_pop(d)",
                 "bool_and(b)", "bool_or(b)", "string_agg(s, ',' ORDER BY id)", "sum(k) FILTER (WHERE j > 1)",
                 "count(*) FILTER (WHERE k > 1)", "sum(k * 9223372036854775807)",
                 "sum(CASE WHEN k > 1 THEN 1 ELSE 0 END)", "max(b::int)", "sum(k) / count(*)", "corr(k, j)", "min(b)"):
        add("aggregate", f"SELECT {text} AS x FROM t", f"SELECT {text} AS x FROM t WHERE false",
            f"SELECT u, {text} AS x FROM t GROUP BY u ORDER BY u")
    add("aggregate", "SELECT u, count(*) AS n FROM t GROUP BY u HAVING max(k) <> 2 ORDER BY u",
        "SELECT u, count(*) AS n FROM t GROUP BY u HAVING NOT (max(k) > 1) ORDER BY u",
        "SELECT u, sum(k) AS n FROM t GROUP BY 1 ORDER BY 1", "SELECT u, k FROM t GROUP BY u ORDER BY u",
        "SELECT count(*) AS n FROM t HAVING count(*) > 100", "SELECT count(*) AS n FROM t GROUP BY 'z'",
        "SELECT u FROM t GROUP BY u, k HAVING k > 1 ORDER BY u", "SELECT sum(count(*)) AS n FROM t")
    for text in ("CASE WHEN k > 1 THEN 'x' ELSE 'y' END", "CASE k WHEN 1 THEN 'x' WHEN NULL THEN 'n' ELSE 'y' END",
                 "CASE WHEN k <> 2 THEN 1 END", "CASE WHEN b THEN 1 WHEN NOT b THEN 0 END",
                 "CASE s WHEN 'a' THEN 1 ELSE 2 END", "CASE WHEN k = 1 THEN 1 ELSE 2.5 END",
        "CASE WHEN NULL THEN 1 ELSE 2 END"):
        add("case", f"SELECT id, {text} AS x FROM t ORDER BY id")
    add("set", "SELECT k FROM t UNION SELECT j FROM t ORDER BY k",
        "SELECT k FROM t INTERSECT SELECT j FROM t ORDER BY k", "SELECT k FROM t EXCEPT SELECT j FROM t ORDER BY k",
        "SELECT k FROM t UNION ALL SELECT j FROM t ORDER BY k",
        "SELECT k FROM t INTERSECT ALL SELECT j FROM t ORDER BY k",
        "SELECT k FROM t EXCEPT ALL SELECT j FROM t ORDER BY k", "SELECT s FROM t UNION SELECT u FROM t ORDER BY s",
        "SELECT k FROM t UNION SELECT d FROM t ORDER BY 1", "SELECT t.k FROM t UNION SELECT j FROM t ORDER BY t.k",
        "VALUES (1, 'a'), (2, 'b')", "SELECT * FROM (VALUES (1), (2)) v(x) ORDER BY x")
    for text in ("extract(year FROM ts)", "date_trunc('hour', ts)", "date_trunc('day', ts)", "ts + interval '1 hour'",
                 "ts - ts", "extract(hour FROM ts)", "extract(epoch FROM ts)", "ts::date", "CAST(ts AS date)",
                 "ts::date = '2026-06-01'", "ts::date >= '2026-06-02'", "ts::date > '2026-06-01'",
                 "ts::date <= '2026-06-01'", "ts::date < '2026-06-02'", "'2026-06-02' > ts::date",
                 "ts::date <> '2026-06-01'",
                 "'2026-06-01T07:00:00Z'::date", "'1969-12-31T23:00:00Z'::date", "NULL::date",
                 "to_char(ts, 'YYYY-MM-DD')",
                 "ts > '2026-06-01'", "ts = '2026-06-02'", "date_part('hour', ts)", "ts + 1"):
        add("time", f"SELECT id, {text} AS x FROM t ORDER BY id")
    add("window", "SELECT id, sum(k) OVER (ORDER BY id) AS w FROM t ORDER BY id",
        "SELECT id, avg(d) OVER (ORDER BY id ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) AS w FROM t ORDER BY id",
        "SELECT id, sum(k) OVER (ORDER BY u) AS w FROM t ORDER BY id",
        "SELECT id, last_value(u) OVER (ORDER BY u DESC) AS w FROM t ORDER BY id",
        "SELECT id, count(*) OVER (PARTITION BY b ORDER BY k) AS w FROM t ORDER BY id",
        "SELECT id, sum(j) OVER (PARTITION BY u ORDER BY k NULLS FIRST, b) AS w FROM t ORDER BY id",
        "SELECT id, max(s) OVER (ORDER BY b DESC NULLS LAST) AS w FROM t ORDER BY id",
        "SELECT id, avg(j) OVER (ORDER BY ts) AS w FROM t ORDER BY id",
        "SELECT id, lag(k, 1, 0) OVER (ORDER BY id) AS w FROM t ORDER BY id",
        "SELECT id, lag(k, 1, 1.5) OVER (ORDER BY id) AS w FROM t ORDER BY id",
        "SELECT id, lag(k, 2) OVER (ORDER BY id) AS w FROM t ORDER BY id",
        "SELECT id, min(k) OVER (ORDER BY id) AS w FROM t ORDER BY id",
        "SELECT id, ntile(3) OVER (ORDER BY id) AS w FROM t ORDER BY id",
        "SELECT id, percent_rank() OVER (ORDER BY id) AS w FROM t ORDER BY id",
        "SELECT id, sum(k) OVER w AS x FROM t WINDOW w AS (ORDER BY id) ORDER BY id")
    add("grammar", "SELECT 1", "SELECT 1 AS \"X\"", "SELECT id x FROM t ORDER BY id", "SELECT t.* FROM t ORDER BY id",
        "SELECT DISTINCT ON (u) u, id FROM t ORDER BY u, id", "SELECT ALL id FROM t ORDER BY id", "TABLE cities",
        "SELECT (SELECT max(k) FROM t) AS x", "SELECT (SELECT k FROM t WHERE false) AS x",
        "SELECT (SELECT k FROM t) AS x", "WITH q AS (SELECT k FROM t) SELECT count(*) AS n FROM q",
        "WITH q(z) AS (SELECT k FROM t) SELECT max(z) AS n FROM q",
        "SELECT id FROM t WHERE k = 1 -- a comment\n ORDER BY id", "SELECT /* c */ 1 AS x",
        "SELECT ID FROM T ORDER BY Id", "SELECT \"id\" FROM \"t\" ORDER BY 1", "SELECT 'a' 'b' AS x",
        "SELECT id FROM t ORDER BY -id", "SELECT NULL AS x", "SELECT true AS x",
        "SELECT x.id FROM (SELECT id FROM t) AS x ORDER BY x.id", "SELECT 1 WHERE false",
        "SELECT id AS k FROM t ORDER BY k", "SELECT -k AS id FROM t ORDER BY id", "SELECT nosuch FROM t",
        "SELECT 1 FROM nosuch", "SELECT generate_series(1, 3) AS x", "SELECT * FROM generate_series(1, 3) AS g(x)")
    for text in conditions():
        add("case", f"SELECT id, CASE WHEN {text} THEN 1 WHEN NOT ({text}) THEN 0 ELSE 2 END AS x FROM t ORDER BY id")
        add("subquery", f"SELECT id FROM t WHERE id IN (SELECT id FROM t WHERE {text}) ORDER BY id",
            f"SELECT id FROM t WHERE id NOT IN (SELECT id FROM t WHERE NOT ({text})) ORDER BY id",
            f"SELECT count(*) AS n, sum(q.id) AS x FROM (SELECT id FROM t WHERE {text}) q")
        # each takes some 8 ms, and both find their rows as a SELECT does: a type is asked of one of them
        if not text.startswith(("s ", "ts ", "b ")):
            add("update", "TRUNCATE TABLE w; INSERT INTO w SELECT * FROM t; "
                          f"UPDATE w SET j = -1 WHERE {text}; SELECT id, j FROM w ORDER BY id")
        else:
            add("delete", "TRUNCATE TABLE w; INSERT INTO w SELECT * FROM t; "
                          f"DELETE FROM w WHERE {text}; SELECT id FROM w ORDER BY id")
    for left, right, constant in (("max(k)", "max(j)", "2"), ("min(d)", "min(e)", "2.5"), ("max(s)", "max(u)", "'a'"),
                                  ("min(ts)", "max(ts)", "'2026-06-02T00:00:00Z'")):
        tests = [f"{left} {op} {other}" for op in ("=", "<>", "<", "<=", ">", ">=")
                 for other in (right, constant, "NULL")]
        tests += [f"{left} IN ({constant}, NULL)", f"{left} NOT IN ({constant}, NULL)",
                  f"{left} BETWEEN {constant} AND {right}", f"{left} IS DISTINCT FROM {right}", f"{left} IS NULL"]
        for text in tests:
            add("having", f"SELECT id FROM t GROUP BY id HAVING {text} ORDER BY id",
                f"SELECT id FROM t GROUP BY id HAVING NOT ({text}) ORDER BY id")
    add("having", "SELECT k FROM t GROUP BY k HAVING k <> 2 ORDER BY k",
        "SELECT u, count(*) AS n FROM t GROUP BY u HAVING u LIKE '%' ORDER BY u",
        "SELECT u, count(*) AS n FROM t GROUP BY u HAVING NOT (u = 'a') ORDER BY u")
    for text in ("b.k = 1", "b.k <> 1", "NOT (b.k = 1)", "b.k > a.k", "b.id IS NULL", "b.id IS NOT NULL", "b.k IS NULL",
                 "b.k IN (1, NULL)", "b.k NOT IN (1, 7)", "b.s LIKE 'a%'", "b.s NOT LIKE 'a%'", "b.b", "NOT b.b",
                 "b.k IS DISTINCT FROM 1", "coalesce(b.k, 1) = 1", "b.k = 1 OR b.id IS NULL", "b.d BETWEEN 0 AND 3",
                 "b.ts < a.ts", "length(b.s) <> 1"):
        add("left join", f"SELECT a.id, b.id AS o FROM t a LEFT JOIN t b ON a.k = b.j WHERE {text} "
                         "ORDER BY a.id, coalesce(b.id, 0)")
    for one, two in (("k", "j"), ("d", "s"), ("s", "k"), ("b", "ts"), ("u", "d"), ("ts", "b")):
        for first, second in (("", ""), (" DESC", ""), ("", " DESC"), (" DESC", " DESC"), (" NULLS FIRST", ""),
                              ("", " NULLS FIRST"), (" DESC NULLS LAST", " NULLS FIRST")):
            add("two keys", f"SELECT id FROM t ORDER BY {one}{first}, {two}{second}, id",
                f"SELECT {one}, {two}, count(*) AS n FROM t GROUP BY {one}, {two} ORDER BY {one}{first}, {two}{second}")
    for function in ("row_number()", "count(*)", "count(k)", "sum(k)", "avg(d)", "min(s)", "max(ts)", "lag(k)",
                     "lead(d)", "first_value(s)", "last_value(id)"):
        for column in ("k", "u", "b"):
            add("partition", f"SELECT id, {function} OVER (PARTITION BY {column} ORDER BY id) AS w FROM t ORDER BY id")
    for text in ("k = 7", "k <> 7", "NOT (k = 7)", "k > 990", "k IN (1, NULL)", "k NOT IN (1, 2)", "k BETWEEN 5 AND 9",
                 "k BETWEEN 9 AND 5", "d > 50", "d <> 1.5", "s = 'g3'", "s <> 'g3'", "s LIKE 'g1%'",
                 "s NOT LIKE 'g1%'", "b", "NOT b", "k = j", "k <> j", "k < j", "k IS NULL AND j IS NULL",
        "k = 7 OR d < 1", "length(s) <> 2"):
        add("many rows", f"SELECT count(*) AS n, min(id) AS low, max(id) AS high, sum(k) AS x FROM many WHERE {text}",
            f"SELECT id, k, d, s FROM many WHERE {text} ORDER BY id LIMIT 3")
    for column in ("k", "j", "d", "s", "b"):
        for tail in ("", " DESC", " NULLS FIRST", " DESC NULLS LAST"):
            add("many rows", f"SELECT id, {column} FROM many ORDER BY {column}{tail}, id LIMIT 4")
        add("many rows",
            f"SELECT {column}, count(*) AS n, sum(d) AS x FROM many GROUP BY {column} ORDER BY {column} LIMIT 5",
            f"SELECT {column}, count(*) AS n, max(k) AS x FROM many GROUP BY {column} ORDER BY {column} DESC LIMIT 5",
            f"SELECT count(DISTINCT {column}) AS n, count({column}) AS m FROM many",
            f"SELECT a.id, count(*) AS n FROM t a JOIN many b ON a.{column} = b.{column} GROUP BY a.id ORDER BY a.id",
            f"SELECT a.id, count(b.id) AS n FROM t a LEFT JOIN many b ON a.{column} = b.{column} GROUP BY a.id "
            "ORDER BY a.id",
            f"SELECT count(*) AS n, count(w) AS m, max(w) AS x FROM (SELECT lag(id) OVER (PARTITION BY {column} "
            "ORDER BY id) AS w FROM many) q")
    add("guide", *guide()[1])
    return [(group, text) for text, group in groups.items()]


class Generator:
    """Random statements over the table r, where every column has a NULL and every place may hold one.

    The forms are those whose answers the two databases give alike: no division, no number near a type's range, and no
    function one of them lacks.
    """

    ROWS = 40
    KINDS = {"long": ("k", "j"), "double": ("d", "e"), "text": ("s", "u"), "bool": ("b", "c"), "time": ("ts", "tu")}
    TEXTS = ("", "a", "b", "B", "ab", "a%", "a_b", "abc")
    PATTERNS = ("", "%", "a%", "%b", "_", "a_%", "ab", "%B%")
    OPS = ("=", "<>", "<", "<=", ">", ">=")

    def __init__(self, seed: int) -> None:
        self.random = random.Random(seed)

    def setup(self) -> list[str]:
        """The table r and its rows."""
        rows = ["(" + ", ".join([str(i), *(self.constant(kind) for kind in self.KINDS for _ in range(2))]) + ")"
                for i in range(1, self.ROWS + 1)]
        columns = ", ".join(f"{name} {{{kind}}}" for kind, names in self.KINDS.items() for name in names)
        return [f"CREATE TABLE r (id {{long}}, {columns})", "INSERT INTO r VALUES " + ",\n".join(rows)]

    def statements(self, count: int) -> list[tuple[str, str]]:
        """So many statements, every shape in turn."""
        shapes = (self.filtered, self.valued, self.cased, self.grouped, self.joined, self.sorted, self.combined,
                  self.windowed, self.listed)
        return [(f"random {shapes[i % len(shapes)].__name__}", shapes[i % len(shapes)]()) for i in range(count)]

    def one(self, *choices: str) -> str:
        """One of the choices."""
        return self.random.choice(choices)

    def kind(self) -> str:
        """A type."""
        return self.one(*self.KINDS)

    def constant(self, kind: str) -> str:
        """A constant of the type, NULL one time in four."""
        if self.random.random() < 0.25:
            return "NULL"
        return {"long": str(self.random.randint(-3, 5)), "double": str(self.random.randint(-6, 10) / 2),
                "text": f"'{self.one(*self.TEXTS)}'", "bool": self.one("true", "false"),
                "time": f"'2026-06-0{self.random.randint(1, 4)}T0{self.random.randint(0, 3)}:00:00Z'"}[kind]

    def typed(self, kind: str) -> str:
        """A constant that says its type where cdb takes a bare one as a text: in coalesce and CASE."""
        constant = self.constant(kind)
        return constant + "::{time}" if kind == "time" and constant != "NULL" else constant

    def column(self, kind: str, table: str = "") -> str:
        """A column of the type."""
        return table + self.one(*self.KINDS[kind])

    def value(self, kind: str, table: str = "") -> str:
        """An expression of the type that holds a column."""
        column = self.column(kind, table)
        other = self.one(self.column(kind, table), self.typed(kind))
        forms = [column, column, f"coalesce({column}, {other})"]
        if kind in ("long", "double"):
            forms += [f"({column} {self.one('+', '-', '*')} {other})", f"(-{column})", f"abs({column})"]
        if kind == "long":
            forms.append(f"length({self.column('text', table)})")
        if kind == "text":
            forms += [f"({column} || {other})", f"upper({column})", f"concat({column}, {self.column(kind, table)})"]
        return self.one(*forms)

    def condition(self, depth: int = 2, table: str = "") -> str:
        """A condition, with AND, OR and NOT down to the depth."""
        if depth and self.random.random() < 0.5:
            left, right = self.condition(depth - 1, table), self.condition(depth - 1, table)
            return self.one(f"({left} AND {right})", f"({left} OR {right})", f"(NOT {left})")
        kind = self.kind()
        left, no = self.value(kind, table), self.one("", "NOT ")
        right = self.one(self.column(kind, table), self.value(kind, table), self.constant(kind))
        low, high = self.constant(kind), self.one(self.column(kind, table), self.constant(kind))
        forms = [f"({left} {self.one(*self.OPS)} {right})", f"({self.constant(kind)} {self.one(*self.OPS)} {left})",
                 f"({left} {no}IN ({low}, {high}, {self.constant(kind)}))", f"({left} {no}BETWEEN {low} AND {high})",
                 f"({left} {no}BETWEEN SYMMETRIC {low} AND {high})", f"({left} IS {no}DISTINCT FROM {right})",
                 f"({left} IS {no}NULL)", f"({left} {self.one(*self.OPS)} {right})"]
        if kind == "text":
            pattern = self.one(*(f"'{text}'" for text in self.PATTERNS), "NULL")
            forms += [f"({left} {no}{self.one('LIKE', 'ILIKE')} {pattern})"] * 3
        if kind == "bool":
            forms.append(self.column(kind, table))
        return self.one(*forms)

    def order(self, names: tuple[str, ...]) -> str:
        """ORDER BY all the names, in any direction."""
        tails = ("", " ASC", " DESC", " NULLS FIRST", " NULLS LAST", " DESC NULLS FIRST", " DESC NULLS LAST")
        return " ORDER BY " + ", ".join(name + self.one(*tails) for name in names)

    def filtered(self) -> str:
        """WHERE."""
        return f"SELECT id FROM r WHERE {self.condition()} ORDER BY id"

    def valued(self) -> str:
        """A condition and a value, as columns."""
        return f"SELECT id, {self.condition()} AS x, {self.value(self.kind())} AS y FROM r ORDER BY id"

    def cased(self) -> str:
        """CASE, its conditions and its values."""
        kind = self.kind()
        return (f"SELECT id, CASE WHEN {self.condition(1)} THEN {self.value(kind)} WHEN {self.condition(1)} THEN "
                f"{self.typed(kind)} ELSE {self.column(kind)} END AS x FROM r ORDER BY id")

    def grouped(self) -> str:
        """GROUP BY with HAVING."""
        key, kind = self.column(self.kind()), self.one("long", "double", "text", "time")
        column = self.column(kind)
        test = self.one(f"max({column}) {self.one(*self.OPS)} {self.constant(kind)}",
                        f"min({column}) {self.one(*self.OPS)} max({self.column(kind)})",
                        f"max({column}) {self.one('', 'NOT ')}IN ({self.constant(kind)}, {self.constant(kind)})")
        return (f"SELECT {key}, count(*) AS n, count({column}) AS m, min({column}) AS low, "
                f"sum({self.column('double')}) AS x FROM r WHERE {self.condition(1)} GROUP BY {key} "
                f"HAVING {self.one('', 'NOT ')}({test}){self.order((key,))}")

    def joined(self) -> str:
        """JOIN and LEFT JOIN on equal columns, filtered on one side."""
        kind = self.kind()
        return (f"SELECT a.id, b.id AS o FROM r a {self.one('JOIN', 'LEFT JOIN')} r b ON {self.column(kind, 'a.')} = "
                f"{self.column(kind, 'b.')} WHERE {self.condition(1, self.one('a.', 'b.'))} AND a.id < 12 "
                "ORDER BY a.id, coalesce(b.id, 0)")

    def sorted(self) -> str:
        """Two sort keys, with and without a LIMIT."""
        keys = (self.column(self.kind()), self.column(self.kind()))
        return f"SELECT id FROM r WHERE {self.condition(1)}{self.order(keys)}, id{self.one('', ' LIMIT 7')}"

    def combined(self) -> str:
        """DISTINCT and the set operations."""
        kind = self.kind()
        one, two = self.column(kind), self.column(kind)
        return self.one(f"SELECT DISTINCT {one} FROM r WHERE {self.condition(1)}{self.order((one,))}",
                        f"SELECT {one} AS x FROM r WHERE {self.condition(1)} "
                        f"{self.one('UNION', 'INTERSECT', 'EXCEPT')} SELECT {two} AS x FROM r "
                        f"WHERE {self.condition(1)}{self.order(('x',))}")

    def windowed(self) -> str:
        """A window over a partition whose key may be NULL."""
        value = self.column(self.one("long", "double", "text", "time"))
        function = self.one("row_number()", "count(*)", f"count({value})", f"min({value})", f"max({value})",
                            f"lag({value})", f"lead({value})", f"first_value({value})", f"sum({self.column('long')})")
        by = self.order((self.column(self.kind()),))[1:]
        # the others take one of the rows that tie, and which one the order does not say
        last = self.one("", ", id") if function.startswith(("count", "min", "max", "sum")) else ", id"
        over = f"PARTITION BY {self.column(self.kind())} {by}{last}"
        return f"SELECT id, {function} OVER ({over}) AS w FROM r ORDER BY id"

    def listed(self) -> str:
        """IN and NOT IN over a subquery."""
        kind = self.kind()
        return (f"SELECT id FROM r WHERE {self.value(kind)} {self.one('', 'NOT ')}IN "
                f"(SELECT {self.column(kind)} FROM r WHERE {self.condition(1)}) ORDER BY id")

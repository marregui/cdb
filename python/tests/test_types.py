"""Every type of cdb read through `cdb_client`: random tables whose Arrow answer equals the JSON one of `/exec`, value
by value. The seed is printed; the environment variable CDB_PYTHON_SEED replays it."""

import base64
import json
import os
import random
import re
import time
import uuid
from datetime import UTC, datetime, timedelta

import pyarrow as pa
from conftest import Server

import cdb_client

ROWS = 3000
ROWS_PER_INSERT = 250
START = datetime(2024, 1, 1, tzinfo=UTC)
TYPES = {"ts": pa.timestamp("us", "UTC"), "n": pa.int64(), "d": pa.float64(), "b": pa.bool_(),
         "t": pa.timestamp("us", "UTC"), "ns": pa.timestamp("ns", "UTC"), "v": pa.string(), "s": pa.string(),
         "j": pa.json_(), "u": pa.uuid(), "bin": pa.binary(),
         "da": pa.list_(pa.float64()), "la": pa.list_(pa.int64())}
TIME = re.compile(r"(.{19})\.(\d+)Z")
TEXTS = ("", "a", "plain", "it''s", "\"quoted\"", "back\\slash", "tab\there", "line\nend", "grüß", "日本語",
         "\N{EARTH GLOBE EUROPE-AFRICA}", "x" * 300)


def literal(value: str) -> str:
    """`value`, whose quotes are doubled already, as a SQL text."""
    return f"'{value}'"


def array(chance: random.Random, elements: tuple[str, ...], kind: str) -> str:
    """Up to five of `elements` as an array of cdb's type `kind`."""
    return f"'[{','.join(chance.choices(elements, k=chance.randrange(6)))}]'::{kind}"


def random_row(chance: random.Random, number: int) -> str:
    """One row in the order of `TYPES`, each value but the first NULL one time in five."""
    nanos = chance.randrange(10**9)
    moment = (START + timedelta(seconds=chance.randrange(10**8))).strftime("%Y-%m-%dT%H:%M:%S")
    document = json.dumps({"k": chance.randrange(100), "l": [chance.random(), None, "é"]}, ensure_ascii=False)
    values = (
        str(chance.choice((0, 1, -1, 2**63 - 1, -(2**63) + 1, chance.randrange(-(2**62), 2**62)))),
        repr(chance.choice((0.0, -1.5, 1 / 3, chance.uniform(-1e6, 1e6), chance.random()))),
        chance.choice(("true", "false")),
        literal(f"{moment}.{nanos // 1000:06d}Z"),
        literal(f"{moment}.{nanos:09d}Z"),
        literal(chance.choice(TEXTS)),
        literal(f"symbol {chance.randrange(20)}"),
        literal(document),
        literal(str(uuid.UUID(int=chance.getrandbits(128)))),
        literal("\\x" + chance.randbytes(chance.choice((0, 1, 2, 3, 300))).hex()) + "::BINARY",
        array(chance, ("null", "0.0", "-1.5", repr(1 / 3), repr(chance.uniform(-1e6, 1e6))), "DOUBLE[]"),
        array(chance, ("null", "0", "-1", str(2**63 - 1), str(chance.randrange(2**62))), "LONG[]"),
    )
    at = (START + timedelta(minutes=number)).strftime("%Y-%m-%dT%H:%M:%S.%fZ")
    return f"({literal(at)}, " + ", ".join("null" if chance.random() < 0.2 else value for value in values) + ")"


def expected(value: object, kind: pa.DataType) -> object:
    """A value of `/exec`'s JSON as `plain` gives it."""
    if value is None:
        return None
    if pa.types.is_timestamp(kind):
        seconds, fraction = TIME.fullmatch(str(value)).groups()
        whole = int(datetime.fromisoformat(seconds + "+00:00").timestamp())
        assert len(fraction) == (6 if kind.unit == "us" else 9)
        return whole * 10**len(fraction) + int(fraction)
    if kind == pa.uuid():
        return uuid.UUID(str(value))
    if kind == pa.binary():
        return base64.b64decode(str(value), validate=True)
    return float(value) if kind == pa.float64() else value


def plain(column: pa.ChunkedArray) -> list[object]:
    """The values of a column; a timestamp's as its number, as `datetime` holds no nanoseconds."""
    return (column.cast(pa.int64()) if pa.types.is_timestamp(column.type) else column).to_pylist()


def assert_same(server: Server, sql: str, rows: int) -> pa.Table:
    """Both answers of `sql` hold the same columns and values, and `rows` rows."""
    table = cdb_client.connect(server.url).table(sql)
    table.validate(full=True)
    answer = server.execute(sql)
    assert table.num_rows == answer["count"] == rows
    assert table.column_names == [column["name"] for column in answer["columns"]]
    for index, field in enumerate(table.schema):
        assert plain(table.column(index)) == [expected(row[index], field.type) for row in answer["dataset"]], field
    return table


def test_random_tables_equal_the_json_answer(server: Server) -> None:
    seed = int(os.environ.get("CDB_PYTHON_SEED") or time.time_ns())
    print(f"test_types seed={seed}")
    chance = random.Random(seed)
    name = f"random_{chance.randrange(10**9)}"
    server.execute(f"CREATE TABLE {name} (ts TIMESTAMP, n LONG, d DOUBLE, b BOOLEAN, t TIMESTAMP, ns TIMESTAMP_NS,"
                   " v VARCHAR, s SYMBOL, j JSON, u UUID, bin BINARY, da DOUBLE[], la LONG[])"
                   " TIMESTAMP(ts) PARTITION BY DAY")
    for first in range(0, ROWS, ROWS_PER_INSERT):
        rows = ", ".join(random_row(chance, number) for number in range(first, first + ROWS_PER_INSERT))
        server.execute(f"INSERT INTO {name} VALUES {rows}")

    table = assert_same(server, f"SELECT * FROM {name}", ROWS)

    assert dict(zip(table.schema.names, table.schema.types, strict=True)) == TYPES
    # the designated timestamp alone has no NULL
    assert all(table.column(column).null_count > 0 for column in TYPES if column != "ts")
    assert set(table.column("b").to_pylist()) == {None, True, False}
    kept = sum(value is not None and value % 2 == 0 for value in table.column("n").to_pylist())
    assert_same(server, f"SELECT * FROM {name} WHERE n % 2 = 0", kept)
    groups = len({value for value in table.column("s").to_pylist()})
    assert_same(server, f"SELECT s, count() c, avg(d) a, min(v) v, max(ns) ns FROM {name} ORDER BY s", groups)
    assert_same(server, f"SELECT * FROM {name} WHERE n = 5 AND n = 6", 0)
    assert_same(server, f"SELECT u, bin, da, j, la, v FROM {name} ORDER BY ts DESC LIMIT 7", 7)


def test_a_null_boolean_is_none(server: Server) -> None:
    name = f"flags_{time.time_ns()}"
    server.execute(f"CREATE TABLE {name} (ts TIMESTAMP, n LONG, b BOOLEAN) TIMESTAMP(ts) PARTITION BY DAY")
    server.execute(f"INSERT INTO {name} VALUES (1, 1, true), (2, 2, null), (3, 3, false)")
    server.execute(f"INSERT INTO {name} (ts, n) VALUES (4, 4)")

    table = assert_same(server, f"SELECT n, b FROM {name}", 4)

    assert table.to_pydict() == {"n": [1, 2, 3, 4], "b": [True, None, False, None]}
    assert assert_same(server, f"SELECT n FROM {name} WHERE b IS NULL", 2).to_pydict() == {"n": [2, 4]}


def test_a_double_that_is_no_number_is_null(server: Server) -> None:
    table = cdb_client.connect(server.url).table("SELECT cast('NaN' AS double) d, cast(null AS double) e")

    table.validate(full=True)
    assert table.to_pydict() == {"d": [None], "e": [None]}

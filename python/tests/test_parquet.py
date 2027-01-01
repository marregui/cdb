"""Parquet files between cdb and the tools its users have: a file that pyarrow, DuckDB or Polars wrote is read through
cdb, and a day that cdb detached is read with each of them. Types and rows are compared, with a row of NULLs."""

import json
import uuid
from collections.abc import Callable, Iterator
from datetime import UTC, date, datetime, timedelta
from decimal import Decimal
from pathlib import Path

import duckdb
import polars as pl
import pyarrow as pa
import pyarrow.parquet as pq
import pytest
from conftest import Server, start

import cdb_client

DAY = datetime(2026, 11, 14, tzinfo=UTC)
TIMES = [DAY, DAY + timedelta(hours=1, microseconds=1), DAY + timedelta(hours=2)]
# nanoseconds since 1970: a datetime has no room for the last three digits
NANOS = [int(DAY.timestamp()) * 10**9 + 123_456_789, None, -1]
IDS = [uuid.UUID("123e4567-e89b-12d3-a456-426614174000"), None, uuid.UUID(int=2**128 - 1)]
DOCUMENTS = ['{"k":1}', None, '["é",null]']

# the columns of a table in cdb, each with its type as Arrow names it and the values of three rows
COLUMNS: dict[str, tuple[pa.DataType, list[object]]] = {
    "ts": (pa.timestamp("us", "UTC"), TIMES),
    "n": (pa.int64(), [2**63 - 1, None, -(2**63) + 1]),
    "d": (pa.float64(), [0.1, None, -1e300]),
    "b": (pa.bool_(), [True, None, False]),
    "v": (pa.string(), ["grüß", None, ""]),
    "ns": (pa.timestamp("ns", "UTC"), NANOS),
    "j": (pa.json_(), DOCUMENTS),
    "u": (pa.uuid(), IDS),
    "bin": (pa.binary(), [b"\x00\xff", None, b""]),
    "da": (pa.list_(pa.float64()), [[0.5, -1.5], None, []]),
    "la": (pa.list_(pa.int64()), [[2**62, -1], None, []]),
}
# types cdb does not have: the one each becomes, and its values there
WIDENED: dict[str, tuple[pa.DataType, pa.DataType, list[object], list[object]]] = {
    "i": (pa.int32(), pa.int64(), [-(2**31), None, 7], [-(2**31), None, 7]),
    "f": (pa.float32(), pa.float64(), [0.5, None, -2.0], [0.5, None, -2.0]),
    "day": (pa.date32(), pa.timestamp("us", "UTC"), [date(2026, 11, 14), None, date(1969, 12, 31)],
            [DAY, None, datetime(1969, 12, 31, tzinfo=UTC)]),
    "dec": (pa.decimal128(9, 2), pa.float64(), [Decimal("12.25"), None, Decimal("-0.50")], [12.25, None, -0.5]),
}


def plain(column: pa.ChunkedArray) -> list[object]:
    """The values of `column`, nanoseconds as whole numbers."""
    if pa.types.is_timestamp(column.type) and column.type.unit == "ns":
        return column.cast(pa.int64()).to_pylist()
    return column.to_pylist()


def documents(values: list[object]) -> list[object]:
    """JSON texts parsed: a tool may space them as it likes."""
    return [None if value is None else json.loads(value) for value in values]


def source() -> pa.Table:
    """Three rows of every column, as Arrow data for a tool to write."""
    kinds = {name: kind for name, (kind, _) in COLUMNS.items()} | {name: each[0] for name, each in WIDENED.items()}
    values = {name: each for name, (_, each) in COLUMNS.items()} | {name: each[2] for name, each in WIDENED.items()}
    return pa.table({name: pa.array(values[name], kind) for name, kind in kinds.items()})


def write_pyarrow(file: Path) -> None:
    """Writes every column with pyarrow."""
    pq.write_table(source(), file)


def write_duckdb(file: Path) -> None:
    """Writes every column with DuckDB, each with DuckDB's own type."""
    with duckdb.connect() as connection:
        connection.register("rows", source())
        connection.execute("COPY (SELECT * REPLACE (j::JSON AS j, u::UUID AS u) FROM rows)"
                           f" TO '{file}' (FORMAT parquet)")


def write_polars(file: Path) -> None:
    """Writes with Polars every column it has a type for: it has none for JSON and UUID."""
    pl.DataFrame(source().drop_columns(["j", "u"])).write_parquet(file)


@pytest.fixture(scope="module")
def server(tmp_path_factory: pytest.TempPathFactory) -> Iterator[Server]:
    """A server with a folder of files, and a day of table `t` detached to Parquet."""
    folder = tmp_path_factory.mktemp("parquet")
    (folder / "files").mkdir()
    running = start(folder, "--files-dir", str(folder / "files"))
    try:
        running.execute("CREATE TABLE t (ts TIMESTAMP, n LONG, d DOUBLE, b BOOLEAN, v VARCHAR, ns TIMESTAMP_NS, j JSON,"
                        " u UUID, bin BINARY, da DOUBLE[], la LONG[], s SYMBOL) TIMESTAMP(ts) PARTITION BY DAY")
        running.execute(
            "INSERT INTO t VALUES"
            " ('2026-11-14T00:00:00Z', 9223372036854775807, 0.1, true, 'grüß', '2026-11-14T00:00:00.123456789Z',"
            f" '{DOCUMENTS[0]}', '{IDS[0]}', '\\x00ff'::BINARY, '[0.5,-1.5]'::DOUBLE[],"
            " '[4611686018427387904,-1]'::LONG[], 'one'),"
            " ('2026-11-14T01:00:00.000001Z', null, null, null, null, null, null, null, null, null, null, null),"
            " ('2026-11-14T02:00:00Z', -9223372036854775807, -1e300, false, '', '1969-12-31T23:59:59.999999999Z',"
            f" '{DOCUMENTS[2]}', '{IDS[2]}', '\\x'::BINARY, '[]'::DOUBLE[], '[]'::LONG[], 'two'),"
            " ('2026-11-15T00:00:00Z', 1, 1.0, true, 'stays', null, null, null, null, null, null, null)")
        running.execute("ALTER TABLE t DETACH PARTITION LIST '2026-11-14' TO PARQUET")
        yield running
    finally:
        running.kill()


@pytest.mark.parametrize(("write", "missing"), [
    pytest.param(write_pyarrow, set(), id="pyarrow"),
    pytest.param(write_duckdb, set(), id="duckdb"),
    pytest.param(write_polars, {"j", "u"}, id="polars"),
])
def test_cdb_reads_the_file_of(server: Server, write: Callable[[Path], None], missing: set[str]) -> None:
    write(server.folder / "files" / f"{write.__name__}.parquet")

    table = cdb_client.connect(server.url).table(f"SELECT * FROM read_parquet('{write.__name__}.parquet')")

    expected = COLUMNS | {name: (kind, values) for name, (_, kind, _, values) in WIDENED.items()}
    expected = {name: each for name, each in expected.items() if name not in missing}
    assert table.column_names == list(expected)
    assert table.schema.types == [kind for kind, _ in expected.values()]
    for name, (_, values) in expected.items():
        rows = plain(table[name])
        if name == "j":
            rows, values = documents(rows), documents(values)
        assert rows == values, name


def read_pyarrow(file: Path) -> tuple[list[str], pa.Table]:
    """The types pyarrow gives the columns of `file`, and the rows."""
    table = pq.read_table(file)
    return [str(field.type) for field in table.schema], table


def read_duckdb(file: Path) -> tuple[list[str], pa.Table]:
    """The types DuckDB gives the columns of `file`, and the rows."""
    with duckdb.connect() as connection:
        connection.execute("SET TimeZone = 'UTC'")
        rows = connection.sql(f"SELECT * FROM read_parquet('{file}')")
        return [str(kind) for kind in rows.types], rows.to_arrow_table()


def read_polars(file: Path) -> tuple[list[str], pa.Table]:
    """The types Polars gives the columns of `file`, and the rows."""
    frame = pl.read_parquet(file)
    return [str(kind) for kind in frame.dtypes], frame.to_arrow()


def parsed(value: object) -> object:
    """A UUID that a tool gives as text or as its 16 bytes."""
    if isinstance(value, bytes):
        return uuid.UUID(bytes=value)
    return uuid.UUID(value) if isinstance(value, str) else value


# in the order of `COLUMNS`, and the symbol behind them; Polars has no type for JSON and UUID and gives their bytes
@pytest.mark.parametrize(("read", "types"), [
    pytest.param(read_pyarrow, [
        "timestamp[us, tz=UTC]", "int64", "double", "bool", "string", "timestamp[ns, tz=UTC]", "extension<arrow.json>",
        "extension<arrow.uuid>", "binary", "list<element: double>", "list<element: int64>", "string"], id="pyarrow"),
    pytest.param(read_duckdb, [
        "TIMESTAMP WITH TIME ZONE", "BIGINT", "DOUBLE", "BOOLEAN", "VARCHAR", "TIMESTAMPTZ_NS", "JSON", "UUID", "BLOB",
        "DOUBLE[]", "BIGINT[]", "VARCHAR"], id="duckdb"),
    pytest.param(read_polars, [
        "Datetime(time_unit='us', time_zone='UTC')", "Int64", "Float64", "Boolean", "String",
        "Datetime(time_unit='ns', time_zone='UTC')", "Binary", "Binary", "Binary", "List(Float64)", "List(Int64)",
        "String"], id="polars"),
])
def test_the_day_cdb_detached_is_read_by(server: Server, read: Callable[[Path], tuple[list[str], pa.Table]],
                                         types: list[str]) -> None:
    files = list((server.folder / "data" / "t").glob("2026-11-14.*/data.parquet"))
    assert len(files) == 1

    found, table = read(files[0])

    expected = {name: values for name, (_, values) in COLUMNS.items()} | {"s": ["one", None, "two"]}
    assert table.column_names == list(expected)
    assert found == types
    for name, values in expected.items():
        rows = plain(table[name])
        if name == "u":
            rows = [parsed(value) for value in rows]
        elif name == "j":
            rows, values = documents(rows), documents(values)
        assert rows == values, name

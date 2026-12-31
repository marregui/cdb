# cdb from Python

![A query's rows travel from cdb to Python as Arrow batches, one page at a time, and pandas, Polars and DuckDB read them](images/python-batches.svg)

## In one paragraph

This page is for people who analyse cdb's data in a notebook or a script. The package `cdb_client` runs a query and
hands you the rows as Apache Arrow data, which pandas, Polars and DuckDB read as they are. You can take a result whole,
or batch by batch, so that a result larger than your computer's memory is no trouble. You need Python 3.13 or newer, a
running cdb ([cdb §2](cdb.md#2-run-it)) and one of its secrets.

> **Learn: columns and batches.** A notebook adds up a column of numbers fastest when they lie side by side in memory.
> Apache Arrow is an agreed way to lay columns out like that, so one program can hand them to another without
> rewriting each value. A long result is cut into batches: a few rows of every column at a time. You work on one batch,
> drop it and take the next, like reading a book page by page without tearing it out whole. cdb sends its answer as
> such batches while the query still runs.

## 1. Install it

The package is not on PyPI. Install it into a virtual environment, from the repository or from a folder that holds a
copy of it:

```sh
python3 -m venv analysis && source analysis/bin/activate
pip install "cdb-client @ git+https://github.com/marregui/cdb.git#subdirectory=python"
pip install ./python
```

One of the last two lines is enough. The only package it brings is `pyarrow`, 19 or newer. pandas, Polars and DuckDB
are yours to add, when you want them.

## 2. A first query

The examples talk to the server of [cdb §2.2](cdb.md#22-a-server-of-your-own) and read the table `rooms` of
[cdb §3](cdb.md#3-the-three-doors). The read-only secret, `secret.readonly`, works as well:

```python
from pathlib import Path

import cdb_client

secret = Path("~/data/lab-secrets/secret").expanduser().read_text(encoding="utf-8").strip()
client = cdb_client.connect("http://127.0.0.1:9000", secret)
rooms = client.table("SELECT * FROM rooms")
print(rooms.schema)
print(rooms.to_pylist()[0])
```

```text
ts: timestamp[us, tz=UTC]
room: string
temperature: double
{'ts': datetime.datetime(2026, 11, 18, 21, 6, 40, tzinfo=zoneinfo.ZoneInfo(key='UTC')), 'room': 'kitchen', 'temperature': 21.5}
```

`table` returns a `pyarrow.Table` with every row of the result in memory.

| Argument of `connect` | Meaning |
|---|---|
| `url` | `http://host:port`, or `https://host:port` for a server with [TLS](cdb.md#41-tls) |
| `secret` | the text of one of the server's secret files, without its line end; left out for a server without secrets |
| `timeout_seconds` | how long to wait for the server's next bytes; 90 by default |
| `tls` | an `ssl.SSLContext`, for a certificate your system does not trust by itself: `ssl.create_default_context(cafile="cdb.pem")` |
| `symbol_dictionary` | set to `True` to let the server dictionary-encode repeated `SYMBOL` values. The default is `False`. |

`connect` sends nothing yet: a wrong address or secret shows at the first query. Each query opens a connection of its
own, so threads can share one client. Over plain `http` the secret can be read on the network: use `https` for a server
on another machine.

A client only reads. The server refuses `INSERT`, `CREATE` and every other change on this path, for either secret; send
those through [another door](cdb.md#3-the-three-doors).

## 3. Batch by batch

`reader` returns a `pyarrow.RecordBatchReader`. It holds one batch at a time, so this sum over five million rows needs
no more memory than a sum over a thousand:

```python
import pyarrow.compute as pc

rows = 0
total = 0.0
for batch in client.reader("SELECT x AS id, x * 0.5 AS value FROM long_sequence(5000000)"):
    rows += batch.num_rows
    total += pc.sum(batch["value"]).as_py()
print(rows, total)
```

```text
5000000 6250001250000.0
```

A batch holds up to 1,024 rows. A result without rows still has its schema.

The query runs while you read. When you are slow, the server waits for you. It keeps the rows it is sending, up to 1,024
of them, a batch of about 1 MiB made from them, and at most 2 MiB of rows after them: some 3 MiB, or more when a single
text, array or `BINARY` is longer than 1 MiB. It does not keep the rest of the answer. That is why no limit holds on the
number of rows or on the whole time. Two bounds remain: the server gives a query up when 60 s pass without a new batch,
and when a batch waits 120 s for you to take it. So do long work after the loop, or write the batches to a file first. A
query that sorts, groups or joins still builds its result in the server's memory, within the [query
memory](cdb.md#91-query-memory); [cdb §3.6](cdb.md#36-arrow-rows-as-an-arrow-stream) lists what keeps more.

The server sends 16 results at once. While all 16 are being read, the next query waits a quarter of a second for a
place, then raises `CdbError` with status 503. So close a reader you no longer need. A `with` block does it, whether its
body ends, breaks off or raises:

```python
with client.reader("SELECT x AS id FROM long_sequence(5000000)") as reader:
    first = reader.read_next_batch()
print(first.num_rows)
```

```text
1024
```

`reader.close()` does the same without a block, and calling it twice does no harm. Either closes the connection at
once. The server ends the query when it next has a batch to send: milliseconds later for most queries, up to 60 s for
one that searches long for its next row. A reader read to its end, and one that raised an error, is closed already.

Two uses need the `with` block on the reader itself: handing it to a function of pyarrow, such as
`pyarrow.dataset.write_dataset`, and `reader.cast(schema)`, as closing the reader that `cast` returns does not close
the first one:

```python
import pyarrow as pa

with client.reader("SELECT x AS id FROM long_sequence(3)") as reader:
    print(reader.cast(pa.schema([("id", pa.float64())])).read_all()["id"].to_pylist())
```

```text
[1.0, 2.0, 3.0]
```

## 4. pandas

```python
frame = client.table("SELECT * FROM rooms").to_pandas()
print(frame)
print(frame.dtypes)
```

```text
                         ts     room  temperature
0 2026-11-18 21:06:40+00:00  kitchen        21.50
1 2026-11-18 22:06:40+00:00    attic        17.25
2 2026-11-19 21:06:40+00:00  kitchen        22.00
ts             datetime64[us, UTC]
room                           str
temperature                float64
dtype: object
```

For a result too large for one frame, call `to_pandas()` on each batch of a reader.

With `cdb_client.connect(url, secret, symbol_dictionary=True)`, pandas shows a dictionary-encoded `SYMBOL` column as
`category`. The server picks an encoding for each `SYMBOL` column from the first batch and uses it for the whole
result. Empty results use UTF-8. A column also uses UTF-8 if its first batch is full, at least half its rows have
values and a dictionary would save too little space. Dictionary-encoded values come out as strings from
`to_pylist()`.

pandas has no NULL for whole numbers and truth values of its own: a `LONG` column with a NULL becomes `float64`, and
large numbers lose digits. A `BOOLEAN` column with a NULL becomes `object`, which holds `True`, `False` and `None`. Keep
Arrow's types to avoid both:

```python
import pandas as pd

numbers = client.table("SELECT CASE WHEN x = 2 THEN NULL ELSE 9007199254740993 END AS n FROM long_sequence(2)")
print(numbers.to_pandas())
print(numbers.to_pandas(types_mapper=pd.ArrowDtype))
```

```text
              n
0  9.007199e+15
1           NaN
                  n
0  9007199254740993
1              <NA>
```

## 5. Polars

```python
import polars as pl

frame = pl.from_arrow(client.table("SELECT * FROM rooms"))
print(frame.group_by("room").agg(pl.col("temperature").mean()).sort("room"))
```

```text
shape: (2, 2)
┌─────────┬─────────────┐
│ room    ┆ temperature │
│ ---     ┆ ---         │
│ str     ┆ f64         │
╞═════════╪═════════════╡
│ attic   ┆ 17.25       │
│ kitchen ┆ 21.75       │
└─────────┴─────────────┘
```

`pl.from_arrow` takes a reader too, and a single batch. Polars has no UUID type and shows its 16 bytes; to get text, ask
cdb for it with `cast(id AS VARCHAR)`.

## 6. DuckDB

DuckDB reads a Python variable as a table, and takes a reader batch by batch:

```python
import duckdb

numbers = client.reader("SELECT x AS id, x * 0.5 AS value FROM long_sequence(5000000)")
print(duckdb.sql("SELECT id % 3 AS third, count(*) AS n, avg(value) AS mean FROM numbers GROUP BY third ORDER BY third"))
```

```text
┌───────┬─────────┬────────────┐
│ third │    n    │    mean    │
│ int64 │  int64  │   double   │
├───────┼─────────┼────────────┤
│     0 │ 1666666 │ 1250000.25 │
│     1 │ 1666667 │  1250000.0 │
│     2 │ 1666667 │  1250000.5 │
└───────┴─────────┴────────────┘
```

A reader gives its rows once. For a second query, ask cdb for a new reader, or use `client.table`.
DuckDB prints times in your computer's time zone; the instants are the same.

## 7. Types

| cdb | Arrow | In Python, from `to_pylist()` |
|---|---|---|
| `LONG` | `int64` | `int` |
| `DOUBLE` | `float64` | `float` |
| `BOOLEAN` | `bool` | `bool` |
| `TIMESTAMP` | `timestamp[us, UTC]` | `datetime`, in UTC |
| `TIMESTAMP_NS` | `timestamp[ns, UTC]` | `pandas.Timestamp`, as `datetime` has no nanoseconds; without pandas, an instant finer than a microsecond is an error |
| `VARCHAR` | `utf8` | `str` |
| `SYMBOL` | `utf8`, or `dictionary<int32, utf8>` when requested and selected | `str` |
| `JSON` | `utf8`, named `arrow.json` | `str`, the document's text; `json.loads` reads it |
| `UUID` | 16 bytes, named `arrow.uuid` | `uuid.UUID` |
| `DOUBLE[]`, `LONG[]` | `list<double>`, `list<int64>` | a `list` of `float` or of `int` |
| `BINARY` | `binary` | `bytes` |

A SQL `NULL` is an Arrow null, and `None` in Python, for every type and for an array's elements. cdb has no NaN: a
calculation without a result is NULL. An infinite `DOUBLE` arrives as `inf`, where `/exec` gives `null`, as JSON has no
infinity. In Python `not None` is true, so ask `value is False` when a missing `BOOLEAN` must not count as false.

```python
one = client.table("""SELECT cast('{"rpm": 1800}' AS JSON) AS state,
                             cast('0b6e8f0a-5f0c-4d5e-9b1a-2f3c4d5e6f70' AS UUID) AS id,
                             cast(NULL AS DOUBLE) AS load FROM long_sequence(1)""")
print(one.schema)
print(one.to_pylist())
```

```text
state: extension<arrow.json>
id: extension<arrow.uuid>
load: double
[{'state': '{"rpm": 1800}', 'id': UUID('0b6e8f0a-5f0c-4d5e-9b1a-2f3c4d5e6f70'), 'load': None}]
```

## 8. Errors

Everything that goes wrong between you and the server raises `CdbError`:

```python
try:
    client.table("SELECT nope FROM rooms")
except cdb_client.CdbError as error:
    print(error.message, error.status, error.position)
```

```text
cannot find column [column=nope] 400 7
```

| Attribute | Holds |
|---|---|
| `message` | the server's own text, or what broke on the way |
| `status` | the HTTP status, or `None` when no answer came |
| `position` | where in the statement the error is, counted from 0, or `None` |

A query can also fail after its first batches, or the server can stop. Then the reader raises `CdbError` at that point,
and `table` returns nothing: you never get part of a result that looks whole. The server's log has one line with the
reason. The batches you took before are correct, but they are not all of them.

The client can only promise this when it sees where the answer ends, which HTTP/1.1 marks when it sends an answer in
chunks. Some proxies pass the answer on without the chunks. The client then refuses it with a `CdbError` that says so:
connect to the server directly, or set the proxy to speak HTTP/1.1 to both sides.

DuckDB reports such a failure as an error of its own, with the text of the `CdbError` inside. A URL, port, secret or
timeout that cannot be right raises `ValueError` from `connect`, before anything is sent.

## Where next

- [cdb SQL](cdb-sql.md): what you can ask.
- [cdb §3.6](cdb.md#36-arrow-rows-as-an-arrow-stream): the endpoint under this package, for other languages.
- [cdb §9](cdb.md#9-limits): the limits a query runs under.
- [Why cdb streams Arrow](adr/0028-cdb-arrow-stream.md): the decision and what follows from it.

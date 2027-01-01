# 28. cdb streams a query's rows as Arrow record batches

| Date | Status | Decided by |
|---|---|---|
| 2026-12-25 | accepted | Miguel |

## 1. Context

People analyse gateway data in notebooks, with pandas, Polars or DuckDB. `/exec` and `/query` build the whole answer
before they send it, stop at 1,000,000 rows, and answer JSON, which a DataFrame tool must parse value by value. Those
tools share one layout for columns in memory, Apache Arrow, and Arrow has a streaming format that carries it.

## 2. Decision

| Question | Decision |
|---|---|
| Door | `GET` and `POST /arrow`, with the parameters, secrets and roles of `/exec` and `/query`, on the same code. Read statements only: any other is refused before a byte is sent. |
| Format | The Arrow IPC streaming format has one schema, record batches and an end marker. When a column uses dictionary encoding, its dictionary batch precedes each record batch. The server writes the stream with the JDK alone. |
| Memory | A query holds the page it sends, the batch made from that page, about 1 MiB at most, and at most 2 MiB of pages its threads read ahead of the client, however many threads run it. That is some 3 MiB: a page ends at 1,024 rows or 960 KiB of texts and arrays, so only a single longer value takes more. The batch's buffers serve the next batch too, and are let go once they pass 2 MiB. While the client does not take a batch, the query and its threads stand still, so a slow client slows its own query and nothing more piles up. All of it counts in the query memory ([record 23](0023-cdb-query-memory.md)). What a plan itself must keep comes on top; §3 names those plans. |
| Streams at once | 16, counted apart from the 64 requests in flight, so slow readers cannot keep `/exec`, `/ready` or `/metrics` from answering. One more waits up to 250 ms for a place, then is refused with `503` and the limit: the server learns that a client has left only when it next writes to it, and a program that reads one answer after another would else be refused. That takes some milliseconds while the query keeps finding rows. A query that searches long for its next row runs on without its client, and keeps its place, until it finds one or 60 s have passed. The wait takes none of the 64 places and no snapshot, and a stop of the server ends it. 16 streams with 3 MiB each hold some 50 MiB, less than half the query memory of a heap of 256 MiB. The gauge `cdb_arrow_streams` counts them. |
| Rows | No limit: the bound on the other doors protects memory that this one does not use. |
| Time | The query deadline, 60 s, counts again after each batch, and the write bound, 120 s, holds for each batch: a page of more than 1 MiB goes out as several batches, each with the whole bound. The answer as a whole has no bound. |
| Errors | Before the first byte, as `/exec` answers them. After it, the connection is dropped without the end marker, one line in the log gives the reason, and `/metrics` counts the request as `cut`. That holds for every early end: a query that fails, a client that leaves or stops reading, and a stop of the server. |
| Types | `LONG`, `DOUBLE` and `BOOLEAN` as `int64`, `float64` and `bool`; the timestamps with their unit, in UTC; text as `utf8`; `JSON` and `UUID` with Arrow's own extension names, `arrow.json` and `arrow.uuid`; `DOUBLE[]` and `LONG[]` as lists of `float64` and `int64`. A SQL NULL, also as an array's element, is a null in the validity bitmap for every type. An infinite `DOUBLE` goes as it is; the JSON of the other doors has no infinity and gives `null`. |
| Client | A small package in `python/`, `cdb_client`, for Python 3.13 and newer. `pyarrow` is its one dependency, and HTTP comes from the standard library. It returns pyarrow's own reader and table, which the DataFrame tools take, so it holds no code for any of them. It takes an answer only over HTTP/1.1 with chunked encoding, where the protocol marks the end, and refuses any other. |
| Publishing | Not on PyPI. It installs from the repository or from a folder. |

## 3. Consequences

- A result of any size can be read with the memory of one batch in the client, and in the server with that of a page,
  a batch and at most 2 MiB read ahead.
- Some plans keep more, because their rows are complete only at the end or come in larger pieces. A sort, a window
  function, a `GROUP BY` or `SAMPLE BY`, `DISTINCT`, `LATEST ON`, a set operation and a `LIMIT` of the last rows keep
  their rows or groups, a join the rows of one side, and an `IN` subquery its values, for as long as the client reads.
  A `WITH` query used twice keeps its rows, up to a thirty-second of the query memory, and runs twice past that.
  `read_parquet` keeps the row group it reads and those read ahead. A single value longer than 1 MiB is held and sent
  whole, in one batch.
  All of these count in the query memory too, and what a plan keeps is refused when that is short, not left to run the
  heap out.
- A failure in the middle cannot carry its reason to the client, which learns only that the answer is not whole. The
  reason is in the server's log.
- pyarrow takes a stream that stops between two batches for a complete one. The marker's bytes are no proof either, as
  the values of a batch can end in the same ones. The client therefore relies on the last chunk of HTTP/1.1; another
  program that reads `/arrow` must do the same. Behind a proxy that takes the chunks off, the client refuses to read.
- A slow client holds its query's memory, its files and one of the 16 streams for as long as it reads. 16 such clients
  keep every other stream out, though no other request. Other queries that need memory do not have to wait for it
  ([record 23](0023-cdb-query-memory.md)).
- A batch is a page of the engine, up to 1,024 rows, and smaller where a partition ends, a filter drops rows or the
  page takes more than 1 MiB.
- `SYMBOL` columns use UTF-8 by default. With `symbol_dictionary=true` on either HTTP method, the writer chooses signed
  32-bit dictionary indices. An empty result uses UTF-8. A column also uses UTF-8 if its first batch is full, at
  least half its rows have values and a dictionary would save too few bytes to cover its message overhead. A shorter
  or sparse first batch can occur at the start of a repetitive column, so the writer keeps the requested encoding.
- The schema fixes the encoding for the stream. Each encoded column has its own dictionary ID and may use a different
  set of values in each batch. The schema declares Arrow's dictionary replacement feature. The writer converts each
  distinct symbol to UTF-8 once per batch. Its indices, offsets, lookup table and any retained strings count towards
  query memory. The lookup buffers serve the next batch too.
- Since 2027-01-01 the writer reads a page by column, and keeps the UTF-8 of the symbols a column has shown, up to
  64 KiB and 32 KiB of places for it ([record 40](0040-cdb-engine-server-contract.md)). The stream's bytes are the same.
- The tests read plain streams with both a Java test decoder and PyArrow. PyArrow reads the dictionary streams and
  passes them to pandas, Polars and DuckDB. The HTTP tests also cover request validation and first-batch memory refusal.

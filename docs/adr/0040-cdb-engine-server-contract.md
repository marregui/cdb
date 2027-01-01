# 40. The server reaches the engine through one interface, and its writers read pages by column

| Date | Status | Decided by |
|---|---|---|
| 2027-01-01 | accepted | Miguel |

## 1. Context

The server told the engine what a request asked for through scoped values of the parser, the store and the insert code:
a cancel, a lag, the texts of parameters, a wait for the disk. It learned from the answer only rows, so it parsed each
`CREATE` a second time to answer `{"ddl":"OK"}`. It read rows through an interface with one call a value, and each call
looked the value's page up again. `/arrow` spent 93 % of its samples there. Any class of the server could use any
class of the engine, so nothing kept the two apart.

## 2. Decision

| Question | Decision |
|---|---|
| The door | `internal.entry.Engine`, made from a `Cdb` by `Engine.of`: run, stream, describe, an appender, whether a table exists, the health. It is internal, so the public `Cdb` has no new method |
| What a request asks | One record, `internal.request.StatementOptions`. The engine binds its parts to the scoped values that its packages read, in one place, `Cdb.bound`. Those values stay, as most of the code that reads them is far below the call |
| What a statement was | `Answer` carries a `StatementKind`, found from the parsed statement before it runs. Nothing is left to do after a commit that could fail and make a change that is there look like one that failed |
| Rows | A stream hands out a `RowPage`, which gives each column as a `PageColumn`. A writer copies numbers and times as a block, and looks for a NULL once a column. JSON and the PostgreSQL port read a `CdbResult` with its `Reader` |
| `SYMBOL` in Arrow | The writer keeps the UTF-8 of the symbols it has met, by the key the engine holds for each: at most 4,096 keys and 64 KiB of text a column, which take up to 160 KiB, counted in the query's memory. Others are encoded for each row, as before |
| The rule | `CdbLayersTest` fails when a class of the server uses or imports one of the engine outside the public API, `internal.json`, `internal.request` and `internal.entry` |

The bytes of every answer are as they were, but for one: `/arrow` refuses `EXPLAIN` of a view with a parameter, as
`/query` does. Two errors of the PostgreSQL port have the code PostgreSQL gives them: a prepared statement the session
does not have is `26000` and a portal it does not have `34000`. Both were `42000`. `DEALLOCATE` of a name the session
does not have still succeeds, where PostgreSQL answers `26000`: a client that frees a name twice goes on working.

## 3. Consequences

Million rows a second that one pyarrow client decodes from `/arrow`, 10 million rows, server and client on one Mac
(Apple M2 Max) with nothing else running, 2027-01-01. Each figure is the median of five reads after a warm-up; the first
two columns are the mean of two such runs, old and new in turn.

| Columns read | Before | Now | Now, with dictionaries |
|---|--:|--:|--:|
| Two symbols, two numbers and a time | 9.1 | 18.5 | 19.2 |
| Two numbers and a time | 19.1 | 36.7 | 34.6 |
| Two symbols | 14.9 | 30.9 | 34.5 |

The first batch arrives within 2 ms, as before. The aim was 20 million rows with all five columns. What is left is mostly
the write to the socket.

- An operator, a file format or the parser can change without a look at the server, as long as the two packages hold.
- A new option of a request is a component of `StatementOptions` and a line in `Cdb.bound`.
- A batch is written a column at a time and, when it turns out to hold more than 1 MiB, once more a row at a time to
  find the row it ends at. The batches after it start with rows until a page fits in one, so an answer of long texts
  pays for it at its first page.
- The tests of the writers fill the engine's own vectors, so they see what a value costs to read. The fakes before
  them handed out finished texts.

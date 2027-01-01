# The package `internal.entry`

**In one paragraph.** This is the door between the server and the engine. A server hands `Engine` a statement and its
[`StatementOptions`](request.md), and gets an `Answer`, or the pages of a stream. The package also holds the few other
things a server needs: an account for the memory of an answer, the kind of a statement, and the sizes set before the
store opens. `CdbLayersTest` lets the server name this package, `internal.request`, `internal.json` and the public API,
and nothing else of the engine. The reasons are in [ADR 0040](../adr/0040-cdb-engine-server-contract.md).

## 1. What it does

| Its duty | What it leaves to others |
|---|---|
| runs, streams or describes a statement for a server: `Engine` | the work: `Cdb`, whose private class `ServerEngine` is the one implementation |
| says what kind of statement ran, or would: `StatementKind` | who may run which kind: `Access` in [`server.wire`](server-wire.md) |
| gives rows a column at a time: `RowPage`, `PageColumn` | how a column holds its values: `Vector` in [`internal.vector`](vector.md) |
| counts what a server holds of an answer: `AnswerMemory` | the budget and its rules: `QueryMemory` in `internal.vector` |

> **Learn: a narrow door.** A shop where customers walk behind the counter cannot move a shelf without asking them all.
> With one counter, the shop may rearrange what is behind it every night. The server sees the engine over such a
> counter: what is behind it can change as long as the same things come across.

## 2. How it works

### 2.1 From a `Cdb` to its `Engine`

`Engine.of(cdb)` answers the engine that `cdb` made when it was made. `Cdb` is public and may not show an internal type,
so it has no method for this. Its static initialiser gives `Engine.Access` a function that reads the private field. It
has run before anyone can hold a `Cdb`.

`Cdb.bound` turns the options into the scoped values that the parser, the store and the insert code read, and runs the
statement inside them.

### 2.2 What ran

`run` parses the statement, takes its `StatementKind`, and only then runs it. When a change has committed, its answer
needs nothing more that could fail. `StatementKind.of(sql)` tells the kind of a text that is not run yet; one that does
not parse is `INVALID`.

### 2.3 Rows by column

`Engine.stream` calls back with a `RowPage` of up to 1,024 rows, in order, on the calling thread. `page.column(c)` is
the column's `PageColumn`. It answers for one row, like `isNull(row)` or `writeText(row, out)`, or for many:

- `copyTo` copies numbers, times and UUIDs as they go over a wire, 8 or 16 bytes each.
- `nullCount` says how many of a run of rows are NULL. A writer that gets 0 need not look at each.
- `symbolKey` is the number that stands for a `SYMBOL`'s text. Equal keys mean equal texts while `symbols()` is the same
  object, so a writer encodes each text once. A value without a key answers `NO_KEY`: it is NULL, or the page holds its
  text itself.

### 2.4 Memory

`AnswerMemory.scoped` opens an account, and the statements run in it count there until it ends. The server keeps it open
until the last byte is sent. `hold` counts one structure of the server in it. `startSending` says that the client now
sets the pace, so that no other query waits for this one.

### 2.5 What must stay true

- **The kind is known before the change commits.** A failure after the commit would tell a client that a change failed
  which is there.
- **A page may be kept.** The engine does not write to it again, so a callee may hold it after the call.
- **`Cdb` and this package name each other**, so they are one layer. No package of the engine below may name either.

## 3. The classes

| Class | Role |
|---|---|
| `Engine` | The door: `run`, `stream`, `describe`, `appender`, `exists`, `health`. Its nested `Pages` takes a stream's pages. |
| `Answer` | What a statement answered, a `CdbResult`, and its `StatementKind`. |
| `StatementKind` | `READ`, `CREATE_TABLE`, `BACKUP`, `CHANGE` or `INVALID`. |
| `RowPage` | One page of a query's rows: its columns' names and types, and each column's values. |
| `PageColumn` | One column of a page, for one row or for many. |
| `AnswerMemory` | The account of a statement and its answer. Its nested `Held` is what one structure keeps, `Use` what all queries do. |
| `IngestRows` | Hands the rows of a write, line protocol or JSON lines, to an appender, and says how long a durable one may wait. |
| `JsonLiterals` | Finds where a piece of JSON ends in SQL text, for the texts with parameters of the PostgreSQL port, `/query` and `/arrow`. |
| `EngineSetup` | What a launcher sets or does before it opens a store: the memory and the threads of queries, and a restore. |

## 4. Where to change what

| To do this | Start here | The tests that hold it |
|---|---|---|
| give the server something new of the engine | `Engine`, `Cdb.ServerEngine` | `EngineTest`, `CdbLayersTest` |
| add a statement | the switch in `StatementKind.of`, which the compiler shows | `StatementKindTest` |
| read a column in another way | `PageColumn`, and its method of `Vector` | `VectorCopyTest`, `ArrowWriterTest` |

## Where next

- [The package `dev.marregui.cdb`](cdb.md): what stands behind the door.
- [The package `server`](server.md) and [`internal.server.wire`](server-wire.md): who comes through it.

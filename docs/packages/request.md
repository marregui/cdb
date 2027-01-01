# The package `internal.request`

**In one paragraph.** These three types say what a client's request asks of the engine beside the text of its statement.
They check at most their own values. They lie near the bottom of the packages, above [`internal.json`](json.md), so that
the parser, the store and the server can all name them. [`internal.entry`](entry.md) takes them in; the server makes
them.

## 1. What it does

| Its duty | What it leaves to others |
|---|---|
| names what one statement may be asked with: rows to skip, a row limit, a cancel, a lag, a wait for the disk, its parameters | obeying it: `Cdb.bound` hands each part to the package that does |
| says what a wire knows about a text in a statement | finding the text, and asking: [`internal.sql`](sql.md) and [`internal.planner`](planner.md) |
| tells the formats of rows apart that come without SQL | reading them: [`server.ingest`](server-ingest.md); storing them: `IlpAppender` in [`internal.store`](store.md) |

## 2. What must stay true

- A part that is null asks for nothing. `StatementOptions.of` makes the plain form, with all parts of a PostgreSQL
  client left out.
- A negative lag is refused when the record is made, before the statement is looked at.
- A parameter is known by the object that `WireTexts.bound` gave, never by what its text says: a constant in the
  statement may say the same.

## 3. The classes

| Class | Role |
|---|---|
| `StatementOptions` | What a server asks of one statement beside its text. |
| `WireTexts` | What a wire knows about a statement's texts, asked by the parser and the planner. `ParameterTexts` in [`server.wire`](server-wire.md) is the one of the PostgreSQL port, `CdbServer.BodyTexts` that of `/query` and `/arrow`. |
| `IngestKind` | Says where an appender's row comes from: `ILP`, `ILP_NANOS` or `JSON`. |

## 4. Where to change what

| To do this | Start here | The tests that hold it |
|---|---|---|
| let a request ask for something new | a component of `StatementOptions`, a line in `Cdb.bound` | `EngineTest` |
| tell the parser more about a parameter | `WireTexts`, with a default that says nothing | `PgProtocolTest`, `QuerySyntaxTest` |

## Where next

- [The package `internal.entry`](entry.md): the door these go through.
- [The package `internal.sql`, hints from the PostgreSQL port](sql.md#28-hints-from-the-postgresql-port).

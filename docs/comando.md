# cdb inside comando

![Two ways to run cdb: a server of your own, or a library inside a program; comando is one such program](images/cdb-run.svg)

## In one paragraph

[comando](https://github.com/marregui/comando) is a workbench that embeds cdb. This page is for you if you use cdb
through it, or if you build a tool that runs coding agents: it says where comando's data and secrets are, and gives
tables and reports for the events of such a tool. The server itself is described in [cdb](cdb.md).

## 1. Two ways to reach it

comando offers cdb to you in two ways. Both are the same engine; only the folder and the door differ.

| In comando | What it is | Folder |
|---|---|---|
| the machine's cdb, the connection `local cdb` | one `CdbServe` for the whole machine, started by comando, bound to `127.0.0.1`: HTTP `9000`, PostgreSQL wire `8812` | data in `~/.comando-cdb/cdb/`; the secrets `secret` and `secret.readonly` in `~/.comando-cdb/` |
| a connection whose host is `cdb` or `cdb:<folder>` | cdb opened inside comando's process, as in [cdb §2.3](cdb.md#23-inside-your-program): no server, no port | `cdb` alone is `cdb/` in comando's data folder; `cdb:<folder>` names any other |

To reach the machine's cdb from a script, read the owner secret from `~/.comando-cdb/secret` and use the doors of
[cdb §3](cdb.md#3-the-three-doors) on those ports. One process holds a folder at a time, so never open
`~/.comando-cdb/cdb` with a `cdb:` host, or with a server of your own, while the machine's cdb runs: the second one
gets `refuse to open store another store holds [root=…]`.

comando starts the machine's cdb, restarts it when it stops answering or a table is suspended
([cdb §8](cdb.md#8-watch-it)), and shows its log in a menu. Those menus, commands and restart rules are comando's:
[Workbench](https://github.com/marregui/comando/blob/main/docs/workbench.md) describes them.

Why one server for the machine: [cdb is the machine's server](adr/0010-cdb-is-the-machine-server.md).

## 2. Report on agent run times

In comando, run this query against `local cdb` after it has recorded completed subagent calls. The
`comando_agent` table records the requested subagent type and its elapsed time in milliseconds.
The query counts completions with a recorded duration by type over the last seven days. It also shows
the approximate median and 90th percentile in minutes.

```sql
SELECT CAST(type AS VARCHAR) AS agent_type, count() AS runs,
       round(approx_percentile(duration_ms, 0.5, 3) / 60000.0, 1) AS p50_min,
       round(approx_percentile(duration_ms, 0.9, 3) / 60000.0, 1) AS p90_min
FROM comando_agent
WHERE ts > dateadd('d', -7, now()) AND duration_ms IS NOT NULL
GROUP BY agent_type
ORDER BY agent_type;
```

## 3. Keep the events of a coding harness

A harness that runs coding agents, such as comando, produces three kinds of event worth keeping. Each kind gets a table
of its own, with a row per event. The names and rows here are invented; every statement and answer was run on cdb
1.17.0.

| Table | A row is written when | It answers |
|---|---|---|
| `turns` | the model has answered once | what the tokens go to, how long an answer takes |
| `tool_calls` | a tool has returned | which tools fail or are slow, and why |
| `agent_runs` | a subagent has ended | what a subagent costs, how often it is stopped; the report of [section 2](#2-report-on-agent-run-times) runs on it too |

```sql
CREATE TABLE turns (
    ts TIMESTAMP, host SYMBOL, session VARCHAR, turn_id VARCHAR, model SYMBOL,
    input_tokens LONG, output_tokens LONG, duration_ms LONG
) TIMESTAMP(ts) PARTITION BY DAY TTL 90 DAYS DEDUP UPSERT KEYS(ts, turn_id);

CREATE TABLE tool_calls (
    ts TIMESTAMP, host SYMBOL, session VARCHAR, call_id VARCHAR, tool SYMBOL, outcome SYMBOL, duration_ms LONG,
    input JSON SCHEMA ({"type":"object","required":["exit"],"properties":{"exit":{"type":"integer"}}})
) TIMESTAMP(ts) PARTITION BY DAY TTL 90 DAYS DEDUP UPSERT KEYS(ts, call_id);

CREATE TABLE agent_runs (
    ts TIMESTAMP, host SYMBOL, session VARCHAR, run_id VARCHAR, type SYMBOL, outcome SYMBOL,
    duration_ms LONG, tokens LONG
) TIMESTAMP(ts) PARTITION BY DAY TTL 90 DAYS DEDUP UPSERT KEYS(ts, run_id);
```

Four choices carry over to a harness of your own:

- **A session is a column, not a table.** Its start, its end and its cost are the oldest row, the newest row and the
  sum of its `turns`. No row has to be changed when it goes on.
- **`SYMBOL` for a value from a short list, `VARCHAR` for an id.** Hosts, tools and models repeat; sessions and calls
  do not.
- **A dedup key on the event's id.** A harness that got no answer sends the event again with the same `ts`, and the
  table holds it once ([cdb §7.3](cdb.md#73-replace-a-row-instead-of-adding-one)).
- **`JSON` for what differs from tool to tool.** A schema refuses an event without the members your reports read
  ([JSON in cdb](json.md)). A member that most reports read earns a column of its own.

A few rows to ask about:

```sql
INSERT INTO turns VALUES
    ('2026-03-02T09:00:00', 'host-01', 's-101', 't-1', 'large', 21000, 900, 14200),
    ('2026-03-02T09:04:00', 'host-01', 's-101', 't-2', 'large', 26500, 400, 8100),
    ('2026-03-02T15:30:00', 'host-02', 's-201', 't-3', 'small', 8000, 250, 2300),
    ('2026-03-03T10:00:00', 'host-02', 's-202', 't-4', 'large', 18000, 1200, 17900),
    ('2026-03-03T10:07:00', 'host-02', 's-202', 't-5', 'small', 9500, 300, 2600);

INSERT INTO tool_calls VALUES
    ('2026-03-02T09:00:20', 'host-01', 's-101', 'c-1', 'search', 'ok', 120, {"exit":0}),
    ('2026-03-02T09:01:05', 'host-01', 's-101', 'c-2', 'test', 'error', 41000, {"exit":1,"failed":3}),
    ('2026-03-02T09:05:10', 'host-01', 's-101', 'c-3', 'test', 'ok', 39500, {"exit":0,"failed":0}),
    ('2026-03-02T15:30:40', 'host-02', 's-201', 'c-4', 'build', 'error', 60000, {"exit":124}),
    ('2026-03-03T10:01:00', 'host-02', 's-202', 'c-5', 'build', 'ok', 22000, {"exit":0}),
    ('2026-03-03T10:08:00', 'host-02', 's-202', 'c-6', 'test', 'error', 43000, {"exit":1,"failed":1});
```

The tokens of each day, by model:

```sql
SELECT ts, model, count() AS turns, sum(input_tokens) AS input, sum(output_tokens) AS output
FROM turns WHERE ts >= '2026-03-02' SAMPLE BY 1d
ORDER BY ts, model;
```

```text
ts                          | model | turns | input | output
2026-03-02T00:00:00.000000Z | large |     2 | 47500 |   1300
2026-03-02T00:00:00.000000Z | small |     1 |  8000 |    250
2026-03-03T00:00:00.000000Z | large |     1 | 18000 |   1200
2026-03-03T00:00:00.000000Z | small |     1 |  9500 |    300
```

The tools, by how often they fail and how long they take:

```sql
SELECT tool, count() AS calls, sum(CASE WHEN outcome = 'error' THEN 1 ELSE 0 END) AS failed,
       max(duration_ms) AS slowest_ms
FROM tool_calls WHERE ts >= '2026-03-02' GROUP BY tool ORDER BY failed DESC, tool;
```

```text
tool   | calls | failed | slowest_ms
test   |     3 |      2 |      43000
build  |     2 |      1 |      60000
search |     1 |      0 |        120
```

Each failed call, its exit code from the document, and the model whose turn made it. The `ASOF JOIN` takes the
session's newest turn at or before the call:

```sql
SELECT c.ts, c.tool, c.input ->> 'exit' AS exit_code, t.turn_id, t.model
FROM tool_calls c ASOF JOIN turns t ON session
WHERE c.outcome = 'error' ORDER BY c.ts;
```

```text
ts                          | tool  | exit_code | turn_id | model
2026-03-02T09:01:05.000000Z | test  |         1 | t-1     | large
2026-03-02T15:30:40.000000Z | build |       124 | t-3     | small
2026-03-03T10:08:00.000000Z | test  |         1 | t-5     | small
```

The last thing each session did, for a list of who is at work:

```sql
SELECT session, ts, tool, outcome FROM tool_calls
WHERE ts >= '2026-03-02' LATEST ON ts PARTITION BY session ORDER BY session;
```

```text
session | ts                          | tool  | outcome
s-101   | 2026-03-02T09:05:10.000000Z | test  | ok
s-201   | 2026-03-02T15:30:40.000000Z | build | error
s-202   | 2026-03-03T10:08:00.000000Z | test  | error
```

What such a load asks of one server, with the numbers of a half-hour run: [the soak](soak.md).

## Where next

- [cdb](cdb.md): the server, its doors, its storage and its limits.
- [cdb SQL](cdb-sql.md): the language of the reports above.
- [The soak](soak.md): the same kind of events, as a load on one server.
- [comando's tutorial](https://github.com/marregui/comando/blob/main/docs/tutorial.md):
  a first session with the machine's cdb, SQL panels and plots.

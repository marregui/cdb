# 22. cdb answers probes and scrapers over HTTP

| Date | Status | Decided by |
|---|---|---|
| 2026-12-24 | accepted | Miguel |

## 1. Context

cdb told its state in SQL alone. A container platform's probe cannot send a statement, and a Prometheus server cannot
read a result set, so a suspended table or a full disk was found by the client whose write failed.

## 2. Decision

| Question | Decision |
|---|---|
| Where | Two paths on the HTTP port, `GET /ready` and `GET /metrics`. No port of their own, no library. |
| What `/ready` answers | `200` while the store is open, with the word `ready` or `degraded`; `503` once the store closes. Degraded is not `503`: a probe that fails takes the whole server out of service, and one suspended table does not stop the reads or the other tables. |
| While the logs replay | The port is not open yet, so the connection is refused, which every probe reads as not ready. |
| Who may ask | `/ready` needs no secret and says one word. `/metrics` needs one, and the read-only secret is enough. Both keep the checks of `Host` and `Origin`. |
| The format | The Prometheus text format, written by hand: one class, fewer than twenty families. |
| Labels | The endpoint and the status, whose values the code bounds. No table name is a label, as a data root holds up to a thousand tables; `wal_apply_stats()` names the table. |
| Latency | A histogram per endpoint, and one for the PostgreSQL wire's statements, not an average. |
| What a scrape costs | Counters in memory and one read of the free space. It never measures the data root, so `cdb_storage_used_bytes` shows only with a storage limit, which measures it anyway. |

## 3. Consequences

- `Cdb.health()` answers the same numbers to a program that embeds the engine.
- Statements over the PostgreSQL wire are counted and timed as requests are, by `ok`, SQLSTATE or `cut`, in the same
  class. Their families show only when that wire counts there, so a server without it shows no false zeros.
- A prepared statement refused before it is executed is counted too, once, with the SQLSTATE sent: most drivers meet
  a syntax error there.
- A probe or a scrape is a request like any other: with 64 in flight its connection is closed. A server that busy is
  not ready for more, and the gap in the series is the sign.
- The counters start at zero with the process.

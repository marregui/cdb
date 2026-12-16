# 11. The machine's server and metrics names

comando's record 181.

| Date | Status | Decided by |
|---|---|---|
| 2026-11-18 | accepted; built in task 194 | Miguel and Claude |

Amends [record 10](0010-cdb-is-the-machine-server.md).

## 1. Context

After cdb took over the machine server, Miguel asked for names that describe what each part now does. The server
uses the cdb name. The client and settings use metrics terminology where their job is to send metrics. The other
comando instances were removed the same day, so no reader of the old names remained and no alias was kept.

## 2. Decision

| Part | Name chosen |
|---|---|
| Server manager and its test | `MachineCdb`, `MachineCdbTest` |
| Metrics sink endpoint | `MetricsEndpoint` |
| Machine folder | `~/.comando-cdb` |
| Disable metrics | `-Dcomando.metrics=false` |
| Token table | `cdb_server` |
| Jar key | `jar` in version 3 of `server.json` |

## 3. Consequences

- The live folder moved while its server was stopped. The new manager recognises the server by the token in
  `cdb_server`. A process still using the previous token table had to exit before the new manager took over: with no
  alias kept, the new manager does not read that table.

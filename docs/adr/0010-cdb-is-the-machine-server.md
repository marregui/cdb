# 10. cdb becomes the machine's database server

comando's record 180.

| Date | Status | Decided by |
|---|---|---|
| 2026-11-17 | accepted; built in task 187; its names amended by [record 11](0011-the-machine-server-is-named-cdb.md); §3's missing `DROP TABLE` added by [record 12](0012-cdb-destructive-sql-explain-and-access.md) | Miguel and Claude |

Read against comando `20109841`. The switch kept the registry, token check, start lock, owner rule and ports.
For current configuration, see [cdb inside comando](../cdb.md#10-cdb-inside-comando).

## 1. Context

From 2026-11-14, cdb received a copy of every machine metrics write. For each of the nights of 16 and 17 November,
the validation compared 559 query shapes, with 496 identical results, 63 reviewed differences and no wrong
answers. After checks on recovery, write batches, HTTP results and routing, Miguel approved the switch on 2026-11-17,
with two of the four validation nights he had asked for.

## 2. Decision

| Part | Rule |
|---|---|
| Server | `start.sh` runs `dev.marregui.cdb.CdbServe` on the machine folder's `cdb/`, bound to `127.0.0.1` on HTTP port 9000 and PostgreSQL port 8812 |
| Jar | the cdb jar on comando's runtime classpath, found by class name (`app` does not compile against `cdb`), is copied to `lib/cdb-<12 hex of its SHA-256>.jar`: a new build gets a new copy; when comando's own jar is gone, a start uses the newest copy in `lib/` |
| Registry | A version bump lets an older comando use the running server without managing its process |
| Log | cdb's only log is `stdout.log` in the machine folder; Help ▸ Show cdb's log opens it |
| Client discovery | The default connection is named `local cdb` |
| Data | The validated cdb data moves into the machine folder's `cdb/`. Subsequent writes go to that folder |

## 3. Consequences

- Clients keep the same ports and token check. cdb becomes the record for rows written after the switch.
- No fallback runs: going back means a build from before this record and the previous database's data folder, which
  misses every row written after the switch.
- At this record, cdb answers no `DROP TABLE` or `/ping`; SQL outside the shapes the machine runs is not covered by the
  validation.
- The service and metrics names are recorded in [record 11](0011-the-machine-server-is-named-cdb.md).

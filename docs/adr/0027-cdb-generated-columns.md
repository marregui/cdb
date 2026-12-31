# 27. cdb stores a JSON lookup as a generated column

| Date | Status | Decided by |
|---|---|---|
| 2026-12-25 | accepted | Miguel |

## 1. Context

A query that filters or aggregates by a member of a JSON document reads every document in its time range, and the
zone map cannot skip a block, because it knows nothing of what the documents hold. A client can send the member a
second time as a column of its own, but then two values can disagree. PostgreSQL has a clause for a column computed
from others: `GENERATED ALWAYS AS (…) STORED`.

## 2. Decision

| Question | Decision |
|---|---|
| Expression | One lookup with constant steps in one `JSON` column of the same table, alone or in a cast to the column's own type. Everything else is refused, and the message says what is allowed. |
| Value | What the cast of the lookup gives in a query on the same document. Whatever has no value of the type gives NULL, so a document never causes a row to be refused for its content. |
| When | Once, as the writer ends the row. Every write path ends rows there. |
| Log and replay | The log holds the computed values. Replay never computes them, so a table recovers to what was committed even if a later release reads a path differently. |
| Writing one | Refused by name on every path. An `INSERT` without a column list leaves the generated columns out. |
| `UPDATE` of the document | Computes the columns again in the same transaction. |
| `ADD COLUMN` | Computes the column for the rows already stored, by the rewrite an `UPDATE` uses, in one transaction. A detached partition refuses it. |
| The document | Cannot be dropped while a column reads it. A rename carries over. |
| Format | `_meta` format 7 identifies tables with a generated column. Tables without one keep their existing encoding. |
| Queries | A lookup in a query reads the document. The planner never replaces it by the column. |

## 3. Consequences

- A filter on the column prunes blocks as on any column.
- Each generated column takes time on every write and space on disk. The [JSON guide](../json.md) has the measured cost.
- Older engines refuse a table with definition format 7.
- `ADD COLUMN` of a generated column reads every document and holds the table's writer meanwhile, while any other
  `ADD COLUMN` writes no rows. It needs disk space, so a full disk or a storage limit can refuse it.
- A `BOOLEAN` had no NULL, so a missing member read `false`. Columns made since [record 37](0037-cdb-null-boolean.md)
  read NULL.
- Text that is not JSON gives NULL in a generated `JSON` column. The cast in a query fails on it.
- A document that a deduplication key is generated from cannot be updated, since the key would change.
- A generated column cannot read another one, and cannot have a JSON schema.
- `SHOW CREATE TABLE` prints each lookup as `json_extract` or `json_extract_json` with a path, whichever way it was
  written.

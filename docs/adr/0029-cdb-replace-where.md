# 29. cdb replaces the rows of a time range in one commit

| Date | Status | Decided by |
|---|---|---|
| 2026-12-25 | accepted | Miguel |

## 1. Context

A derived table is computed from raw rows, and is computed again when the query changes or late rows arrive. With
`DELETE` and then `INSERT`, two transactions, a reader between them sees the range empty, and a crash between them
leaves it so. `DEDUP UPSERT KEYS` replaces a row by one with the same keys, but a row the new query no longer makes
stays.

## 2. Decision

`INSERT INTO t REPLACE WHERE <range> <query>` removes the rows of the range and adds the query's in one transaction.

| Question | Decision |
|---|---|
| Condition | One or more intervals of the designated timestamp, read by the code that narrows a scan. Any other condition is refused: a range is found by position in a sorted partition, and it is a promise the new rows can be held to. |
| New rows | A row outside the range, or without a timestamp, refuses the statement. Otherwise a second run would add it twice. |
| Order | The writer is taken first, then the snapshot. No commit falls between what the query reads and what the statement replaces, as in `UPDATE`. |
| The query | Reads the snapshot from before, the table itself included. |
| Commit | One direct commit with its checkpoint, like `DELETE`: whole partitions are dropped, cut ones written anew, the others keep their files. When the range holds no row, a commit like any `INSERT`. |
| Memory | The rows wait for the commit in memory and count against the budget of [ADR 0023](0023-cdb-query-memory.md). There are no batches with commits between them, since a reader would see part of the work. |
| Answer | The rows inserted, as an `INSERT` answers. |
| Detached partitions | A range that touches one is refused, since its rows could be neither read nor replaced. |
| Grammar | `REPLACE` is a keyword only between the table, with its column list, and `WHERE`. It stays a function and a name everywhere else. |

## 3. Consequences

- The same statement over the same raw rows leaves the same rows, so a rebuild can be sent again after a failure whose
  outcome is unknown.
- The largest range one statement can rebuild is set by the query memory. A longer one takes several statements, and a
  reader sees each of them on its own.
- A range that cuts a partition writes the whole partition anew and holds its other rows in memory. A range of whole
  partitions costs least.
- Writes to the table wait while the query runs.
- Transactions over several statements stay out of cdb.

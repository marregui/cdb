# 19. cdb joins by time with QuestDB's ASOF JOIN, as a merge of two ascending inputs

| Date | Status | Decided by |
|---|---|---|
| 2026-12-21 | accepted | Miguel |

## 1. Context

A reading often needs the state in force when it was taken: the recipe, the calibration or the firmware of its
device at that moment. An equality join cannot express "the latest row at or before this time". Without one, a
query has to rank the right rows in a window per left row, or the caller has to fetch both sides and match them
itself. QuestDB, whose SQL cdb follows, has `ASOF JOIN` for this.

## 2. Decision

| Question | Decision |
|---|---|
| Syntax | QuestDB's: `left ASOF JOIN right [ON …] [TOLERANCE n unit]`. `ON` takes a column name, a list of names in parentheses, or `=` between a left and a right column joined by `AND`. `TOLERANCE` takes a positive count and a fixed unit, `n`, `U`, `T`, `s`, `m`, `h`, `d` or `w`. |
| What it answers | Each left row once, with the last right row whose timestamp is at or before the left row's and whose keys are equal; the right side `NULL` when there is none. Of right rows at the same timestamp, the last one in the input wins. An age equal to the tolerance matches. |
| Keys | Compared as a join's `=`, except that `NULL` equals `NULL`, so rows without a key still find the latest row without one. The two columns have one type, or both are text, compared by value across symbol dictionaries. A `JSON` key is refused. |
| Input order | Both inputs must ascend by their timestamp, and the planner proves it from the plan: a scan in time order, a filter, a projection or a limit over one, an ascending `ORDER BY`, a join's left side. An input it cannot prove is refused, not sorted. `TIMESTAMP(col)` after a subquery names its timestamp. |
| How it runs | Over a left input cut in frames (a scan under filters and projections), on all cores: the right input is read first and its rows sorted by key, in time order within each key; each frame then finds its rows by binary search and moves forward from there, and the frames leave in order. Otherwise, and when the right has more than 65,536 rows, does not fit in what the query may read ahead (a quarter of its memory, 2 MiB when its rows are streamed), fails or has too many keys, one serial merge, with the same answer: the right input advances to each left row's time, keeping the latest right row per key in a hash table; each input is read once. The keys held are bounded by the `GROUP BY` limit, 1,000,000. Only the right columns read above the join, its keys and its timestamp are kept. |
| `WHERE` | Terms that read only left columns and cannot fail run on the left input, so a time range prunes its scan. Terms on right columns run after the match. |

Since 2027-01-01 the right is read only from where the left starts ([ADR 0039](0039-cdb-span-joins.md)).

## 3. Consequences

- A 10,000-row comparison with DuckDB's `ASOF JOIN` gave the same answers.
- With 5,000,000 left rows, a `WHERE` on the left's time took 133 to 183 ms while it ran above the join and 6 ms once
  it ran on the left input.
- A right row that a `WHERE` term on its columns drops is not replaced by an older one; a subquery filters the right
  input before the match.
- The word `asof` before `JOIN` now starts an ASOF join, so a table alias `asof` must be written `AS asof`.
- A `GROUP BY` above the join runs per frame where the join does, and on one thread where the join ends as the merge, so
  the last digits of a double sum may differ between the two ways ([ADR 0005](0005-cdb-parallel-queries.md)). Every other
  value is the same.
- An input in another order must be sorted by the query, with `ORDER BY`; cdb does not sort it silently.

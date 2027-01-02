# 42. The scan alone decides a comparison with a constant

| Date | Status | Decided by |
|---|---|---|
| 2027-01-02 | accepted | Miguel |

## 1. Context

A query with `WHERE v > 90` tested each row twice. The scan left out the rows that could not match, and kept every row
with a NULL. A filter above it then read the column again for the rows left, and decided. The scan had to keep the NULLs
because a comparison with NULL could be true: `v != 5` was, for a NULL `v`.

[Record 41](0041-cdb-postgresql-answers.md) ended that. A comparison with NULL is NULL, and a `WHERE` drops the row. So
the scan can now give the final answer.

The loop of the scan had a second cost. For each row it jumped or did not, and a processor guesses a jump well only when
nearly all rows go the same way. At half of the rows kept, a `LONG` took 4.0 ns, against 0.83 ns without the jump.

## 2. Decision

| Question | Decision |
|---|---|
| What the scan decides alone | A comparison of a column with a constant, and a `BETWEEN` with two: of a `LONG`, a `DOUBLE` or a time; of a text with `=` and `!=`; of a `UUID` with `=`. A NULL is dropped |
| What keeps its filter | A computed value such as `now()`, a `TIMESTAMP` constant against a column of another type, a zero or a NULL as the constant, a `!=` of a `UUID`, and every condition over a file or a materialised view |
| A condition of which one part can fail on a row | It stays in the filter whole, as before, so the same rows raise the same error |
| Arithmetic that can leave the range of a `LONG` | It does not keep the other parts from the scan, as before. So `v = 5 AND x * k > 0` no longer fails for a row whose `v` is NULL. PostgreSQL does not either |
| The bound a running operator sets | It keeps the rows with NULL, as before. `ORDER BY … LIMIT` needs them |
| How rows are compared | 64 at a time, into the bits of a `long`, while fewer than 8 of them are kept. After that row by row, without a jump, to the end of the block. A `!=`, the rows an earlier condition left, and the codes of a compressed column go row by row from the start |
| What `EXPLAIN` shows | No `Filter` step when the scan decides every condition |
| Settings | None |

Nanoseconds a row, one thread of an Apple M2 Max, one bound:

| Kept | 1 % | 10 % | 50 % | 99 % |
|---|--:|--:|--:|--:|
| `LONG`, 64 at a time | 0.37 | 1.16 | 3.84 | 1.71 |
| `LONG`, row by row | 0.83 | 0.83 | 0.83 | 0.83 |
| `DOUBLE`, 64 at a time | 0.43 | 1.38 | 4.78 | 1.71 |
| `DOUBLE`, row by row | 1.05 | 1.05 | 1.05 | 1.05 |

What else was considered:

| Instead | Why not |
|---|---|
| The JDK's vector instructions (`jdk.incubator.vector`) | The module is not final, and every program that embeds cdb would need a flag to start |
| Summing a column from the mapped file, without a copy | It concerns a query without a condition, and is a change of its own. It would save at most a third of a sum over a month |
| A count that writes no row numbers | It saves 30 % of the loop, for one kind of query |

The last two were done afterwards, on 2027-01-02: a `sum` or `avg` of a `DOUBLE` column without a condition adds the
column up where the file is mapped, and a `count()` with two number conditions writes no row numbers while both keep
many rows ([exec](../packages/exec.md)).

## 3. Consequences

- A mistake in the scan's loops is now a wrong answer. Before, the filter hid a row kept by mistake. The tests compare
  each loop with a plain comparison, and whole queries with the plan that uses no scan terms.
- A query that names a column only in such a condition no longer copies its values.
- A program that reads the text of `EXPLAIN` no longer finds `Filter` in many plans.

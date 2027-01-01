# 39. cdb joins on keys and a span of time by binary search, and reads only the right rows the left asks for

| Date | Status | Decided by |
|---|---|---|
| 2027-01-01 | accepted | Miguel |

## 1. Context

"The hottest reading in the 10 minutes before each critical event" joins 215 events with 6.2 million readings of 24
turbines. cdb took 5.0 s with the time in `ON`, where it tested every pair, and 1.8 s with the time in `WHERE`, where it
paired by turbine but first read all readings into memory. DuckDB 2.0.1 took 26 ms. An `ASOF JOIN` had a like problem: it
read its right table from the first row, however late its left started.

## 2. Decision

| Question | Decision |
|---|---|
| Which joins | Inner and left joins whose condition, terms joined by `AND`, has an `=` between columns and bounds the right's designated timestamp by values of the left row. The right is a scan under filters and projections, and nothing in it or in the condition can fail |
| How | The right rows are held by key in time order, and a left row finds its own by binary search |
| What is read | A right of more than 65,536 rows and at least eight times the left's is read after the left: its scan takes the union of the spans as ranges, and its frames keep the rows in a span of their own key. Any other right is read whole first, as every join did before |
| A large left under a filter | An inner join first reads the right's first key alone, when it is a `LONG` or a timestamp, and the left's scan leaves out the rows outside its lowest and highest. A right with a filter is read whole first, or the filter would run twice. Without the bound the filter read all of the left: 35 ms in place of 8 for 6 million rows |
| Exactness | Keys and ends decide as the condition would; its other terms are evaluated for each pair found |
| Fallback | When the rows held find no room in the query's memory or have more than 1,000,000 keys, the join runs as before |
| The span in `WHERE` | The executor takes a filter right above an inner join into the condition, only when this join can then run. The plan keeps both steps, so no other query changes |
| `ASOF JOIN` | The right starts at the tolerance before the first left row. Without a tolerance, and with no key or one `SYMBOL`, the last row of each key is looked for in the 262,144 rows before the start; when all are there, only the later rows follow. Otherwise the right is read as before |

Skipping by time alone was not enough: the 215 spans cover half of the three days.

Tried and dropped:

- **The left always first.** 65,000 left rows against 70,000 took 20 ms in place of 10.
- **A look back for every kind of key, however far.** Two keys took 60 ms in place of 456, but a query over many keys
  needed up to four times the memory, and a left without a row made the whole right be read.

## 3. Consequences

Medians in milliseconds on a Mac with 11 worker threads, 2027-01-01, one query at a time. The first two rows come from
runs of one server after the other, the rest from three servers asked in turn, two of the version before:

| Query | Before | After |
|---|--:|--:|
| The question above, time in `ON` | 5,320 | 21 |
| The same, time in `WHERE` | 1,812 | 23 |
| 48 left rows and one end, so nearly all readings are kept | 1,218 to 1,346 | 970 |
| `ASOF JOIN` by turbine, the last minute of readings against all | 245 to 256 | 1.9 |
| `ASOF JOIN` without a key, the last 50 readings against all | 66 to 68 | 1.3 |
| `ASOF JOIN` by two keys, the last 50 readings against all | 457 to 474 | 458 |
| `ASOF JOIN` by turbine, all readings against all | 586 to 668 | 583 |

- A large left is no limit: 70,000 rows against 70,000 with 8 keys and `b.ts = a.ts` took 51 s before and 14 ms after.
- A query that fitted in memory still does, but for an inner join with its time in `ON` that holds nearly the whole right:
  it may need the 12 to 20 bytes a row of a hash table that testing every pair did without.
- Where nearly every key is unique there is no run to search, and holding the rows by key costs more than the hash table
  did: 65,000 rows against 70,000 took 5 ms before and 7 after, 60,000 against 600,000 took 75 and 107.
- A key that is missing from the newest rows before the start makes an `ASOF JOIN` read its right from the first row, as
  before, after a look at 262,144 rows.
- The ends must be of the timestamp's type, and the timestamp must stand alone: `dateadd('m', 10, r.ts) >= e.ts` is not
  taken. A right that is a view, a group or in another order is joined as before.

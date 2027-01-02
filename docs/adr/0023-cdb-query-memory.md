# 23. All queries share one memory budget

| Date | Status | Decided by |
|---|---|---|
| 2026-12-24 | accepted | Miguel |

## 1. Context

A query was bounded by its rows, its groups and its time, not by the memory they take. On a heap of 256 MiB, eight
sorts, groupings or joins of 400,000 rows of 250 characters ran the heap out: each client saw its connection drop with
no error, and the `OutOfMemoryError` could as well have struck a thread that was writing.

## 2. Decision

| Question | Decision |
|---|---|
| What is bounded | The estimated heap that queries keep: sorted, joined and grouped rows, sets, window inputs, the keys a window, a filled `SAMPLE BY` or an `ASOF JOIN` tells apart, frames read ahead, the rows of an `INSERT`, and answers until they are sent. A page an operator reads and lets go is not counted; one that a stream of `/arrow` holds for its client is. |
| A page's size | At most 1,024 rows, and no further row once it holds 960 KiB of text and arrays. A page always takes one row, so a longer text or array has a page of its own, and the last row may pass the bound. Pages of short texts keep all their rows, and eleven threads that each pass on a few pages take tens of megabytes. |
| A text many rows share | `json_each` holds the columns of an input row once a page for all its elements, and the first input row's do not count to the page's size: a page closed because of them would only copy them again into the next one. A filter, a `LIMIT` and a set operation keep both when they copy the rows of one input page. Once the next one comes, the text counts again, so a page does not take the same long text twice. A function that gives the same text of 4 KiB or more for one row after another holds it once too, but each counts to the size of a page the rows are copied into. |
| A long text in passing | A column of a page that would by itself pass the whole budget is refused, as one very long text can; below that, texts a query only passes on are not counted. A window function keeps the rows of its input's pages, so the texts `lag`, `lead` or `first_value` brings from other rows come on top of a page's size. |
| One budget or one per query | One for the process, as there is one heap. A bound per query would refuse a query that has the machine to itself, or fail to protect the heap from many. |
| What a small query gets | Its first 1 MiB is free of the budget, so it runs while a heavy one holds all of it. |
| Over the budget | The query that asks is refused, at once, unless it is the oldest of those that draw on the budget and have not ended. That one waits up to 5 s for the others to give theirs back. If all were refused at once, several heavy queries sent together would all fail; if all waited, they would wait for each other. A stream of `/arrow` is not among them once it has sent its first batch: it stands still while its client does, for hours perhaps, and as the oldest it would have every other query refused for as long. Until then it is, or streams that sort together would all fail. When a stream needs more later, it counts among them again while it waits, and only then: else several such streams would each wait as the oldest, and all be refused. |
| Two refusals | One says the query is too large for the budget, the other that the budget is in use, as only the second is worth a retry. |
| Reading ahead | Pages the pool reads before the query comes to them are in the budget, but never the cause of a refusal: at a quarter of the budget for the query or for all of them together, for a stream of `/arrow` at 2 MiB if that is less ([record 28](0028-cdb-arrow-stream.md)), or with no room left, the pool stops and the query reads those frames itself. A query's own pages read ahead do not stand in its way, so they can carry the total past the budget by that quarter for a moment. |
| Partial totals | The tables the pool makes of a GROUP BY's or a SAMPLE BY's frames, until they are merged. They may take the share of what is read ahead, then draw on the budget while no more than half of it is in use, then use the query's free 1 MiB; without room the query makes that frame's table itself, in its turn. They do not stand in the query's way either, so what it holds, they and its pages read ahead together can pass the budget by three quarters for a moment, and what is free of it can be 2 MiB a query in place of 1. With the share alone as their room, a total of ten groups took 95 to 112 ms in place of 12 to 16 while other queries held it (M2 Max, 11 workers, 6.4 million rows, 2027-01-02). |
| A `WITH` query used twice | Since 1.15.0 its rows are kept for the later uses and count as read ahead, so they never cause a refusal: up to an eighth of the budget for a query, which leaves half of what may be read ahead to the pages of all the others, and up to a thirty-second for a stream of `/arrow`, whose client may hold them for hours. Past that, or with no room left, the query runs again at each use. |
| Spilling to disk | Not done. A refusal with its reason is enough to protect the writers, and a spill needs its own disk budget, cleanup and recovery. |
| Size | Half the heap. The rest is for the commits waiting to be applied and the request bodies, 64 MiB each, and for the pages in passing. |
| How it is counted | Each operator restates what it keeps after each page. The account is a `ScopedValue` of the query's thread, bound again on each pool worker while it runs a frame of the query. |

## 3. Consequences

- A query that fitted the heap only by using more than half of it is refused. A larger heap or `--query-memory` lets it
  run.
- The count is an estimate: an array being doubled is briefly held twice, and text beyond Latin-1 in `json_array_agg`
  takes more than is counted.
- The pages queries pass on are bounded one by one, not together. Counting them was tried and dropped, as an estimate of
  what is alive for a moment refused queries that fitted. A few threads that each pass on a single text of many megabytes
  can still run a small heap out.
- An expression is computed for a whole page at once, so one that writes a different long text for each element of a
  document, as `d.doc || e.value` does, holds up to 1,024 of them, whatever the size of a page. Only the refusal of a
  column larger than the whole budget stops it.
- A reader of pages cannot take a short page for the last one: only the end of the cursor says that.
- The rows an `UPDATE` or `DELETE` rewrites are bounded by the store, not by this budget.

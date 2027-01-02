# The package `internal.exec`

![Executor turns a plan into a tree of cursors or hands a change to its runner; both use shared helpers and the packages below](../images/pkg-exec-map.svg)

**In one paragraph.** This package runs statements. It gets a finished plan and does what the plan says. A query becomes
a tree of *cursors*, objects that each do one step and hand rows on a page at a time. A statement that changes data goes
to a *runner*, which does the change in one transaction. `Cdb` calls it for every statement. The server touches no class
of this package: `internal.entry` passes on `InsertRunner`'s wait for the disk (`IngestRows.DURABLE_WAIT_MILLIS`) and
`BackupRunner`'s restore (`EngineSetup`). The package reads and writes tables through `internal.store`, computes
expressions with `internal.expr` and aggregates with `internal.agg`, and spreads work over cores with
`internal.exec.pool`.

## 1. What it does

| Its duty | What it leaves to others |
|---|---|
| builds the cursors for a plan and chooses which of them run in parallel | parsing SQL and choosing the plan: `internal.planner`, which hands over an `internal.plan` tree |
| filters, joins, groups, sorts and numbers rows, a page at a time | the value of one expression over a page: `Functions` in `internal.expr` |
| finds the group of each row and merges the groups of parallel frames | the running total of one aggregate: `Accumulator` in `internal.agg` |
| cuts a scan into frames | running the frames on threads: [`internal.exec.pool`](exec-pool.md) |
| decides which partitions a change rewrites, and appends the rows | files, versions, the log and the one writer per table: `internal.store` |
| states how many bytes it keeps | the budget they count against: `QueryMemory` in `internal.vector` |

> **Learn: pulling rows.** Think of a kitchen with a cook, a washer and a shelf of vegetables. The cook asks the washer
> for a tray. The washer takes a tray from the shelf, washes it, throws out what is bad, and hands it over. Nobody
> washes the whole shelf first, and if the cook has enough after two trays, the rest stays on the shelf. A tree of
> cursors works the same way: the top asks, each cursor asks the one below, and a page of rows comes up.

## 2. How it works

### 2.1 From a plan to a tree

`Executor.open` first replaces each view the query reads by its stored and its computed pieces (2.12). Then it starts
the query in three steps. When a view changed while the scans opened, it closes them and does it all again, at most
three times.

1. **Subqueries of `IN` first.** `Subqueries` runs each one once and replaces it by the set of its values. A set
   takes at most 1,000,000 rows (`IN_SUBQUERY_MAX_ROWS`).
2. **Which columns are needed.** `ColumnUse.analyse` walks the plan. A scan then reads only the columns marked there.
3. **One cursor per plan node.** `build` is one `switch` over the node types. It builds the children, then the node.

A subquery that depends on the outer row, such as one that adds up the elements of a row's JSON array, is no set. It
runs as `EachRows`, which takes a page of outer rows at once, walks all their elements in one pass, and adds each
value to the total of its own row.

When building a node fails, `over` and `parallel` close the children that were already open. Nothing stays mapped.

`execute` is the same door for changes: a `switch` that hands each kind of statement to its runner, and a `CREATE TABLE`
straight to the store. `explain` writes the plan with notes on how it would run, such as `parallel over frames` or
`serial`. It opens no table. For a view it plans the query again if that is due (2.12), asks the store what is marked
now, and notes `pieces: N stored, M computed`. The notes come from `noteQuery`, a second `switch` beside `build`, so a
new choice in `build` needs its note there.

### 2.2 The part that runs per frame

![A grouped query over 180,000 rows: four frames are scanned, filtered and grouped on the pool, then merged and sorted by the query's thread](../images/pkg-exec-segment.svg)

A *segment* is a scan with any filters and projections on top that look at one row at a time. `FrameSource.isSegment`
decides. A function whose value depends on the order of the calls, such as `rnd_double()`, is not row-local, and what
holds it runs serially.

`Frames.of` cuts the scan. A frame has at most 65,536 rows, 64 pages, and never crosses a partition. When the
scan has spans, stretches of time inside its range, each span with rows in a partition is cut on its own and the rows
between two spans are in no frame. Like the rows outside the range, they are not read, so a damaged value among them
goes unnoticed until a query reads it. The cuts depend on
the snapshot and the scan, never on the number of threads. So the answer does not depend on
that number either.

`FrameSource` holds one snapshot for all frames. For each frame, `open(f)` builds a small tree of its own: a
`ScanCursor`, then a `FilterCursor` or `ProjectCursor` per step. Each tree compiles its own expressions, because a
compiled expression reuses its memory and two threads must not share it.

The scan takes over what it can of the filter just above it (`ScanFilter`), so that it copies the columns of the kept
rows only. An `AND` term that reads one `SYMBOL` column is computed once per value of the column's dictionary, whatever
the term is: `IN`, `LIKE`, an `OR` of equalities. The rows are then chosen by their keys. A term over columns of fixed
size is computed on those columns alone, for the rows still kept, and what it read is not read again for the answer. A
term over a `VARCHAR`, `JSON`, array or `BINARY` column stays in a `FilterCursor` above. Only a filter that no row can
fail is split: one that can fail must see every row. The split is made when the frames are opened, so the plan and
`EXPLAIN` show the whole filter.

A join over a segment can hand its frames on as well. `FramedCursor.frames()` reads the right side, then gives the
joined rows frame by frame, through any filters and projections above the join (`FrameStageCursor`). `GROUP BY` and a
second join take them, so a frame is scanned, joined and aggregated by one worker and no joined page waits for the
query's thread. When an ASOF join ends as the serial merge, `frames()` gives null and the rows come through `next()`.
A join over a join with no `GROUP BY` above streams its left side.

What sits on top of a segment decides what a frame gives back:

| Above the segment | A frame gives back | The query's thread then |
|---|---|---|
| nothing more, or `LIMIT`, `UNION ALL`, or an operator that is serial | its pages | hands them out in frame order (`ExchangeCursor`) |
| `GROUP BY` (over a join's frames too), `SAMPLE BY` | an `AggTable` | merges the tables in frame order |
| `DISTINCT`, `UNION`, `EXCEPT`, `INTERSECT` | its distinct rows | removes duplicates again, in frame order |
| `LATEST ON` | the newest row of each key | picks the newest of those |
| `ORDER BY` | its rows, sorted | merges the sorted lists with a heap |
| a join | its joined pages | hands them out in frame order |

An unkeyed `SAMPLE BY` without `FILL`, ordered by its bucket descending with a positive `LIMIT`, can start with the
last frame. When more rows are needed to find enough complete buckets, it retries with twice as many frames. These
passes together read at most a quarter of the scan's rows, counted before filters, and a quarter of its frames. When the
next one would go past either, one full scan answers instead, so a limit that is not met early reads at most a quarter
more than the full scan. Each pass uses the same snapshot and merges the original frames in time order. The full scan
runs from the start when the scan has fewer than four frames, or when leaving rows unread could skip an expression or
aggregate error.

The partial tables of `GROUP BY` and `SAMPLE BY` are counted beside the query's own rows until they are merged
(`AheadPages`), as every frame can hold every group. They have room in what may be read ahead, a quarter of the budget
for all queries together; then while no more than half the budget is in use; then in the query's free 1 MiB, so that
other queries do not take a small total's threads away. When one finds no room, it is dropped, and the query's thread
works that frame out itself when its turn comes, to the same bits. Frames begun before that are left to the query's
thread too, so a large total in a small budget runs mostly on one thread: slower, not refused. By then the partials
before it are merged and hold nothing, so such a query needs room for its groups and one partial beside them, on any
number of threads.

`ExchangeCursor` starts its job at the first `next`, not when it is built. Pages that wait for their turn count against
the query's memory (`AheadPages`). When there is no room for more, the frame gives up its pages, and the query's thread
reads that frame itself when its turn comes. A query short of memory gets slower, not refused, for this part.

**A `WITH` query read more than once** is one `Plan.Shared` node with several parents. `build` makes a cursor for each
use as always, and puts a reader of one `SharedRows` before each. The first reader runs its cursor and keeps what it
reads; the others read that and leave their own cursors unread.

- Read as frames, the rows are kept frame by frame. All readers share the frames of the first, on its snapshot, and a
  frame that was not kept is computed again.
- Read page after page, they are kept as a whole. A reader that starts before the first has ended, or after the pages
  found no room, reads its own cursor from the start. A reader that takes frames gets the kept pages in frames of 64.

What is kept counts as read ahead, up to an eighth of the memory budget, or a thirty-second when the rows are streamed
to a client that may be slow (`QueryMemory.mostKeptBytes`), so it never refuses a query. It is let go when the last
reader closes.

### 2.3 Whose page is it

![next gives a page away and borrow lends one that the next call refills; a caller that keeps rows needs next or a copy](../images/pkg-exec-page.svg)

A page holds at most 1,024 rows, and takes no further row once it holds 960 KiB of text, arrays and bytes. A long
document that `json_each` repeats does not count to that. A cursor gives a page out in one of two ways.

- `next()`: the page is the caller's. The cursor never writes to it again.
- `borrow()`: the page is lent until the next call. A scan of millions of rows can then fill the same page over and
  over instead of making a new one each time.

A caller of `borrow()` that keeps a reference reads wrong rows later, with no error. So only twelve classes may call it,
and `CdbArchitectureTest` holds the list. The reasons are in [ADR 0009](../adr/0009-cdb-page-borrow.md).

`FilterCursor` packs the rows it keeps into full pages, so a filter that keeps 1 row in 100 does not hand on a hundred
almost empty pages. When all rows of a full page pass, it hands on the page itself, uncopied. `ProjectCursor` hands on
the vectors of plain columns and makes new ones only for computed values.

### 2.4 Reading a table

![A chunk of 1,024 rows is tested term by term, each term reads fewer rows, and the other columns are copied for the rows left](../images/pkg-exec-scan.svg)

The planner moves simple conditions, such as `temp > 20`, into the scan as *terms*. `ScanCursor` takes a chunk of up to
1,024 rows and lets `select` test it term by term. Each term looks only at the rows the one before it left. Then
`gather` copies the other columns for the rows still standing.

A `count()` with exactly two conditions, both on numbers or times, reads no other column. Once `ScanCursor` has seen each
of them keep at least 1 row in 32, it asks `PartitionReader.countBoth` for the chunks that follow, which counts both in
one loop, and looks again every 16 chunks. Where one keeps fewer, the second column is nearly unread in the usual way, and that is faster.

When few rows of a chunk are left, each lies far from the next, and reading it waits for main memory. So
`gatherChunks` notes the rows left of one chunk after another until the page is full, then reads each column once for
all of them, and the processor fetches several at a time. Where a page holds long texts, runs newest first or has a
selector of the filter above, each chunk is gathered by itself.

Equalities go first at the start. Every 8 chunks, `reorder` sorts the terms by the share of rows each one kept, and
halves the old counts so newer data weighs more. Four rules make this safe:

- The order changes the cost, never the rows.
- A term keeps exactly the rows it holds for, and none whose value is NULL. Most plans have no filter above the scan
  that would test them again.
- An operator above may narrow a column while it runs (`RuntimeBound`). The scan applies those bounds before the terms,
  and they keep the rows with NULL.
- When no row is left, the text and JSON terms still check their stored offsets, so a damaged file is found in any
  order.

Before `gather` copies text, it adds up the lengths. The row that fills the page is still taken; the rows after it stay
for the next call.

### 2.5 Grouping

![AggTable finds runs of equal keys, looks a hashed key up once per run, and adds rows to one accumulator per aggregate; partial tables merge in frame order](../images/pkg-exec-group.svg)

`AggTable` is the table behind `GROUP BY` and `SAMPLE BY`. It has two halves: `AggKeys` turns a key into a group number,
and one `Accumulator` per aggregate keeps a total per number.

`add` walks a page for *runs*, rows in a row with the same key. A key that must be hashed is looked up once per run; a
`SYMBOL` key is read from an array for each row. When runs are long, at least 4 rows on average, each run goes to the
accumulators as a range. Otherwise the page goes in whole, with a group number per row. Both ways feed each group its
rows in input order.

`AggKeys` has three ways to find a number:

- one `SYMBOL` key: an array indexed by the symbol's dictionary number. Only a key's first row is hashed, and keys too
  high for an array of a sensible size;
- a time or `LONG` key, then a `SYMBOL`: such an array for the current first key, emptied when that key changes. This
  is the shape of a `SAMPLE BY` over sorted data;
- anything else: a hash table, at most half full, over the hashes of `Hashing` in [vector](vector.md). `RowsSet`,
  `JoinCursor`, `KeyedRows` and `AsOfJoinCursor` hash with it too.

NULL is a key like any other. The 1,000,001st group is refused with `cannot hold more groups in memory`.

`merge` adds another frame's table. Groups new to it go to the end, in the order that frame saw them. `mergeFrames`
waits for the frames in order, so the order of groups and the rounding of sums do not depend on which thread was
fastest. Percentiles still have work to do then: a pass over each group's values. `settle` shares the groups out over
the pool, in at most 256 parts. Lists of several frames are first joined in a new array, which counts in the query's
memory beside the lists, so a percentile may need up to twice the bytes of its values.

`GroupByCursor` without keys gives one row, also for an empty input. `SampleByCursor` puts a time bucket in front of the
keys, drops rows whose time is NULL, and sorts the groups by bucket. With `FILL` it lays out a grid of every bucket and
every key and fills the holes, up to 10,000,000 cells. The arrays that order the groups, the grid and its table of keys
all count in the query's memory.

In a scan by the table's designated timestamp the times of a page never fall. For a stride from microseconds to days
`SampleByCursor` then finds the end of a bucket by binary search, instead of a look at every row. Without keys it hands
the buckets to `AggTable.addRuns` as runs, so nothing is looked up per row. Months, years and strides in nanoseconds
take the loop over the rows.

Over a plain scan, with no condition but the time range, the times between a bucket's first and last row need not be
read at all. `FrameSource.openBuckets` gives a cursor that searches once for the row where a bucket ends, and sets only
the first and the last time of each page before it. It does so while a bucket is longer than 8,192 rows or so, and where
no key or aggregate reads the time as well. Elsewhere, and in the page in which a bucket ends, every time is read. The
pages hold the same rows either way, as the last digits of a sum depend on them.

Where all a query wants of a DOUBLE column is its `sum` or `avg`, without keys, a full page inside one bucket holds the
column's sum and not its values (`FrameSource.openSums`, `openBuckets`). The store adds the values up where the file is
mapped, in the order `Vector.sum` does, so the result has the same bits and no value is copied. A page with a NULL has
no finite sum: its values are read, and so are those of the pages after it in the frame.

### 2.6 Rows kept in memory

Four small classes hold rows for the operators that need more than a page.

| Class | What it keeps |
|---|---|
| `RowsPacker` | one page, being filled |
| `RowsBuffer` | all rows, in pages of 1,024: row `i` is in page `i >>> 10`, at `i & 1023` |
| `RowsSet` | each distinct row once: a `RowsBuffer` and a hash index over it |
| `AggKeys` | each distinct key once, numbered |

`Rows` compares rows, and there are three meanings of *equal* that must not be mixed up:

| Used for | -0.0 and 0.0 | NULL |
|---|---|---|
| sets: `DISTINCT`, `UNION` and the like | different | equal to NULL |
| the `=` of a join | equal | equal to nothing; equal to NULL under `IS NOT DISTINCT FROM` |
| `ORDER BY`, ascending; `DESC` turns it round | equal | after every value; `NULLS FIRST` and `NULLS LAST` choose |

A BOOLEAN is compared and hashed by its byte, so NULL is never taken for false. In order it comes as false, true, NULL.

### 2.7 Sorting, and reading late

![ORDER BY with a small limit reads only the sort key and each row's position, then fetches the other columns for the rows it kept](../images/pkg-exec-late.svg)

`SortCursor` keeps rows in a `RowsBuffer` and sorts their numbers, not the rows. The sort is stable: equal rows keep
their input order. With a limit of `k` it keeps `k` rows in a heap. A later row takes the place of the worst kept row
only if it sorts strictly before it.

In parallel, each frame sorts its own rows. The query's thread waits for all of them and merges the lists. Of two equal
rows, the one from the lower frame goes first, which is the serial order. The snapshot is given back before the first
row goes out.

With a limit of `k` the frames help each other. A frame that holds `k` rows knows that no row worse than its worst one
can be in the answer. It says so in a `RuntimeBound` on the first key, and the scans of all frames leave such rows out,
often a whole block at a time by its zone map. A row equal on the first key stays, and so does one whose key is NULL.
This needs a first key that is a `LONG`, `DOUBLE` or timestamp column of the table, and filters and expressions that
cannot fail: a row left out must not hide an error.

`LateReadCursor` takes over when the limit is at most 10,000, the input is a scan or a filtered scan, and there is a
column the sort does not need. It scans only the columns of the keys and the filter, plus each row's position:
`partition << 40 | row`. After the sort it fetches the rest for the rows that won.

`LIMIT -n` over a scan, filtered or projected, is read from the end. The scan runs newest first, which is table order
turned round, ties included. `LimitCursor` stops it after `n` rows, and `ReversedCursor` turns those back, so the rows
before them are never read. The filters and expressions must not be able to fail, as a row left unread must not hide an
error. In every other case `LimitCursor` reads the whole input and keeps the pages of the last `n` rows; so it does for
bounds that leave out rows at the end. It does too when `n` is more than a page and more than 1/32 of the scan's rows
before filters (`Executor.TAIL_SHARE`): turning so many pages twice costs more than the rows left unread save. That
share is known only once the table is open, so `EXPLAIN` notes
`read from the end unless over 1/32 of the scan` for a limit of more than a page.

A limit of at most a page, from either end, over a scan that no condition thins out is read by the query's thread alone
(`LimitCursor.stopsWithinAPage`). The workers would read whole frames, twelve on eleven threads, for a page of rows.

### 2.8 Joins

![A hash join builds one table from the right input, then the frames of the left input probe it side by side and their pages leave in frame order](../images/pkg-exec-join.svg)

`JoinCursor` reads its right input whole at the first `next`. Then it streams the left one. Rows come out in the order
of the left input, and for one left row in the order of the right.

- **By hash**, when the condition is one `=` or `IS NOT DISTINCT FROM` between an expression of the left and one of the
  right that are stored alike. Under `=` the right's rows with a NULL key are taken out of their chain once it is built,
  so no left row finds them. A key that is a column is read where it is; a computed one is evaluated once per row, and
  only when nothing in it can fail (`Functions.neverFails`), as a hash join computes keys that a loop would never reach.
  The right's computed keys stay in memory beside its rows: for a long text that is a second copy, which the loop does
  not need. Equal keys hang together in a chain. `build` fills the chains from the last row back, so a chain reads in
  input order.
- **By loop** otherwise. The condition is evaluated for each left row over each page of the right side.

**By key and time span**, `SpanJoinCursor` runs an inner or left join whose condition names keys and bounds the right's
designated timestamp by values of the left row (`KeySpan`), when the right is a segment in time order that cannot fail.
It holds the right rows grouped by key in time order (`KeyedRows`). A left row finds its rows there by binary search, and
what the condition has besides the keys and the span is tested for each pair found.

A right of more than 65,536 rows, and at least eight times the left's, is not read whole:

1. The left is read first and held, at most 65,536 rows, and each row's span is computed. `KeySpans` joins the spans of
   each key that meet.
2. The right's scan takes the spans of all keys as its ranges, at most 64, the closest ones made one. Each frame keeps the
   rows that lie in a span of their own key.

Step 2 needs the key as well as the time: on the wind farm's data the spans of 215 events cover half of the 6.2 million
readings, and 2 % of them are of the right turbine. Any other right is read whole first, and the left streams in frames.
An inner join by a LONG or timestamp key bounds the scan of a filtered left whose table has more than an eighth of the
right's rows, as a hash join does. It reads the right's first key alone for that, before the left, and takes the lowest
and the highest (`KeyRange`). A right with a filter is read whole first instead, or its filter would run twice.
When the right rows find no room or have more than a million keys, `JoinCursor` runs instead. The executor makes the
choice, so a filter right above an inner join can give the span. See [ADR 0039](../adr/0039-cdb-span-joins.md).

A join that finds no match hands out no page, so it asks for a cancel inside its own loops: at each right page of the
loop, and every 1,024 steps along the chains.

A left join fills the right columns with NULL where no row matches. An inner or cross join with an empty right side ends
at once and reads no left row.

In parallel (`FrameJoin`) the frames share the finished table and only read it. In an inner hash join whose left
key is a plain LONG or timestamp column of a scan, the lowest and the highest right key bound that scan (`RuntimeBound`),
so it skips the blocks whose keys all lie outside. A key that the left computes, or a left that is itself a join, is not
bounded. Rows with a NULL key still come through, as `IS NOT DISTINCT FROM` matches them; under `=` they then find
nothing. A join can make far more rows than it
reads, so a worker keeps at most 65,536 result rows per frame. Past that, or without memory to read ahead, the frame is
joined again by the query's thread, page by page.

**ASOF JOIN** first says where its left starts: a segment by its scan, another input by its first row. `AsOfRight` then
skips the right rows no left row can reach. With a tolerance it starts that much earlier. Without one, and with no key or
one `SYMBOL`, it looks for the last row of each key in the newest four frames before the start, and goes on with the
later rows. When a key is missing there, for any other key, and when at most a frame of rows lies before the start, it
reads the right as it is: a longer look back could cost more than that.

The join runs one of two ways, with the same answer. Over a left segment, `AsOfFramesCursor` reads the
right side first into an `AsOfTable`: per key, its rows in time order. The left's frames then search that
table on the pool, each through an `AsOfProbeCursor`, and leave in frame order. The pages and the table are
counted as pages read ahead, of which a streamed query has 2 MiB. When there is no room for them, when the
right has more than 65,536 rows (`MOST_RIGHT_ROWS`), or when it fails or has too many keys, the pages read so far go to
`AsOfJoinCursor`, which reads the rest. So a `LIMIT` waits for a few frames of a large right side at most. A `GROUP BY`
above takes the joined frames when the first way runs, and reads the merge's pages on one thread otherwise, so the last
digits of a double sum may differ between the two.

`AsOfJoinCursor` walks both inputs together in time order, on one thread. For each key it remembers the last
right row not after the left row's time. Every left row gives exactly one row. Up to 1,000,000 keys are remembered, and
their table counts in the query's memory, as the rows it points at do. See [ADR 0019](../adr/0019-cdb-asof-join.md).

### 2.9 LATEST ON, windows, sets and JSON

**`LatestOnCursor`** keeps the newest row per key; of two rows with the same time, the later one. When the input is a
scan and the time is the designated timestamp, it reads from the newest frame backwards, and the first row seen of a
key is the answer. With one `SYMBOL` key the read also stops once every symbol of the dictionary was seen, and NULL
where the column may hold one. Its first 4 frames run on the query's thread, enough to find every key of a table with
few keys. Only then does the pool get the rest.

**`WindowCursor`** reads its input whole. A call with `PARTITION BY` runs one task per partition on the pool. Each task
sorts its own rows and writes only their results. Results that are text or arrays are written by the query's thread
alone, because they share one buffer. The query's memory counts the rows, the table that tells the partitions apart,
and what the aggregates of the partitions hold.

**`SetOpCursor`** streams `UNION` and `UNION ALL`. For `EXCEPT` and `INTERSECT` it first reads the right side into a
set.

**`JsonEachCursor`** gives one row per element of an array or member of an object, in document order. Its other columns
repeat the input row; long texts are shared, not copied, per element.

### 2.10 Changing rows

![UPDATE replaces column files, DELETE and REPLACE WHERE drop a partition and append the kept rows; untouched partitions keep their files](../images/pkg-exec-rewrite.svg)

`InsertRunner` takes the table's writer, opens each source query, and appends its pages. It checks for a cancel at each
page and once more just before the commit. The source reads the table as it was before the insert, so
`INSERT INTO t SELECT … FROM t` ends.

`TableWriter.putPage` takes a page whole, column by column, when every value can be kept as it is. It answers false when
one needs a conversion or a check, or may be refused; the page then goes row by row, so a refusal names its row. A text
that arrives as a number of a file's dictionary is stored once for all the rows that have it. A direct commit writes and
forces its files on the query's pool, through `WriteFrames`. An interrupt of that wait counts as a failed disk operation.

`Executor.openWhole` opens the source for this. It leaves out the casts between `SYMBOL` and `VARCHAR` that the planner
adds for the table's columns, as both hold the same texts.

In the row by row way a text goes to the writer as bytes, through `TableWriter.putUtf8`. When that answers false,
`TableChange.put` passes a `String`: for a JSON or UUID column, and for bytes that may be half of a surrogate pair,
which the writer refuses.

`UpdateRunner` and `DeleteRunner` take the writer first, for which they wait up to 30 s, and only then open a reader.
No other commit can fall between those two. The `IN` subqueries of the statement have run before that, on snapshots
taken earlier. `rewritePartitions` then goes partition by partition. `UPDATE` treats each part of one
([cdb, section 5.3](../cdb.md#53-partitions)) alone, `DELETE` takes them together:

1. `matches` reads only the condition's columns. No match: the partition keeps its files.
2. `UPDATE` writes the assigned columns, and the generated columns that read one of them, for the whole part.
   The other columns keep their files. New values are computed only for the rows that match.
3. `DELETE` drops the partition, all its parts, and appends the rows that stay.
4. One commit publishes everything. Without a single match it rolls back.

A table without partitions has nothing to drop, so it is emptied and written again. `DELETE` without `WHERE` is a
truncate.

`ReplaceRunner.remove` does the same for the range of `REPLACE WHERE`, but finds the rows by a search on the sorted time
column. It refuses a detached partition in the range, and `check` refuses a new row whose time is NULL or outside the
range, which would be there twice after a second run ([ADR 0029](../adr/0029-cdb-replace-where.md)).

`ColumnRunner` drops or renames a column without writing a row: each partition gets a new version that shares the
files. `AlterRunner` adds columns, changes a TTL or a JSON schema, and turns compression on or off. `DropRunner` empties
or drops a table or its partitions, and detaches, attaches, compresses or decompresses partitions.

**How long an answer waits for the disk.** With the scoped value `InsertRunner.DURABLE` true, an insert waits up to
10 s until the disk has its rows. It gives the writer back before it waits, so the next insert is not held up. When
a rewrite cannot learn whether its commit is safe, it throws `CommitInDoubtException` and does not guess.

### 2.11 A backup

`BackupRunner` writes a new data folder. It takes the name first by creating the empty folder, then builds a sibling
named `<folder>.tmp-<random>`. Each table is copied from one snapshot, in commits of 262,144 rows. A detached
Parquet file goes over whole, through the store's `importDetachedParquet`. Materialised views come after all other
tables, each with its stored rows and with the ranges it has yet to compute. The last step renames the sibling over the
empty folder. So the folder is empty or complete, never half. A failure or a cancel removes both.

It refuses a relative path, a path inside the data root and a folder that exists. A restore is the same code, called by
`EngineSetup` for `CdbServe`, with the backup as its source.

### 2.12 Reading and refreshing a view

A [materialised view](../cdb-sql.md#114-materialised-views) has stored rows, and the store knows which time ranges of
its tables have changed since ([store](store.md), 2.12). `ViewSpans` turns such a range into buckets of the view, and a
bucket back into the rows its query needs.

**A read** arrives as a `ViewScan`. `ViewReads` cuts the time range the query asks for into pieces in time order:

| Piece | Rows come from |
|---|---|
| nothing marked | a scan of the view's table |
| marked | the view's query, with its tables narrowed to the rows those buckets need |

A view with nothing marked is read as one scan, like a table. A commit can fall between the look at the marks and the
snapshots of the tables. So `ViewReads` compares the version of the marks once its cursors stand, and starts again when
it moved, three times at most. Whatever the view's refresh clause, it also hands the computed ranges to the refresher.
It hands over ranges and not rows, because a refresh reads its own snapshots and stores what is true then. `explain`
prints the `ViewScan`, the scan of the stored rows and the whole query under it, not the pieces.

**A plan after a column change.** When a table's columns change, the views that read it are due to be planned again
([store](store.md#212-what-a-view-has-yet-to-compute), 2.12). `ViewRunner.planChanged` does it, before anything goes by
the view's state: in a read, in `EXPLAIN`, in `materialized_views()` and in `REFRESH`. A view whose query no longer
gives its columns becomes `invalid`. One whose query does again becomes valid, and is marked whole. A view that release
1.16.0 stored with a bucket of no unit, such as `'1-'`, is listed as `invalid` too, but is not read from its stored rows:
each read and refresh of it is refused with that reason, until it is dropped and created again; `EXPLAIN` still shows
its plan. The statement that
changed the columns plans the views too (`ViewRunner.changeColumns`). The line-protocol appender does not: it leaves
them to the refresher, which is told of every such change. A read also notes the number each view got when it was made.
When the view was dropped or made again before the cursors stand, the read is refused with `Store.DefinitionChanged`,
and `Cdb` plans the statement again.

**A refresh** is `ViewRunner`'s work. It computes the marked buckets one partition at a time, and replaces them in the
view's table as `REPLACE WHERE` does, in one commit each. It works under the limit of query memory, and halves the range
when the memory is refused. A partition that fails otherwise stays marked, the older ones are tried all the same, and the
first failure is thrown at the end. `ViewRefresher` calls it in the background: when a table of an `ON COMMIT` view changed, when
a bucket of an `ON CLOSE` view has ended, on the timer of `EVERY`, and for the ranges that reads handed over. Why it is
split this way: [ADR 0035](../adr/0035-cdb-materialised-views.md).

### 2.13 Threads and locks

The package creates one thread, `cdb-view-refresher-<root>`, in `ViewRefresher`. In each pass it first plans the views
it was told of, then runs one refresh after another. It takes a view's writer from the store as any statement does.
Whatever one view throws, in a plan or a refresh, is logged and tried again after 1 s, then after twice as long each
time, up to 60 s. The thread ends only when the store closes. A cursor belongs to one thread.

| Shared between threads | Why that is safe |
|---|---|
| the snapshot of a `FrameSource` | nobody writes to it; it closes after the job and every frame's cursor |
| a join's right table | finished before the job starts, then only read |
| a window's input pages and the arrays of results | the input is only read; each task writes the rows of its own partition |
| the bytes of pages and partial tables made ahead (`AheadPages`) | two atomic counters |
| the kept frames of a `SharedRows` | a frame's pages are set once, through an atomic array, and then only read |
| a table being changed | the store's lease: one writer at a time |

A query, an `INSERT` and a backup ask for a cancel at every page or frame, through `QueryContext.check()`. `SortCursor`
and `WindowCursor` also ask while they sort, merge and compute what they hold: at least once every 1,024 rows or so,
and before each partition. An `UPDATE` or a `DELETE` asks before its rewrite starts and while its subqueries run. Once
the rewrite has begun, only a `LIKE` over long texts asks; a cancel there drops what was written, and the table stays as
it was.

### 2.14 What must stay true

- The answer is the same on any number of threads: same rows, same order, same bits. Merge in frame order, always.
  Another plan for the same question may round a sum of DOUBLEs in another way ([agg](agg.md), 2.4).
- A page from `next()` is never written again. A page from `borrow()` is used or copied before the next call.
- `close()` closes the job, then the pages read ahead, then the snapshot.
- An operator that keeps rows, or a table of keys, holds a `QueryMemory` account and states its bytes as it grows
  ([ADR 0023](../adr/0023-cdb-query-memory.md)). The rows an `UPDATE` or a `DELETE` rewrites are not counted.
- A change takes the writer before the snapshot it rewrites, and publishes with one commit.
- `explain` says what `build` does.

## 3. The classes

| Class | Role |
|---|---|
| `Executor` | the entry: a plan to a tree of cursors, to a runner, or to the text of `EXPLAIN` |
| `Subqueries` | runs the `IN` subqueries of a plan before its cursors are built |
| `Frames` | cuts a scan into frames of at most 65,536 rows inside one partition, and inside one span when the scan has spans |
| `FrameSource` | one snapshot and its frames; opens a frame's scan, filters and projections |
| `FrameInput` | rows cut in frames, each read on any thread; a `FrameSource` is one, `StagedFrames` another |
| `StagedFrames` | the frames of another input, each through one more step, such as a filter or a projection |
| `FramedCursor` | a cursor whose rows the operator above may take frame by frame (`frames()`) |
| `FrameStageCursor` | a filter or a projection over a `FramedCursor`: on each frame, or on the query's thread |
| `SharedRows` | the rows of a `WITH` query read more than once, kept from the first use for the others |
| `ScanCursor` | reads a table: selects by terms, then copies the columns needed |
| `ExchangeCursor` | hands out the pages of parallel frames in frame order |
| `AheadPages` | counts the bytes of pages and partial tables made before their turn |
| `ScanFilter` | the part of a filter its scan decides: by dictionary value, or on the filter's own columns |
| `FilterCursor` | keeps the rows whose condition is true, packed into full pages |
| `ProjectCursor` | computes the output columns, passing plain ones on |
| `RangeStop` | where a page stops when a row's value leaves its range: the rows before it go on, the error follows |
| `RangedInput` | the input of an operator that gathers rows: it ends at the row whose value leaves its range, and the error comes after the rows gathered |
| `LimitCursor` | cuts the rows by position, from the start or from the end, and closes its input early; leaving out the last `b` rows, it holds a page only until `b` rows follow it |
| `ReversedCursor` | the rows of its input from last to first, for a limit read from the end |
| `JsonEachCursor` | one row per element of a JSON value |
| `EachRows` | a subquery over each outer row's JSON elements, a page of outer rows at once |
| `GroupByCursor` | `GROUP BY` and aggregates without keys, in order of first appearance |
| `SampleByCursor` | aggregates per time bucket and key, with `FILL` |
| `DistinctCursor` | each row once, streamed; its nested `FramePartials` also serves set operations and `LATEST ON` |
| `SetOpCursor` | `UNION`, `UNION ALL`, `EXCEPT`, `INTERSECT` |
| `LatestOnCursor` | the newest row per key, read backwards where that ends sooner |
| `SortCursor` | `ORDER BY`, whole or the first `k` rows |
| `LateReadCursor` | `ORDER BY` with a small limit: reads the wide columns for the winners only |
| `RuntimeBound` | bounds a running operator puts on a column, which the scans below it read |
| `WindowCursor` | window functions over the whole input |
| `JoinCursor` | inner, left and cross joins, by hash or by loop |
| `AsOfJoinCursor` | the last right row at each left row's time, by one merge |
| `AsOfFramesCursor`, `AsOfProbeCursor` | the same over the left's frames, on the pool |
| `AsOfTable`, `AsOfTimes` | the right rows by key and time; how the two sides' times compare |
| `AsOfRight` | the right side from where the left starts |
| `SpanJoinCursor`, `KeySpans` | a join on keys and a span of time; the spans by key |
| `KeyRange` | the lowest and the highest right key, which bound the left's scan |
| `KeyedRows` | the rows of one side of a join by key, in input order |
| `ReadAgain` | a side of a join again from its first row, after the join changed its way |
| `Rows` | compares, hashes and copies single rows; the three meanings of equal |
| `RowsPacker` | copies rows into a page until it is full |
| `RowsBuffer` | many rows by number, their bytes counted |
| `RowsSet` | distinct whole rows |
| `AggTable` | groups and their totals; merges the tables of frames |
| `AggKeys` | a key to its group number |
| `AggBuckets` | the start of the time bucket a row falls in, from nanoseconds to years |
| `AggSort` | a stable sort of row numbers by any comparison |
| `InsertRunner` | `INSERT`, with the wait for the disk |
| `UpdateRunner` | `UPDATE` |
| `TableChange` | what the runners share: the wait for the writer, the confirmed commit, the rewrite, the row copying |
| `DeleteRunner` | `DELETE` |
| `ReplaceRunner` | takes out the rows of a `REPLACE WHERE` range |
| `AlterRunner` | adds columns, sets a TTL, compression or a JSON schema |
| `ColumnRunner` | drops or renames a column by sharing files |
| `DropRunner` | `TRUNCATE`, `DROP TABLE`, `DROP PARTITION`, and detaching, attaching, compressing and decompressing partitions |
| `BackupRunner` | copies a data root to a new folder, for a backup and for a restore |
| `ViewSpans` | from the changed ranges of a table to the buckets of a view, and back to the rows those buckets need |
| `ViewReads` | turns the read of a view into a scan of its table and runs of its query, by time |
| `ViewRunner` | makes, drops and refreshes a materialised view, and plans it again when columns changed |
| `ViewRefresher` | the thread that refreshes views in the background |

## 4. Where to change what

Most tests are in the same package; `CdbArchitectureTest`, `QueryMemoryLimitTest` and `SharedWithTest` are in
`dev.marregui.cdb`. Two are worth a run after any change here: `ParallelEquivalenceTest` compares the parallel with the
serial answer, and `SqlDifferentialTest` compares random queries with the answers of DuckDB.

| To do this | Start here | The tests that hold it |
|---|---|---|
| add a plan node | `Executor.build`, `noteQuery` | `ExecutorExplainTest`, `SqlDifferentialTest` |
| make an operator parallel | `Executor.parallel`, `FrameSource.submit` | `ParallelEquivalenceTest`, `ParallelLifecycleTest` |
| let a cursor borrow | its call of `borrow()`, the list in `CdbArchitectureTest` | `PageBorrowTest`, `CdbArchitectureTest` |
| speed up a scan's terms | `ScanCursor.select`, `reorder` | `ScanCursorTest`, `ShiftingSelectivityTest`, `ScanTermsCorruptTextTest` |
| change how groups are found | `AggKeys`, `AggTable.add` | `AggSymbolKeyTest`, `AggTableMergeTest`, `GroupLimitTest` |
| add a bucket unit or a fill | `AggBuckets`, `SampleByCursor.layOutFill` | `AggBucketsTest`, `SampleByCursorTest`, `SampleByRunsTest` |
| change an order or a limit | `SortCursor`, `LateReadCursor.applies` | `SortCursorTest`, `SortCursorTopKTest`, `LateReadSortTest`, `RuntimeBoundTest`, `ParallelSortTest` |
| change what a scan decides of its filter | `ScanFilter.of` | `ScanFilterTest`, `ParallelEquivalenceTest`, `SampleByLatestCursorTest` |
| change a limit from the end | `Executor.lastRows`, `ReversedCursor` | `LimitCursorTest`, `ReversedCursorTest`, `TailLimitTest` |
| change a join | `JoinCursor`, `SpanJoinCursor`, `AsOfJoinCursor`, `AsOfFramesCursor`, `AsOfRight` | `SpanJoinTest`, `AsOfRightTest`, `JoinCursorTest`, `JoinKeyBoundTest`, `ParallelJoinWindowTest`, `AsOfJoinTest`, `AsOfFramesCursorTest` |
| change what a repeated `WITH` query keeps | `SharedRows`; `Sharing` in `internal.planner` for which are shared | `SharedRowsTest`, `SharedWithTest` |
| change `LATEST ON` | `LatestOnCursor.newestFirst` | `LatestOnCursorDifferentialTest`, `LatestOnEarlyStopTest` |
| add a window function | `WindowCursor` | `WindowCursorTest`, `WindowValueFunctionsTest`, `WindowNullOrderTest` |
| change what a rewrite touches | `TableChange.rewritePartitions`, `ReplaceRunner.keep` | `RowsUpdateTest`, `DeleteRunnerTest`, `ReplaceWhereTest` |
| change a backup | `BackupRunner.run` | `BackupRunnerTest`, `BackupRestoreTest`, `ViewBackupTest` |
| change which buckets a changed row reaches | `ViewSpans`, with `ViewPlanner` in `internal.planner` | `ViewSpansTest`, `ViewMappingTest` |
| keep more rows in an operator | `RowsBuffer`, or a `QueryMemory.hold()` of its own | `QueryMemoryLimitTest` |

## Where next

- [The package `internal.exec.pool`](exec-pool.md): how the frames get their threads.
- [cdb internals](../modules/cdb.md): the path of a whole query and of a commit.
- [cdb SQL](../cdb-sql.md): what each statement means to its user.
- [ADR 0005](../adr/0005-cdb-parallel-queries.md): why queries are cut into frames and merged in order.

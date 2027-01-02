# The package `internal.agg`

![The hash table and the window ask Aggregates for an Accumulator; five families of them, and Select under percentiles](../images/pkg-agg-map.svg)

**In one paragraph.** This package folds many rows into one value: `count`, `sum`, `avg`, `min`, `percentile_cont` and
the other aggregates. One *accumulator* computes one aggregate for all groups of a query at once. It adds rows, merges
with an accumulator that saw other rows, and writes each group's result. The operators of `internal.exec` make
accumulators through `Aggregates.create`, and the planner asks `Aggregates.cannotFail`. The package reads vectors of
`internal.vector` and the bound tree of `internal.plan`, and shares its rules for averages and extremes with
`internal.expr`.

## 1. What it does

| Its duty | What it leaves to others |
|---|---|
| picks the accumulator for an aggregate and its argument's type | the names, the types they return and when they can fail: `Aggregate` in [expr](expr.md) |
| keeps the state of every group, and adds rows to it | finding a row's group: `AggTable` and `AggKeys` in `internal.exec` |
| merges the states two threads computed | which thread computes what, and in which order parts are merged: [exec.pool](exec-pool.md) and `AggTable` |
| writes a group's result into a vector | sorting, filtering and cutting the result: `internal.exec` |
| says how many bytes its state takes | counting them: `QueryMemory` in [vector](vector.md) |
| hashes, compares and keeps values of any type but arrays and `BINARY` as keys (`Values`) | the hash table over them: `AggKeys` |

> **Learn: state per group.** Count cars by colour as they pass. You do not write down every car. You keep one number
> per colour and add one to it. That number is the *state*. For an average you need two, the sum and the count. cdb does
> the same: a table of a billion rows with five symbols needs five states, not a billion. Some questions need more. For
> a middle value you must keep all the values.

## 2. How it works

### 2.1 The life of an accumulator

Groups are numbers: 0, 1, 2 and so on, in the order they were first seen. An accumulator keeps arrays indexed by that
number, so `AvgAccumulator` is one `double[]` of sums and one `long[]` of counts, not an object per group.

An operator calls, page after page:

1. `ensure(groups)` makes room for all groups known so far. New ones start empty.
2. `addAll(groups, value, size)` adds each row of the page to its group, or `addRange(group, value, from, to)` adds a
   run of rows to one group.
3. `heapBytes()` says what the state takes now. The operator reports it to the query's memory account.
4. `write(group, out, row)` writes a group's result, when all rows are in.

`AggTable` chooses between the two ways of adding page by page. A table ordered by symbol has long runs of one group;
when runs average four rows or more, `addRange` lets the accumulator loop over an array with nothing to look up. The
answer is the same either way, and a test compares both with adding row by row.

An aggregate with `OVER`, such as a running `sum`, uses the same accumulators. `WindowCursor` adds a row, writes the
result and adds the next row, so writing must not end the state.

### 2.2 Which accumulator

`Aggregates.create` takes the bound aggregate and switches on its name and its argument's type. Only the first argument
is a value read per row. A second or third, such as the 0.9 of `percentile_cont(price, 0.9)`, is a constant read here,
once.

Some requests are refused:

- `DISTINCT` in any aggregate but `count`,
- a fraction outside 0 to 1, a precision outside 0 to 5, or one that is not a constant,
- `min` and `max` of a BOOLEAN, an array or a BINARY, and distinct counts of the last two, which have no order or no
  key.

NULLs are left out of every sum, count, extreme and percentile, those of a BOOLEAN too. `first` and `last` take them as
they come, and `json_array_agg` writes `null`. `count(*)` has no argument and counts rows. A group without any value
gives NULL, or 0 for a count.

### 2.3 Two threads, one answer

![Two frames of rows, their states per symbol, and the merged states: the group numbers differ between frames](../images/pkg-agg-groups.svg)

A large table is read in frames, and each frame fills an `AggTable` of its own. `AggTable.merge` then joins them, one
frame after the other. The same symbol may be group 1 in one table and group 0 in the next, so it first finds, for each
group of the later table, the group with the same key here. Then it calls `merge(into, from, fromGroup)` on every
accumulator.

So an accumulator must hold a state that can be merged. An average is not one: the average of two averages is wrong
when the groups differ in size. A sum and a count are. `VarianceAccumulator` holds a count, a mean and a sum of squares,
for which a merge rule exists too. `FirstLastAccumulator` relies on the order: `first` keeps what it has, `last` takes
the later frame's.

> **Learn: decimal sums depend on the order.** A `double` keeps about 16 digits. Add 1 to 100,000,000,000,000,000 and
> the 1 is lost. Take the large number away again and you get 0, not 1. In another order the answer is 1. So adding the
> same numbers in another grouping can change the result. cdb cuts the frames and merges them in the same order
> each time, so a query gives the same bits whichever thread finishes first.

### 2.4 Sums, averages and extremes

- `sum` of LONGs adds in 128 bits, two `long`s a group, so neither the order of the rows nor the frames change the
  answer. A total past the range of a LONG, or equal to its NULL, fails, as `+` does.
- `sum` and `avg` of DOUBLEs take a run of 32 rows or more of one group through `Vector.sum`: eight sums side by side,
  every eighth value to each, added up at the end. A run whose sums are not all finite, as with a NULL in it, is added
  again row by row. Shorter runs and single rows are added in input order. How the rows fall into runs depends on the
  data and the plan, so two plans may differ in the last digits, and one plan run twice over the same data never does.
- `avg` is a sum in `double` and a count, for LONGs too. `Signatures` refuses `sum` and `avg` of times.
- `min` and `max` keep one value per group. Texts are compared as `String.compareTo` does. A text is copied out of its
  page, because the page is reused.
- `stddev` and `variance` move a mean along with each value, so they never subtract two huge sums. The DOUBLE form also
  scales very large and very small values, so a square neither passes the range of a `double` nor is lost as 0.
- `array_elem_sum` and its relatives fold arrays by position: the first elements with each other, the second with each
  other. An array that is shorter takes no part in the positions it lacks.
- `json_array_agg` and `json_object_agg` keep the JSON text built so far, one buffer a group. They ask the query's
  memory before a buffer is made or grows, and count the buffer's fixed cost too.

### 2.5 Counting distinct values

![The hash table of count(distinct): pairs of group and value in one array of slots, and a chain per group for a merge](../images/pkg-agg-distinct.svg)

A set of values per group would be an object per group, and most groups are small. `LongCountDistinctAccumulator` keeps
one hash table for all of them. An entry is a pair, the group and the value. A row looks for its pair: when it is there,
nothing happens; when it is not, it goes into the first free slot and the group's count grows by one. The table starts
at 64 slots and doubles when more than half are taken. It asks the query's memory for the larger arrays before it makes
them, so a table too large for the budget is a refused query and not a full heap.

To merge, one must list the pairs of one group. The table then builds *chains*: for each group its first slot, and for
each slot the next one of the same group. They are built only when a merge asks for them.

`TextCountDistinctAccumulator` counts texts in the same kind of table. A slot holds the text's hash, the text, and its
key when the value came from the SYMBOL dictionary the table saw first. Two values that both have a key are compared by
key, and any other pair by text. So one count may meet symbols of two tables and plain texts.

### 2.6 Percentiles

![percentile_cont halfway between two values, and kthDouble narrowing 10,000 prices to one bucket of 25](../images/pkg-agg-select.svg)

A percentile asks for the value at a *rank*, a place in sorted order. These accumulators keep every value of a group in
a list, and `write` finds the rank. That takes 8 bytes a value, and all of it counts as the query's memory.

Sorting the list would do, but it does more than was asked. `Select.kthDouble` finds the value at one rank and orders
only what it must. While 4,096 values or more are left, it reads 11 bits of each number, counts how many fall into each
bucket, and keeps only the bucket that holds the rank. Below that it splits around a pivot, and the last 16 values are
sorted by insertion.

When frames are merged, a list of 512 values or more is not copied. `DoubleLists` and `LongLists` keep it as it is,
beside the lists of the same group from other frames. Once the last frame is in, `openSettle` says how much memory the
joined lists can take, and `settle` joins a group's lists, finds its rank and lets the lists go. A single list is used
as it is. Different groups may be settled on different threads, so `AggTable` spreads them over the query pool. `write`
then only copies the results out. A value that must be refused is left to `write`, so the error comes where it always
came.

| Function | What it gives |
|---|---|
| `percentile_disc` | a value of the group: the one at the rank |
| `percentile_cont` | between two neighbours, in proportion: `Select` finds the lower one, and the upper one is the smallest value after it |
| `approx_percentile`, `approx_median` over a LONG | the largest value that the precision cannot tell apart from the one at the rank (the smallest for percentile 0); a negative value is refused |
| the same over a DOUBLE | the exact value |

An infinite DOUBLE is a value like any other. Between an infinity and a finite number `percentile_cont` gives that
infinity. Between the two infinities there is no number, and the answer is NULL.

The approximate ones over a LONG answer as a histogram with `precision` digits does. They keep all values
all the same, so they are no cheaper than the exact ones.

### 2.7 Keys and kept values

`Values` is a growable column: one array, indexed by group. `AggKeys` keeps the keys of the groups in it, and
`FirstLastAccumulator` the value of each group. It decides when two keys are the same. NULL equals NULL here, so all
rows without a symbol make one group. This is `IS NOT DISTINCT FROM`, not `=`. It differs from it in two places:

- −0.0 and 0.0 are two keys, because `Values` compares the bits of a DOUBLE.
- Arrays are refused as keys.

A text that `Values` copied out of a page counts in the query's memory. The text of a SYMBOL is usually the dictionary's
own, which costs the query nothing. From the first SYMBOL without a key on, `Values` counts every text it holds.

### 2.8 Threads and locks

| State | Guarded by |
|---|---|
| an accumulator, a `Values` | nothing: one thread uses it at a time |
| the state of a frame | its frame's thread until the job hands it over, then the thread that merges |

There is no lock in this package. A thread passes a finished table on through the query pool, whose hand-over makes the
writes visible.

### 2.9 What must stay true

- `addAll`, `addRange` and `add` give the same result for the same rows.
- `merge` reads the other accumulator and leaves its results as they are. An accumulator is never merged with itself.
- A merge takes the later rows from the other side. Whoever merges must go in frame order.
- `ensure` runs before a group number is used.
- `heapBytes` grows with the state, the fixed cost of an object kept per group included. The memory limit knows
  nothing else of it, but for the JSON and `array_elem_*` accumulators, which also ask before they grow.
- `cannotFail` answers true only for an aggregate that no row can make fail. The planner moves filters on its word.

## 3. The classes

| Class | Role |
|---|---|
| `Accumulator` | The interface: `ensure`, `add`, `addAll`, `addRange`, `heapBytes`, `merge`, `write`. |
| `Aggregates` | The entry: `create` and `cannotFail`; writes a number in the type of the result column. |
| `Values` | A growable column of keys or kept values; hash, equality and order of values. |
| `Select` | The value at one rank of a list, without sorting it. |
| `CountAccumulator` | `count(*)` and `count(x)`. |
| `LongSumAccumulator` | `sum` of LONGs. |
| `DoubleSumAccumulator` | `sum` of DOUBLEs; long runs by `Vector.sum`. |
| `AvgAccumulator` | `avg`: a sum and a count. |
| `VarianceAccumulator` | `variance`, `stddev` and their sample and population forms. |
| `LongMinMaxAccumulator` | `min` and `max` of LONGs and times. |
| `DoubleMinMaxAccumulator` | `min` and `max` of DOUBLEs. |
| `TextMinMaxAccumulator` | `min` and `max` of texts. |
| `UuidMinMaxAccumulator` | `min` and `max` of UUIDs, in the order of their text. |
| `FirstLastAccumulator` | `first` and `last` of any type. |
| `LongCountDistinctAccumulator` | `count(DISTINCT x)` where a value fits in one or two `long`s. |
| `TextCountDistinctAccumulator` | `count(DISTINCT x)` of texts, compared by key where both have one from the same dictionary. |
| `LongPercentileAccumulator` | `percentile_disc` and the approximate percentiles of LONGs. |
| `DoublePercentileAccumulator` | The same of DOUBLEs. |
| `ContinuousPercentileAccumulator` | `percentile_cont`. |
| `DoubleLists`, `LongLists` | The values of each group under a percentile: one growing list, and the long lists taken over from other frames. |
| `ArrayElementAccumulator` | `array_elem_sum`, `array_elem_avg`, `array_elem_min`, `array_elem_max`. |
| `JsonAccumulator` | `json_array_agg` and `json_object_agg`. |

## 4. Where to change what

| To do this | Start here | The tests that hold it |
|---|---|---|
| add an aggregate | its entry in `Aggregate`, its case in `Aggregates.create`, a class that implements `Accumulator` | `AggregateEntriesTest`, `AggregatesTest`, `AccumulatorDifferentialTest`, `AccumulatorMergeTest` |
| make adding faster | `addAll` and `addRange` of the accumulator; `AggTable` in `internal.exec` picks one | `AccumulatorDifferentialTest` |
| change how parts are merged | `merge` of the accumulator | `AccumulatorMergeTest`, `AggTableMergeTest`, `ParallelEquivalenceTest` |
| change percentiles | `Select`, then `settle` and `write` of the percentile accumulators | `SelectRadixTest`, `PercentileContTest`, `ValueListGrowthTest`, `AccumulatorMergeTest` |
| change when two keys are one group | `Values.equal`, `Values.sameAs` and `Values.hash`, all three | `AggSymbolKeyTest`, `SqlQuestDbRulesTest`, `SetOpCursorTest` |
| say that an aggregate cannot fail | its entry in `Aggregate` | `AggregatesCannotFailTest` |

## Where next

- [vector](vector.md): the pages that rows arrive in, and the memory account.
- [expr](expr.md): how the argument of an aggregate is computed.
- [exec.pool](exec-pool.md): why parts are merged in frame order.
- [SQL §6](../cdb-sql.md#6-aggregates-and-group-by-fold-many-rows-into-one): aggregates as a user sees them.

# The package `internal.vector`

![Operators, functions and the store meet at Cursor, Page and Vector; QueryMemory counts what a query holds](../images/pkg-vector-map.svg)

**In one paragraph.** This package gives rows their shape in memory. A *page* holds up to 1,024 rows, and holds them by
column: one *vector* per column, one array per vector. An operator hands pages to the next one through a *cursor*. The
store fills vectors from its files, `internal.expr` and `internal.agg` read them, and `internal.exec` moves them. The
package also keeps the account of a query's memory, and the reading and writing of dates. It calls only the value types
of the API (`CdbType`, `CdbException`, `CdbCancel`, `Uuids`, `Timestamps`).

## 1. What it does

| Its duty | What it leaves to others |
|---|---|
| defines `Cursor`, the one way operators pass rows | the operators themselves: `internal.exec` |
| holds a page of rows as typed arrays, and says when it is full | where the rows come from: `Version` in `internal.store.partition` |
| holds texts and arrays without one object per value | the texts behind a SYMBOL key: the store implements `SymbolDictionary` |
| lends a page and takes it back, so one page serves a whole scan | deciding who may borrow: a test keeps the list |
| counts what each query holds and refuses the one too many | counting: each operator reports what it keeps |
| reads text as numbers and times, and writes times as text | what a cast does with a text it cannot read: [expr](expr.md) |

> **Learn: rows by column.** Think of a class list with names, ages and heights. To find the average height you want
> the heights next to each other on one sheet, not thirty cards you must turn over one by one. A processor works the
> same way: it reads neighbouring numbers fast and jumps slowly. cdb keeps each column of a page in an array of its own,
> so a sum over `price` walks one `double[]` and touches nothing else.

## 2. How it works

### 2.1 A page and its vectors

![Four rows of ts, sym, price and note as arrays: SYMBOL keys point into a dictionary, two notes share their bytes](../images/pkg-vector-page.svg)

A `Page` is an array of `Vector`s and a `size`. Values at `size` and beyond mean nothing, and nobody may
read them.

A `Vector` has a type and, for that type, one kind of storage:

| Type | Storage | NULL |
|---|---|---|
| LONG, TIMESTAMP, TIMESTAMP_NS | `long[]` | `Long.MIN_VALUE` |
| DOUBLE | `double[]` | NaN |
| BOOLEAN | `byte[]`, 0 for false and 1 for true | 3, `NULL_BOOLEAN` |
| UUID | `long[]`, two per value | the two halves that `Uuids.isNull` knows |
| SYMBOL, VARCHAR, JSON | a `TextColumn` | length −1 |
| DOUBLE_ARRAY, LONG_ARRAY | an `ArrayColumn` | length −1 |
| BINARY | a `BinaryColumn` | length −1 |

No extra bitmap says which values are NULL. That keeps every loop to one array, and it has a price: the smallest LONG
cannot be stored as a number, and a DOUBLE that is not a number reads as NULL.

A BOOLEAN's byte is two bits. The low one is the value, the high one says NULL, so `and`, `or` and `not` need no branch.
`getBits` and `setBits` move the byte as it is. `getBoolean` answers false for NULL: code that has to tell the two apart
asks `isNull` or takes the byte.

The store copies numbers, times, UUIDs, symbol keys and BOOLEANs in bulk: `Version.read` calls `readLongs`,
`readDoubles`, `readUuids`, `readSymbols` or `readBooleans`, which copy a run of values out of a mapped file into the array. It sets
texts, arrays and bytes one by one.

A [compressed column](store-partition.md) is not laid out as an array, so there is nothing to copy. It implements
`ColumnSource`, whose methods `longs`, `doubles` and `keys` write a run of values straight into the vector's array, and
`readLongs`, `readDoubles` and `readSymbols` take one in place of a mapped file.

`Vector.sum` adds a range of DOUBLEs in eight sums side by side, which a processor can do at once. The order of adding
is then another one, and so may be the last digits ([agg](agg.md), 2.4).

### 2.2 Texts, arrays and bytes: one byte array for all

A `TextColumn`, an `ArrayColumn` and a `BinaryColumn` keep their bytes in a `VariableColumn`: one growing `byte[]`, and
per value a start and a length. A page of a thousand notes is three arrays, not a thousand `String`s. Text is UTF-8. An
array's elements take 8 bytes each, in the order the store's files have them, so a read copies bytes and converts
nothing.

Three rules keep that array small:

- **Equal neighbours share.** A value copied within the column points at the bytes that are there already. A text of
  4,096 bytes or more that equals the one before it does too. A join that repeats one long text in every row holds it
  once.
- **Garbage goes when room is short.** A value written over leaves its old bytes behind. When the array is full,
  `reserve` counts the bytes still in use. If they and the new value fill at most half of it, it only compacts them.
  Otherwise the array doubles, or grows to what is needed when that is more. In a passing page it stops at the page's
  960 KiB and room for the new value.
- **A large array asks first.** Before an array of more than 1 MiB is made, `reserve` asks `QueryMemory`. A vector that
  the query keeps asks for the room it needs. A vector of a passing page is refused only when that one array would be
  larger than the whole budget.

A SYMBOL value is usually no text at all but an `int` key into the column's `SymbolDictionary`. The first keyed value
binds the vector to its dictionary. A value from another dictionary is then stored as text beside the keys. Two values
compare by key only when both have one and both come from the same dictionary. Otherwise their texts are compared.
A VARCHAR column read from a file that keeps its texts in a dictionary may carry keys too (`Vector.ofKeyed`), but only
for a reader that asks for `symbolKey`.

`TextColumn` compares and hashes the UTF-8 bytes without making a `String`, and gives the same order as
`String.compareTo`. Every hash in the operators' tables of user values comes from `Hashing`: 64 bits, mixed so that any
bit of a value reaches the low bits that pick a slot, and started from a number drawn at random when the process
starts. So nobody can prepare values that all fall on one slot. A text hashes alike as bytes, as a `String` and as a
dictionary key, so a hash table may mix values that arrive as bytes with values it holds as strings.
A dictionary keeps the hashes of its keys (`SymbolDictionary.hashOf`), so a symbol's text is not read again for each
row.

### 2.3 When a page is full

An operator fills a page until `isFull()`. There are two bounds:

- 1,024 rows (`Page.CAPACITY`), or
- 960 KiB of texts, arrays and bytes (`Page.TEXT_BYTES`). The last row may pass it, so a longer value still has a page.
  The first document that `json_each` repeats in a page does not count.

The second bound exists because some rows are wide. Without it, a thousand rows with a 1 MB document each would make one
page of a gigabyte. The number stays below 1 MiB because the garbage collector G1 gives a large array whole regions.
On a heap of 512 MiB a region is 1 MiB, and an array just past one region takes two.

An operator that copies runs of rows asks `rowsTaken(source, …)` how many still fit. That is at least one while the
page is not full. Rows that share a text count it once.

So every cursor may return short pages, and no reader may assume 1,024 rows.

### 2.4 Giving a page and lending one

![next() hands out a new page each time; borrow() refills one page, or under -ea poisons it and hands out another](../images/pkg-vector-loan.svg)

`Cursor.next()` gives a page away. The cursor never touches it again, so a result can keep it without a copy.

`Cursor.borrow()` lends one. The page is valid until the next `borrow`, `next` or `close` on that cursor, which may
write over it. The lender calls `Page.relend`, which empties the page and hands the same arrays out again. A scan of a
million rows can so run in one page.

A kept loan is a nasty bug: the answer is wrong, and only sometimes. Two things guard against it. `CdbArchitectureTest`
names the operators that may call `borrow`, twelve classes of `internal.exec`. And when Java runs with assertions
(`-ea`), as in the tests, `relend` does not reuse the page. It fills it with *poison* and hands out a fresh one. A
number, a time or a SYMBOL gets a value no real page gives; a BOOLEAN becomes true, a text, an array or a `BINARY`
empty. An operator that kept the page then reads wrong values every time, not only sometimes.

A page that an operator does keep goes through `trimmed()`: when more than half of its memory is room for rows it does
not have, a copy without the spare room takes its place.

### 2.5 The memory a query holds

![The questions QueryMemory asks when an operator adds bytes: free, fits, could fit alone, oldest](../images/pkg-vector-memory.svg)

All queries of the process share one budget: half of the largest heap, unless the server's options set another. Every
statement runs inside `QueryMemory.scoped`, which gives it an account. The account is a `ScopedValue`, so any code on
the query's threads finds it with `QueryMemory.current()`. A worker of the query pool joins it through `within`.

An operator that keeps rows makes a `Holding` with `QueryMemory.hold()` and reports to it: `set(bytes)` for what its
structure takes now, or `add(bytes)` for what came on top. When more is needed, the picture's four questions follow:

1. **Is it small?** A query's first 1 MiB draws nothing from the budget. A query for one row runs even when others have
   used the budget up.
2. **Is there room?** Then the bytes are counted and the query goes on.
3. **Could it fit alone?** If the query needs more than the whole limit, waiting is pointless. It is refused at once.
4. **Is it the oldest?** The oldest running query that draws on the budget waits up to 5 seconds and looks again every
   2 ms. Every other query is refused at once.

The fourth rule is why the server does not lock up. If two half-done queries both waited for the other's memory, both
would wait for ever. Only one waits, and the others end and give theirs back.

> **Learn: one may wait.** Two cooks share four eggs. Each needs three and holds two. If both wait for one more egg,
> nobody ever eats. The kitchen's rule is: the cook who started first may wait, the other puts the eggs back and starts
> again later. cdb does the same with bytes. The refused query gets an error that says other queries use the memory.

Four cases bend the rules:

- **Reading ahead** never refuses. `addAhead` answers false when the budget is full or the query's pages read ahead
  would pass a quarter of it, or 2 MiB for a query that streams its rows if that is less. The pages all queries read
  ahead share that quarter too. The reader stops, and the page is read later. The rows of a `WITH` query kept for its
  next use count here as well (`addKept`), up to `mostKeptBytes`.
- **The partial tables of a total** never refuse either. `addPartial` takes room in that quarter, then in the budget
  while no more than half of it is in use, then in the query's first 1 MiB, and then answers false. The table is dropped
  and made again in its turn.
- **Sending** gives up the place in line. From the first row handed to a receiver, `startSending` stops the query from
  being the oldest for others, because a slow receiver could keep them out for as long as it likes. When it needs memory
  itself, it stands in line again.
- **The end** settles the account. `settle` sets what a query holds to what its caller still keeps, and `scoped` sets it
  to zero.

Not counted are pages an operator only passes on, the rows an `UPDATE` or a `DELETE` rewrites, and what the store holds
for all queries together.

### 2.6 Dates and texts

`Civil` turns microseconds since 1970 into years, months and days and back, in UTC. It adds months (31 January plus one
month is the last day of February), cuts a time to a step, and reads and writes ISO text. Digits past the sixth after
the second are dropped for a TIMESTAMP. `parseNanos` keeps nine for a TIMESTAMP_NS and gives NULL when there are more.

`TextValues` reads a text as a BOOLEAN, a DOUBLE, a LONG or a time and never throws. A text that is none is NULL. The
words of a BOOLEAN are in [the SQL guide](../cdb-sql.md#144-types-and-casts). NULL itself stays NULL: the cast asks
before it reads. Who wants an error instead must ask for one, as comparisons in [expr](expr.md) do.

### 2.7 Threads and locks

| State | Guarded by |
|---|---|
| a `Cursor`, a `Page`, a `Vector` | nothing: one thread uses it at a time |
| a query's account: `held`, `ahead`, `sending`, `waiting` | the lock of the `QueryMemory` object; several threads of one query may add |
| the budget's counter of drawn bytes | an atomic number that `draw` moves by compare-and-set |
| the set of running queries, by age | a concurrent sorted set |

A query that waits for memory holds no lock of its account while it sleeps. A cancel or an interrupt ends the wait.

### 2.8 What must stay true

- A page given by `next` is never written again by its cursor. Results are kept without a copy because of this.
- A borrowed page is dead after the next call. What must live on is copied.
- `next` never returns an empty page. Null means the end.
- A key means something only together with its dictionary. Compare keys of two vectors only after comparing the
  dictionaries.
- The same text has the same hash, whether it is a key, bytes or a `String`.
- A hash is good for one run of the process. It is never stored or sent, and no row's place in an answer depends on it.
  `-Dcdb.hash.seed` fixes the seed for a test.
- A dictionary never gives a key another text. It only grows.
- What a `Holding` counts is given back when the statement ends, also when it fails.

## 3. The classes

| Class | Role |
|---|---|
| `Cursor` | The interface of every operator: `fields`, `next`, `borrow`, `close`. |
| `Page` | Up to 1,024 rows by column. `isFull`, `rowsTaken`, `trimmed`, `relend`, `poison`. |
| `Vector` | One column's values in the storage of its type; NULL rules, bulk reads, copies, comparison of texts. |
| `Field` | A column's name and type. |
| `ColumnSource` | A column that decodes runs of its values into a vector's arrays. The store's compressed columns implement it. |
| `Hashing` | The one hash of user values: of a number, a UUID, a text, and of several together. |
| `VariableColumn` | The bytes of a column whose values differ in length: sharing, growing, compacting. |
| `TextColumn` | The texts of a SYMBOL, VARCHAR or JSON vector: keys or UTF-8, equality, order, hash. |
| `ArrayColumn` | The arrays of a DOUBLE_ARRAY or LONG_ARRAY vector: 8 bytes per element. |
| `BinaryColumn` | The values of a BINARY vector: bytes, never read as text. |
| `SymbolDictionary` | What a SYMBOL column's key means: key to text and back. The store implements it. |
| `QueryMemory` | One query's account on the process's budget. Its nested `Holding` is one structure's share of the account. |
| `Civil` | Calendar arithmetic in UTC, and times as ISO text. |
| `TextValues` | A text read as a BOOLEAN, a DOUBLE, a LONG or a time; NULL when it is none. |

## 4. Where to change what

| To do this | Start here | The tests that hold it |
|---|---|---|
| add a column type | the storage switch in `Vector`'s constructor, then every switch the compiler reports | `UuidTest`, `ArrayTest`, `TimestampNsTest` show what a type must answer |
| change how texts are stored or shared | `VariableColumn.reserve`, `TextColumn.setText` | `TextColumnTest`, `ArrayColumnTest` |
| change when a page is full | `Page.textRoom`, `Page.rowsTaken` | `PageBytesTest` |
| let another operator borrow pages | read ADR 0009, then the list in `CdbArchitectureTest` | `CdbArchitectureTest`, `PageBorrowTest`, the Gradle task `testPageReuse` |
| count what a new operator keeps | `QueryMemory.hold`, with `RowsBuffer` in `internal.exec` as an example | `QueryMemoryShapesTest`, `QueryMemoryLimitTest` |
| change who waits and who is refused | `QueryMemory.await`, `QueryMemory.fits` | `QueryMemoryTest`, `QueryMemoryFairnessTest` |

## Where next

- [expr](expr.md): the functions that read and fill vectors.
- [agg](agg.md): the aggregates that add them up.
- [ADR 0009](../adr/0009-cdb-page-borrow.md): why pages are lent, and how a kept one is caught.
- [ADR 0023](../adr/0023-cdb-query-memory.md): why queries share a budget, and why only the oldest waits.
- [cdb §9.1](../cdb.md#91-query-memory): the option that sets the budget.

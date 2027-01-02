# The package `internal.sql`

![The parser turns text into tokens with the Lexer and tokens into an Ast; nobody has looked at a table yet](../images/pkg-sql-map.svg)

**In one paragraph.** This package reads SQL text and answers a tree, or says where the text is wrong. The `Lexer`
cuts the text into words, numbers and symbols. The `Parser` puts them together by the rules of the grammar and builds
an `Ast`. Nobody asks a table anything here: `SELECT nothing FROM nowhere` is parsed without complaint. `Cdb` calls
`Parser.parse` first for every statement, and gives the tree to `internal.planner`. The server parses too, to find out
what a statement does before it lets it run. The package uses `internal.json` for JSON inside SQL, and the names
of types and partition actions. It opens no table.

## 1. What it does

| Its duty | What it leaves to others |
|---|---|
| decides whether the text is one statement of the grammar | whether the tables, columns and functions exist: `internal.planner` |
| builds the tree, with the right order of the operators | types, and what an operator does: `Binder` |
| gives the position of every error, and of every node | showing it: `CdbException.position()` and the server |
| refuses text nested too deep for a thread's stack | the memory and time of a query: `QueryMemory`, `CdbCancel` |
| writes a name so that it can be read back (`nameText`) | the rest of `SHOW CREATE TABLE`: `Listings` |

> **Learn: from letters to a tree.** Read "the old man's hat". You see letters, make words from them, and then you see
> that "old" belongs to "man" and "hat" to all of it. You did two jobs: you cut the text into words, and you found out
> which word belongs to which. A computer does these jobs one after the other. The first is called *lexing*, the
> second *parsing*. The result is a tree: the hat on top, the man under it, "old" under the man.

## 2. How it works

### 2.1 Text to tokens

![Ten tokens of a short query with their offsets, and three brackets that mean two things](../images/pkg-sql-tokens.svg)

`Lexer.tokenize(sql)` goes through the text once and answers a list of tokens. A token has a kind, its text, and where
it starts and ends. The kinds are `WORD`, `QUOTED`, `STRING`, `NUMBER`, `SYMBOL`, `JSON_LITERAL`, and `END` as the
last one.

- A word is not yet a keyword. `Lexer` does not know that `select` is special; the parser asks for it where it expects
  it.
- In `'it''s'` and `"a ""b"""` a doubled quote stands for one, and the token holds the clean text.
- For symbols the longest one wins: `->>` is tried before `->`, and `->` before `-`.
- Blanks and comments (`--` and `/* */`) give no token. A comment or a text that never ends is refused where it
  starts.

One character is harder than all others. In `tags[1]` a bracket reads one element of an array. In `doc = [1, 2]` it
starts a piece of JSON, which should be one token. `SqlJson` knows the difference: it looks back in the text, and after
a value `[` reads an element; elsewhere it starts JSON. Inside a lambda `[` always belongs to a path. To know where a
lambda begins and ends, `SqlJson` is told about every symbol the lexer passes. The PostgreSQL port uses it too, through
`JsonLiterals` of `internal.entry`, when it looks for parameters like `$1` in a text, so both agree on what is JSON.

### 2.2 Tokens to a tree

`Parser` has one method per rule of the grammar, and the methods call each other. This is called *recursive descent*.
It looks at the next token, sometimes at a few more, and never goes back.

`statement()` looks at the first word: `create`, `update`, `insert` and so on lead to a method each. Everything else is
a query. A query goes down through `with`, `ordered` (`ORDER BY`, `LIMIT` and `OFFSET`), `union`, `intersect`, `operand`
and `select`. Because `intersect` is called by `union`, `a UNION b INTERSECT c` means `a UNION (b INTERSECT c)`.

After the statement there may be one semicolon and then nothing. `SELECT 1; SELECT 2` is refused: cdb runs one
statement at a time.

Some statements have a short way and a long way to say the same thing. The parser makes one tree for both, so the
planner sees fewer kinds:

| Written | The tree has |
|---|---|
| `trades` | `SELECT * FROM trades` |
| `a <> b` | the operator `!=` |
| `a IS DISTINCT FROM b`, `a IS NOT TRUE` | the operator `distinct_from`; with a second operand of `TRUE` |
| `a BETWEEN SYMMETRIC b AND c` | a call of `between_symmetric` |
| `information_schema.columns` | a table function with that name |
| `json_any(doc, x => x > lim)` | a call of `doc`, the compiled condition (a `JsonPredicate`), and the column `lim` |

### 2.3 Which operator comes first

![The rules call each other from the loosest operator to the tightest, so the tree of price+1*2>7 AND NOT late OR vip has OR on top](../images/pkg-sql-ladder.svg)

Each strength of operator is a method, and each calls the next stronger one for its operands:

`expression` (OR) → `and` → `not` → `predicate` (comparisons, `IN`, `BETWEEN`, `LIKE`, `IS`) → `concat` (`||`, `->`,
`->>`) → `additive` → `multiplicative` → `unary` → `cast` (`::`, `[ ]`) → `primary` (a value, a name, a call,
brackets).

So `price+1*2` needs no table of strengths. `additive` asks `multiplicative` for its right side, and gets `1*2` as one
piece.

The minus sign has one special rule. `-9223372036854775808` is a number that fits a `LONG`, but the same number without
the minus does not. `unary` therefore reads a minus and a number together as one negative number, except where a cast
follows: in `-1::LONG` the cast is done first, and then the minus.

### 2.4 How deep a text may go

Every open bracket is a Java method calling itself again, and a thread's stack is not endless. The parser counts in
`deeper()` and stops at 256 levels (`MAX_DEPTH`): "cannot parse an expression nested or chained past the depth limit".
Each operator of a long chain counts too, `a + b + c + …`, because a chain is a deep tree, and so does each `EXPLAIN` in
front of a statement. An operator stands above everything the chain has so far, so `((a + b) + c) + d` and `a * b + c`
count all their operators, while two long operands side by side count only as the deeper one. A `WITH` query counts
where its name is read, as if it stood there in brackets (`readTable`): in `WITH a AS (…), b AS (SELECT * FROM a), …` each
one is a level deeper than the one it reads. The planner walks the tree in the same way later, and goes from a name into
its `WITH` query, so this one limit protects it as well.

### 2.5 The tree

`Ast` is a set of records in four sealed families: `Ast.Statement`, `Ast.QueryBody`, `Ast.From` and `Ast.Expr`. Names of
tables and columns are kept as written; function names are made lower case, and type names upper case. Nothing says
whether `price` is a column, which type it has, or whether `foo(1)` exists. Most nodes keep `pos`, their place in the
text, so that the planner can point at the right word when it finds that a column is missing. `CREATE MATERIALIZED VIEW`
keeps the text of its query as well as its tree, since the store keeps the text.

### 2.6 Errors

Every refusal is a `CdbException` with a position counted from 0. The usual one says what would have been right:

```
SELECT price FORM trades
unexpected token [expected=end of statement, found=trades, position=18]
```

Look at the word it names: `trades`, not `FORM`. The parser took `FORM` as another name for `price`, as in `price AS
form`, which is good SQL. The first word that fits nowhere is the one after it. Every character outside printable ASCII,
also a letter such as `é`, is shown by its number, `U+XXXX`.

### 2.7 Names in quotes

`Parser.nameText(name)` is the way back: it writes a name so that the parser reads the same name again. `price` stays
as it is. `order` is a reserved word, so it becomes `"order"`, and `two words` becomes `"two words"`. `SHOW CREATE
TABLE` uses it.

### 2.8 Hints from the PostgreSQL port

A `$1` that no value was put in for is an unexpected character, and `Lexer` refuses it where it stands, like any other
first error of a text. Only in a statement that creates a view is it a token of its own (`Lexer.Kind.PARAMETER`):
`Parser` then refuses it with `cannot create a materialized view with a parameter: write its value`.

A PostgreSQL client may send a statement with holes (`$1`) and the values apart. The server puts the values in as SQL
text and then parses. In three cases the text alone is not enough, and the server says more in its
[`StatementOptions`](request.md), which `Cdb` binds to a scoped value around the call:

| Scoped value of `Parser` | What it tells |
|---|---|
| `WIRE_TEXTS` | how a plain text that meets an array or a `BINARY` is to be read as one, and which texts are parameters without a type, whose own bytes a `BINARY` takes |
| `PARAMETER_NULL_TYPES` | at this position stands a parameter that is NULL, and its type |
| `DESCRIBE_PARAMETER_END` | the client asks only for the columns; here a parameter was put in, and its value is not known |

`WireTexts`, what the first one holds, is in [`internal.request`](request.md). Without the server none is bound, and the text means what it says.

### 2.9 Threads

`Lexer`, `Parser` and `SqlJson` are made for one text and used by one thread. They share nothing, so any number of
statements are parsed at once without a lock. The tree is never changed after it is built.

### 2.10 What must stay true

- The parser never asks the store. It must give the same tree for the same text, whatever tables exist.
- In expressions and queries, every loop that builds a chain and every rule that calls itself counts with `deeper()`.
- An error has a position. A refusal without one leaves the user to search a long statement by eye.
- `nameText` and `Lexer` agree on what a plain word is. Else a printed `CREATE TABLE` could not be run.
- `SqlJson` alone decides where JSON starts. The lexer and the PostgreSQL port must not each have their own idea.

## 3. The classes

| Class | Role |
|---|---|
| `Parser` | The grammar: one method per rule, from `statement()` to `primary()`. `parse(sql)` is the entrance, `nameText(name)` the way back for names. |
| `Lexer` | Cuts the text into tokens. Used by `Parser` only. |
| `Ast` | The tree: 20 kinds of statement, query bodies, what stands in `FROM`, and 13 kinds of expression. |
| `SqlJson` | Finds where a piece of JSON starts and ends inside SQL, and tells an array's bracket from a JSON one. The PostgreSQL port uses it through `JsonLiterals`. |

## 4. Where to change what

| To do this | Start here | The tests that hold it |
|---|---|---|
| add a statement | a record in `Ast.Statement`, a branch in `Parser.statement` | `ParserTest`, `ParserColumnTest`, `ParserDestructiveTest`, `ParserViewTest` |
| add an operator | the method of its strength in `Parser`; a new symbol also in `Lexer` | `ParserTest`, `LexerTest` |
| add a clause to `SELECT` | `Parser.select`, `Parser.selectTail`, `Ast.Select` | `ParserTest`, `CorpusParseTest` |
| change the depth limit | `Parser.MAX_DEPTH`; its comment tells how it was measured | `ParserDepthTest` |
| change how JSON or an array is written | `SqlJson.start`, `Parser.arrayLiteral` | `JsonSqlTest`, `ArrayTest`, `JsonLambdaTest` |
| improve an error message | `Parser.unexpected`, or the rule that refuses | `ParserTest`, `PgErrorPositionTest` |

## Where next

- [cdb SQL, the grammar](../cdb-sql.md#142-grammar): every rule in one place.
- [cdb SQL, lexical rules](../cdb-sql.md#143-lexical-rules): words, numbers, texts.
- [The package `internal.plan`](plan.md): the tree after names and types are found.
- [cdb internals](../modules/cdb.md): the path of a whole query.

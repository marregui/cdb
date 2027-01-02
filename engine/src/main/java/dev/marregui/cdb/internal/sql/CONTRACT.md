# Contract: `dev.marregui.cdb.internal.sql`

**Given a text, the package answers the tree of the one statement it holds, or refuses it with a message and the place
in the text. The same text always gives the same answer: no table, no clock and no setting is looked at. It also writes
a name so that it reads back as the same name.**

This file specifies the package; the Java beside it is one implementation. An implementation is correct when it obeys
every rule here and gives the results of section 9. Rules have permanent ids. Each links to the line that implements it
and to a test that holds it; "no test here" means that no test of this package does. Section 12 lists the known traps
and gaps.

![The parser turns text into tokens with the Lexer and tokens into an Ast; nobody has looked at a table yet](../../../../../../../../../docs/images/pkg-sql-map.svg)

| To learn | Read |
|---|---|
| why the package is built this way | [its page](../../../../../../../../../docs/packages/sql.md), which teaches; this file only binds |
| which statements exist | [the grammar](../../../../../../../../../docs/cdb-sql.md#142-grammar), which is part of this contract and is not repeated here |
| what goes in and what comes out | [1](#1-inputs), [2](#2-outputs) |
| how a text is cut into tokens, and where JSON starts | [3](#3-rules-tokens), [4](#4-rules-json-in-a-statement) |
| how tokens become a tree | [5](#5-rules-statements-and-names), [6](#6-rules-operators), [7](#7-rules-what-the-tree-says) |
| what a refusal says | [7, refusals](#refusals) |
| how to call it: before, result, on failure | [8](#8-interface) |
| how to rebuild the package | [8](#8-interface) to [11](#11-rebuilding-the-package) |
| what is wrong or unproven today | [12](#12-known-traps-and-gaps) |

## 1. Inputs

| Input | From | What the package relies on |
|---|---|---|
| the text of a statement | `Cdb`, the server, a materialised view's stored query | nothing: any `String` is allowed, and is answered or refused. Its length is the caller's to limit |
| `WIRE_TEXTS`, a scoped value | `Cdb`, for a statement of the PostgreSQL port | which literals of the text a client sent as parameters, by the offset of their token |
| `PARAMETER_NULL_TYPES`, a scoped value | the same | the type of a parameter that is NULL, by the offset of its `NULL` |
| `DESCRIBE_PARAMETER_END`, a scoped value | the same, when a client asks only for the columns | where a parameter that starts at an offset ends, or −1 |
| a name | `SHOW CREATE TABLE`, in `Listings` | nothing: any `String` |

The three scoped values are bound around the call, by [`StatementOptions`](../request/StatementOptions.java). When none
is bound, the text means what it says. Each function must answer the same for the same offset during one parse.

**Used from other packages.**

| Type | Relied on for |
|---|---|
| [`Json`](../json/Json.java) | Where a JSON value ends, and whether it is one |
| [`JsonPredicate`](../json/JsonPredicate.java), [`JsonOperand`](../json/JsonOperand.java), [`JsonPath`](../json/JsonPath.java), [`JsonNumber`](../json/JsonNumber.java), [`TextPattern`](../json/TextPattern.java) | The condition that a JSON lambda becomes |
| [`WireTexts`](../request/WireTexts.java) | The port's knowledge of its parameters |
| [`CdbType`](../../CdbType.java), [`PartitionAction`](../store/schema/PartitionAction.java) | The name of a type; what is done to a partition |
| [`CdbException`](../../CdbException.java) | Every refusal |

## 2. Outputs

| The caller gets | It means |
|---|---|
| an [`Ast.Statement`](Ast.java) | the text is one statement of the grammar. Its tables, columns, functions and types may not exist |
| a `CdbException` with a `position()` | the text is no statement of the grammar, or one that cdb knows and does not run. The position is an offset in the text, from 0 |
| a name as a statement writes it (`nameText`) | R42 |
| whether a text makes a materialised view (`createsView`) | R43 |

No other exception leaves the package, whatever the text, and no tree is too deep for the code that walks it (R24).

## 3. Rules: tokens

![Ten tokens of a short query with their offsets, and three brackets that mean two things](../../../../../../../../../docs/images/pkg-sql-tokens.svg)

| Rule | | Code | Test |
|---|---|---|---|
| **R1** | **The whole text is cut before the grammar is looked at.** So what is no token is refused first, also when it stands behind an error of the grammar. Tokens keep the order of the text; the last one is `END`, at the text's length | [`tokenize:37`](Lexer.java#L37) | [`aStatementsFirstErrorIsTheOneNamed:124`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserViewTest.java#L124) |
| **R2** | **Between tokens** stand white space (`Character.isWhitespace`), `--` up to the next line feed, and `/*` up to the next `*/`. They give no token. Comments do not nest. One that never ends is refused where it opens; `--` may end with the text | [`skipBlanks:122`](Lexer.java#L122) | [`commentsAndQuotedIdentifiers:102`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/LexerTest.java#L102), [`errorPositions:111`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/LexerTest.java#L111) |
| **R3** | **A word** starts with a letter (`Character.isLetter`) or `_`, and goes on with letters, digits, `_` and `$`. It is kept as written. The characters are Java's `char`s: a letter past U+FFFF is two of them, and starts no word | [`isWord:74`](Lexer.java#L74) | [`words:127`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/LexerTest.java#L127) |
| **R4** | **A string** stands in `'…'`, **a quoted name** in `"…"`. A doubled quote is one quote. The token's text is the value, without the quotes. A backslash is a character like any other | [`quoted:184`](Lexer.java#L184) | [`operatorsAndStrings:17`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/LexerTest.java#L17) |
| **R5** | **A number** is digits, with a fraction, an exponent or both; or a whole number after `0x`, `0o` or `0b`. `_` may stand between two digits, and after those prefixes. The digits after the point may be missing: `1.` is 1.0. Digits alone may end in `L` or `l`. The token's text has no `_`, no suffix, and is decimal. It has no sign | [`number:209`](Lexer.java#L209), [`whole:261`](Lexer.java#L261) | [`groupedDigits:44`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/LexerTest.java#L44), [`wholeNumbersOfAnotherBase:54`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/LexerTest.java#L54), [`longSuffix:82`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/LexerTest.java#L82), [`invalidNumbers:75`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/LexerTest.java#L75) |
| **R6** | A decimal number ends where its digits do, and a word may follow without a space: `1h` is `1` and `h`. Not a word that starts with `_`, `l` or `L`, nor one with `e` when no digit follows it: `1_a`, `1liter` and `1ex` are invalid numbers | [`number:209`](Lexer.java#L209) | [`numbers:31`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/LexerTest.java#L31) |
| **R7** | **A symbol** is the longest of `->>` `===` `!==`, then `<=` `>=` `!=` `<>` `\|\|` `::` `->` `=>` `?.` `&&`, then one of `=<>+-*/%(),.;[]!`. A lone `:` is a symbol only inside `[ ]` and outside a JSON lambda, where it parts the bounds of a slice | [`symbol:314`](Lexer.java#L314) | [`operatorsAndStrings:17`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/LexerTest.java#L17), [`aRefusedStatementSaysWhatAndWhere:267`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/SqlErrorsTest.java#L267) |
| **R8** | **`$1`** is a token only when the first words are `CREATE MATERIALIZED VIEW`, with one `EXPLAIN` before them or none. R39 then refuses it by name. Elsewhere `$` is an unexpected character | [`next:142`](Lexer.java#L142) | [`aStatementsFirstErrorIsTheOneNamed:124`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserViewTest.java#L124) |

## 4. Rules: JSON in a statement

One token holds a whole JSON value. [`SqlJson`](SqlJson.java) decides where one starts, for the lexer and for the
PostgreSQL port, which looks for `$1` outside of them.

| Rule | | Code | Test |
|---|---|---|---|
| **R9** | **A JSON value starts** at `{`; at `[`, except after a value (R10) and in a lambda (R12); and at `json:` in any case of letters, except in a lambda, as the end of a longer word, and before a second `:`, so that `json::x` is a cast. Blanks may stand between `json:` and its value | [`start:28`](SqlJson.java#L28) | [`aTagWithoutAValueIsMalformed:14`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/SqlJsonTest.java#L14) |
| **R10** | **After a value** `[` reads an element. A value ends with a name that is not reserved, a quoted name, `END`, `)` or `]`. After a string, a number, another reserved word, a symbol or a JSON value, `[` starts JSON. Comments and blanks between the two change nothing | [`isAfterValue:122`](SqlJson.java#L122) | [`aCommentLeavesTheTokenBeforeIt:52`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/SqlJsonTest.java#L52), [`commentsLeaveTheTokenBeforeThemAsItIs:133`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/QuerySyntaxTest.java#L133) |
| **R11** | **It ends** where `Json` says. What is no JSON value is refused at the value, not at the tag, and so is a number or a word of JSON with a letter or digit right behind it | [`end:50`](SqlJson.java#L50), [`jsonLiteral:176`](Lexer.java#L176) | [`aRefusedStatementSaysWhatAndWhere:267`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/SqlErrorsTest.java#L267) |
| **R12** | **A lambda** reaches from `=>` to the `)` that closes the bracket it stands in. In it `[` belongs to a path, and `{` still starts JSON. Lambdas nest: the end of an inner one leaves the outer one open. A `;` ends every lambda and every bracket | [`punctuation:97`](SqlJson.java#L97) | [`eachSpellingKeepsItsElements:63`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/JsonLambdaSyntaxTest.java#L63) |
| **R13** | **A reader that goes on after a malformed value** calls `malformed`. Up to the value's last bracket, or the end of the text when it has none, no JSON starts and `inMalformed` is true; after a bare tag, up to the value | [`malformed:73`](SqlJson.java#L73) | [`noLiteralStartsInsideAMalformedContainer:37`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/SqlJsonTest.java#L37), [`aTagWithoutAValueIsMalformed:14`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/SqlJsonTest.java#L14) |

## 5. Rules: statements and names

| Rule | | Code | Test |
|---|---|---|---|
| **R14** | A text holds **one statement**, with one `;` behind it or none | [`parse:151`](Parser.java#L151) | [`commentsAndSemicolon:497`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L497) |
| **R15** | **The first words choose the rule of the grammar**, and no choice is taken back. What starts like no other statement is a query. `BACKUP` starts a statement only before `TO` or `DATABASE`, and `REFRESH` only before `MATERIALIZED VIEW` | [`statement:196`](Parser.java#L196) | [`backupAloneIsATableName:43`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserColumnTest.java#L43), [`wordsStayNamesInQueries:280`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserViewTest.java#L280) |
| **R16** | **A keyword** matches in any case of letters. A quoted name is never one | [`isWordAt:2049`](Parser.java#L2049) | [`createTable:505`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L505), [`malformedDropColumn:60`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserColumnTest.java#L60) |
| **R17** | **A reserved word** ([the list](../../../../../../../../../docs/cdb-sql.md#143-lexical-rules)) is no name without quotes, except after `AS` and, in an expression, after a dot. There, a word that `(` follows is a function, reserved or not; but not `NULL`, `TRUE`, `FALSE`, `CASE`, nor `NOT` where it can negate. A quoted name is never a function | [`isReserved:142`](Parser.java#L142), [`word:1419`](Parser.java#L1419), [`anyName:1993`](Parser.java#L1993) | [`malformedDropColumn:60`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserColumnTest.java#L60) |
| **R18** | **A name in single quotes** is allowed in `FROM`, and as the name of what `CREATE TABLE` and `CREATE MATERIALIZED VIEW` make. Nowhere else | [`createdName:747`](Parser.java#L747), [`fromItem:434`](Parser.java#L434) | [`quotedTableName:394`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L394), [`createWithANameInSingleQuotes:42`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserViewTest.java#L42) |
| **R19** | **Some keywords are names where the next token says so**: `NULLS` not before `FIRST` or `LAST`; `OFFSET` not before what may start a constant; `SYMMETRIC` before `AND` or an operator other than `(` and `-`; `TOLERANCE` not before a number or `-`; `ASOF` not before `JOIN`; `TIMESTAMP` not before `(`; `ARRAY` not before `[` | [`isOffset:575`](Parser.java#L575), [`isSymmetric:1276`](Parser.java#L1276), [`fromSuffix:539`](Parser.java#L539) | [`offsetIsAnAliasWhereNoConstantFollows:182`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L182), [`betweenSymmetric:99`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L99), [`orderItemsPlaceNulls:152`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L152), [`aWordIsAnAliasWhereItsClauseDoesNotFollow:81`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/QuerySyntaxTest.java#L81) |
| **R20** | **Set operations**: `INTERSECT` binds tighter than `UNION` and `EXCEPT`; equals go from left to right. An `ORDER BY`, `LIMIT` or `OFFSET` after the last operand belongs to the whole | [`union:315`](Parser.java#L315), [`intersect:330`](Parser.java#L330), [`ordered:279`](Parser.java#L279) | [`setOperationPrecedence:456`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L456), [`unionOrderAndLimit:443`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L443) |
| **R21** | **A query in brackets keeps its own order and limit**; what follows the bracket applies to its rows. When it has one of its own already, or starts with `WITH`, the tree is `SELECT *` from it | [`wrapped:168`](Parser.java#L168) | [`orderAfterLimitedQuery:466`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L466), [`whatFollowsAQueryInParenthesesAppliesToItsRows:61`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/QuerySyntaxTest.java#L61) |
| **R22** | `LIMIT` and `OFFSET` stand in either order, each once. `LIMIT a, b` with `OFFSET` is refused | [`limit:671`](Parser.java#L671) | [`limitAndOffset:166`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L166) |
| **R23** | **A unit** is a word whose case counts: `m` is a minute, `M` a month. In `SAMPLE BY` also `M` and `y`, in `TOLERANCE` and `REFRESH` also `w`. The intervals of `TOLERANCE` and `REFRESH` are above 0 and fit 64 bits of microseconds. Nanoseconds are cut to whole microseconds: `TOLERANCE 1n` is 0, and `REFRESH` refuses less than one. `SAMPLE BY 0h` parses, and the planner refuses it | [`sampleBy:598`](Parser.java#L598), [`fixedMicros:499`](Parser.java#L499), [`refreshMicros:810`](Parser.java#L810) | [`sampleBy:412`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L412), [`refreshClause:74`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserViewTest.java#L74), [`anIntervalUnderAMicrosecondIsShown:243`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserViewTest.java#L243) |
| **R24** | **Depth.** At most 256 levels. A level is a query or an expression inside another, with brackets or as an argument, a prefix operator, an `EXPLAIN`, a join, and each operator of a chain such as `a + b + c`. An operator of a chain stands a level above all that the chain has so far, so what its left operand holds counts too: `((1 + 1) + 1) + 1`, or `a * b + c`. Operands side by side do not add up: the deepest counts. A name or a number at the end of a branch is no level; an element of a list or an argument is an expression, and is one. **A `WITH` query counts where its name is read**, as the same query in brackets there does, so each query of a chain that reads the one before is a level above it, also when the main query reads none of them. A name is that of the nearest `WITH` query before it in scope, in any case of letters, as the planner resolves it. Level 257 is refused. The query and its expression take two, so 254 brackets around a number pass. Within the limit, parsing and planning fit a stack of 1 MiB. Lists are flat: an `IN` list, rows, columns, and the `AND` and `OR` of a lambda | [`deeper:2122`](Parser.java#L2122), [`MAX_DEPTH:116`](Parser.java#L116), [`readTable:2158`](Parser.java#L2158) | [`depthIsLimited:27`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserDepthTest.java#L27), [`aChainCountsTheDepthOfItsLeftOperand:58`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserDepthTest.java#L58), [`operandsSideBySideDoNotAddUp:90`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserDepthTest.java#L90), [`aChainOfWithQueriesIsAsDeepAsItsQueriesInBrackets:104`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserDepthTest.java#L104), [`withQueriesSideBySideDoNotAddUp:121`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserDepthTest.java#L121), [`aNameReadsTheNearestWithQuery:146`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserDepthTest.java#L146) |

## 6. Rules: operators

![The rules call each other from the loosest operator to the tightest, so the tree of price+1*2>7 AND NOT late OR vip has OR on top](../../../../../../../../../docs/images/pkg-sql-ladder.svg)

| Rule | | Code | Test |
|---|---|---|---|
| **R25** | **From loose to tight**: `OR`; `AND`; `NOT`; the comparisons, `IN`, `BETWEEN`, `LIKE`, `ILIKE`, `IS`; `\|\|` `->` `->>`; `+` `-`; `*` `/` `%`; the unary `-`; `::` and `[ ]`. Equals go from left to right, comparisons too: `1 = 2 = 3` is `(1 = 2) = 3` | [`expression:1153`](Parser.java#L1153), [`predicate:1193`](Parser.java#L1193), [`concat:1297`](Parser.java#L1297) | [`arithmeticPrecedence:46`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L46), [`logicalPrecedence:57`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L57), [`concatenation:89`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L89) |
| **R26** | `BETWEEN a AND b` takes its own `AND`; `a` and `b` are at the level of `\|\|` | [`negatable:1251`](Parser.java#L1251) | [`between:231`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L231) |
| **R27** | The right side of `IS [NOT] DISTINCT FROM` takes the comparisons, `IN`, `BETWEEN` and `LIKE` that follow it. A further `IS` applies to the whole | [`is:1224`](Parser.java#L1224) | [`distinctFrom:119`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L119) |
| **R28** | **A `-` directly before a number** makes a negative number, so that −2⁶³ can be written. Not when `::` follows: then the cast comes first, and the minus after it | [`unary:1337`](Parser.java#L1337) | [`negation:79`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L79) |
| **R29** | `x IN (SELECT …)` and `x IN (WITH …)` hold a query, any other bracket a list. Without a bracket there is one value | [`in:1281`](Parser.java#L1281) | [`inListAndSubquery:208`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L208), [`inInterval:222`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L222) |

## 7. Rules: what the tree says

| Rule | | Code | Test |
|---|---|---|---|
| **R30** | The tree depends on the text and the three scoped values alone. Nothing changes it after the parse, and no list of it can be changed | [`parse:151`](Parser.java#L151) | every test that compares a tree; that no list changes: no test here |
| **R31** | **Case.** Names of tables, columns and aliases stay as written. Names of functions, table functions and sources with a dot are lower case, and so are the words of `FILL`. Names of types and the partition unit are upper case | [`call:1383`](Parser.java#L1383), [`typeName:1913`](Parser.java#L1913) | [`castsAndCalls:280`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L280), [`createTable:505`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L505) |
| **R32** | **One tree for several spellings**, [listed below](#one-tree-for-several-spellings) | | |
| **R33** | **`pos`** is the offset where the node starts. For an operator between two operands, that is the start of the left one; for a join, of the first item of its `FROM`. A bracket around an expression is not counted: in `SELECT ((a))` the name is at 9. A statement's `pos` is that of its first keyword | [`predicate:1193`](Parser.java#L1193), [`from:387`](Parser.java#L387) | [`joins:321`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L321), [`arithmeticPrecedence:46`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L46) |
| **R34** | **A literal** holds a `Long`, a `Double`, a `String`, a `Boolean`, null, a `JsonLiteral`, or the `JsonPredicate` of a lambda. A number with a fraction or an exponent is a `Double`, any other a `Long`, and one that does not fit is refused as out of range | [`number:1938`](Parser.java#L1938), [`primary:1387`](Parser.java#L1387) | [`literals:69`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L69), [`aRefusedStatementSaysWhatAndWhere:267`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/SqlErrorsTest.java#L267) |
| **R35** | **A lambda**, in `json_any`, `json_all` and `json_filter`, becomes a call with these arguments: the array; the condition, which prints as the text of the lambda; then each column that the lambda reads, once. A word named before a `=>` around it is that element. Here case counts: `X` is not `x` | [`jsonArrayCall:1496`](Parser.java#L1496), [`Lambda.column:2198`](Parser.java#L2198) | [`aColumnIsReadFromItsRow:91`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/JsonLambdaSyntaxTest.java#L91) |
| **R36** | **The text of a view's query** is kept as written, from its first token to its last, with the comments between | [`createView:751`](Parser.java#L751) | [`queryTextIsAsWritten:84`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserViewTest.java#L84) |
| **R37** | **The text of a subquery in an expression** is its tokens with one space between, so that the planner can tell equal ones. Strings and quoted names keep their quotes, and a JSON value is written `JSON: ` and its text, with the tag or without | [`text:2008`](Parser.java#L2008) | [`scalarSubquery:303`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L303), [`theTextOfASubqueryTellsItsTokensApart:144`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/QuerySyntaxTest.java#L144) |
| **R38** | **Parameters in that text**: one that is NULL is `NULL::` and its type, except directly under a cast or a test for NULL; one without a type is the key that `WIRE_TEXTS` gives | [`text:2008`](Parser.java#L2008), [`omitNullType:1890`](Parser.java#L1890) | [`theTextOfASubqueryTellsItsTokensApart:144`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/QuerySyntaxTest.java#L144), [`aNullParameterUnderATestForNullHasNoType:177`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/QuerySyntaxTest.java#L177) |
| **R39** | **A view takes no parameter**, neither `$1` nor a literal that a scoped value calls one: it is refused where it stands, before the view's query is parsed, so also when an error of the grammar stands in front of it | [`refuseParameters:777`](Parser.java#L777) | [`aParameterIsRefusedAtItsPosition:150`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserViewTest.java#L150) |
| **R40** | While `DESCRIBE_PARAMETER_END` is bound, a parameter may stand after `IS` and `IS NOT` in the place of `NULL`: its value is not known yet. A number with letters behind it is refused where the parameter ends, when it ends inside | [`acceptDescribeParameter:1872`](Parser.java#L1872) | [`aNumberAfterAParameterIsRefusedAtItsEnd:278`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/SqlErrorsTest.java#L278); after `IS`: no test here |

### One tree for several spellings

| Written | The tree has | Test |
|---|---|---|
| `trades`, `tables()` | `SELECT * FROM` it | [`bareTable:478`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L478), [`tableFunctions:336`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L336) |
| `SELECT ALL x` | `SELECT x` | [`selectAll:201`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L201) |
| `a <> b` | the operator `!=` | [`notEqualsIsNormalised:38`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L38) |
| `a IS NOT DISTINCT FROM b`, `a IS DISTINCT FROM b` | the operators `not_distinct_from`, `distinct_from` | [`distinctFrom:119`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L119) |
| `a IS TRUE`, `a IS NOT UNKNOWN` | `not_distinct_from` with `true`; `distinct_from` with a NULL cast to BOOLEAN | [`truthTests:134`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L134) |
| `a BETWEEN SYMMETRIC b AND c` | a call of `between_symmetric`, under a `not` when negated. No statement can call that name, `distinct_from` or `not_distinct_from` itself | [`betweenSymmetric:99`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L99) |
| `CAST(a AS T)`, `a::T` | a cast to `T`; `DOUBLE PRECISION` is `DOUBLE`, `CHARACTER VARYING` is `VARCHAR`, and the time zone words of `TIMESTAMP` and `TIME` are dropped | [`castsAndCalls:280`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L280), [`typeNamesOfSeveralWords:102`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/QuerySyntaxTest.java#L102) |
| `ARRAY[1, 2]`, `a[1]`, `a[1:2]` | calls of `ARRAY_LITERAL`, `ARRAY_ELEMENT`, `ARRAY_SLICE`, whose names have a space, so that no statement can call them | no test here |
| `json_object(… ABSENT ON NULL)` | a call of `JSON_OBJECT_ABSENT`, in the same way | no test here |
| `(NULL)` after `IS` and `IS NOT`, in `FILL`, and as a name after `AS` or a dot | what `NULL` gives there ([`acceptGroupedNull:2080`](Parser.java#L2080)) | no test here |
| `json_each(d COLUMNS (a LONG, …))` in `FROM` | a table function with these columns, one at least. Only `json_each` takes `COLUMNS`, and only behind an argument ([`eachColumns:526`](Parser.java#L526)) | no test here |
| `information_schema.columns` in `FROM` | a table function of that name without arguments | no test here |
| `CREATE TABLE … WAL` or `BYPASS WAL`, `CACHE` of a SYMBOL | nothing: they are read and dropped | [`createTable:505`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L505), [`createTableKeepsSymbolOptions:518`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L518) |

### Refusals

| Rule | | Code | Test |
|---|---|---|---|
| **R41** | **The position** is the start of the first token that fits nowhere, or the text's length when the statement ends early. For a number, a string or a comment that is broken it is its start. The message names what would have fitted, what stands there and the position: `unexpected token [expected=BY, found=x, position=22]`, `unexpected end of statement [expected=expression, position=6]`. When several things would have fitted, one is named. Outside printable ASCII a character is shown as `U+XXXX`. These texts reach users, and [`SqlErrorsTest`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/SqlErrorsTest.java) holds 211 of them, whole | [`unexpected:2180`](Parser.java#L2180), [`printable:61`](Lexer.java#L61) | [`aRefusedStatementSaysWhatAndWhere:267`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/SqlErrorsTest.java#L267), [`errorPositions:565`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L565), [`aCharacterThatDoesNotPrintIsNamedByItsCode:120`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/LexerTest.java#L120) |

What cdb knows and does not run is refused by its name: `AS OF NOW`, `ALIGN TO FIRST OBSERVATION`, the `SCHEMA` of a
view ([`asOfNowIsNotSupportedYet:209`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserViewTest.java#L209), [`alignToFirstObservationIsRefused:421`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L421),
[`schemaIsNotSupportedYet:196`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserViewTest.java#L196)), and a length for `VARCHAR`.

### Names and first words

| Rule | | Code | Test |
|---|---|---|---|
| **R42** | `nameText(name)` is the name itself when it is one word (R3) and not reserved, else the name in `"…"` with its quotes doubled. Read as a column, or as a table after `FROM`, `ALTER TABLE` and the like, it gives the same name. T1 to T3 are the exceptions | [`nameText:162`](Parser.java#L162) | no test here; [`ViewListingsTest`](../../../../../../../test/java/dev/marregui/cdb/internal/catalog/ViewListingsTest.java) runs a printed statement again |
| **R43** | `createsView(sql)` is true when the first words are those of R8. It never throws: an error in or after them is not its concern | [`createsView:47`](Lexer.java#L47) | [`aStatementsFirstErrorIsTheOneNamed:124`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserViewTest.java#L124) |

## 8. Interface

Names, types and order are fixed: `Cdb`, `internal.planner`, `internal.expr`, `internal.entry`, `internal.catalog` and
the tests compile against them.

```java
public final class Parser {
    public static final String ARRAY_ELEMENT;        // "array element"
    public static final String ARRAY_LITERAL;        // "array literal"
    public static final String ARRAY_SLICE;          // "array slice"
    public static final String JSON_OBJECT_ABSENT;   // "json_object absent on null"
    public static final ScopedValue<WireTexts> WIRE_TEXTS;
    public static final ScopedValue<IntFunction<CdbType>> PARAMETER_NULL_TYPES;
    public static final ScopedValue<IntUnaryOperator> DESCRIBE_PARAMETER_END;
    static final int MAX_DEPTH;                      // 256

    public static Ast.Statement parse(String sql);
    public static boolean createsView(String sql);
    public static String nameText(String name);
    static boolean isReserved(String word);
}

public final class SqlJson {
    public SqlJson(String sql);
    public int start(int at);                        // where the value starts, -1 when none does
    public int end(int at, int value);               // -1 when it is malformed
    public void malformed(int at, int value);
    public boolean inMalformed(int at);
    public void punctuation(int at);
    boolean inLambda();
}

final class Lexer {
    static List<Token> tokenize(String sql);
    static boolean createsView(String sql);
    static String printable(char c);
    static boolean isIdentifierPart(char c);
    static boolean isWord(String text);

    enum Kind { WORD, QUOTED, STRING, NUMBER, SYMBOL, JSON_LITERAL, PARAMETER, END }
    record Token(Kind kind, String text, int start, int end) { }   // end exclusive
}
```

[`Ast`](Ast.java) is its own interface: records without behaviour, in four sealed families, `Statement`, `QueryBody`,
`From` and `Expr`. Each record's comment says what its fields hold and when one is null. A new record breaks every
`switch` over its family, and that is meant: the compiler then lists what has to learn it.

`Parser` and `Lexer` have no life cycle: every method is static, and a call leaves nothing behind. `SqlJson` has one.

### Calling `SqlJson`, step by step

One object reads one text, once, from its start to its end, in one thread.

**1. `new SqlJson(sql)`**

**2. `start(at)`**, where a token may start

- Before, all of these:
  1. `at` is inside the text, and outside its strings, quoted names and comments.
  2. `at` is not before an offset given earlier, and not before the end that step 3 gave (T7).
  3. Step 5 was called for every `(`, `)`, `=` and `;` before `at`, but for those in strings, quoted names, comments and JSON values.
- Returns the offset of the value: `at` for a bracket, past the tag and the blanks for `json:`. It may be the text's
  length.
- Returns −1: no JSON value starts here. Read the token as SQL.

**3. `end(at, value)`**, when step 2 gave a value

- Returns the end of the value, exclusive. Go on there.
- Returns −1: it is malformed. Refuse the text, or go to step 4.

**4. `malformed(at, value)`**, only to read on after a malformed value

- Do step 5 for `at`, then go on at `at` + 1. `inMalformed(offset)` says whether an offset is still in it.

**5. `punctuation(at)`**

- Before: as 1 and 2 of step 2.
- It may be called for every character that is not in a JSON value. Others than `(`, `)`, `=` and `;` change nothing.

## 9. Worked cases

Positions count from 0. `n@p` is the node `n` with `pos` p.

| Case | Rules | In | Out |
|---|---|---|---|
| [`operatorsAndStrings:17`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/LexerTest.java#L17) | R4 R7 | `a<>b\|\|'it''s'::x` | `a`, `<>`, `b`, `\|\|`, the string `it's` from 6 to 13, `::`, `x`, `END` at 16 |
| [`numbers:31`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/LexerTest.java#L31) | R5 R6 | `1h 2.5 3e-2 4E1 .5` | `1`, the word `h`, `2.5`, `3e-2`, `4E1`, `.5` |
| [`wholeNumbersOfAnotherBase:54`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/LexerTest.java#L54) | R5 | `0x1F 0X_f_f 0o17 0B101` | `31`, `255`, `15`, `5` |
| [`commentsLeaveTheTokenBeforeThemAsItIs:133`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/QuerySyntaxTest.java#L133) | R9 R10 | `SELECT (ARRAY[1,2,3]) /* second */ [2]` and `SELECT 'a', [1]` | an element; a JSON value |
| [`noLiteralStartsInsideAMalformedContainer:37`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/SqlJsonTest.java#L37) | R13 | `[x, [1]], [2]` | the first bracket is malformed, none starts at 4, one starts at 10 |
| [`arithmeticPrecedence:46`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L46) | R25 R33 | `select 1 + 2 * 3 - 4` | `-@7( +@7(1, *@11(2, 3)), 4)` |
| [`logicalPrecedence:57`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L57) | R25 | `select a or b and not c = d` | `or(a, and(b, not(=(c, d))))` |
| [`negation:79`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L79) | R28 | `select -5, -x, -2::double` | the literal −5; `-(x)`; `-(cast(2))` |
| [`distinctFrom:119`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L119) | R27 | `c is not distinct from d = 1` | `not_distinct_from(c, =(d, 1))` |
| [`setOperationPrecedence:456`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L456) | R20 | `select 1 union select 2 intersect select 3 except select 4` | `except(union(1, intersect(2, 3)), 4)` |
| [`orderAfterLimitedQuery:466`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L466) | R21 | `(select a from t limit 1) order by a` | `SELECT *` from the query in brackets, ordered by `a` |
| [`offsetIsAnAliasWhereNoConstantFollows:182`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L182) | R19 | `… from t offset 2`, `… from t offset where a > 1` | a clause; the alias `offset` |
| [`queryTextIsAsWritten:84`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserViewTest.java#L84) | R36 | a view's query with comments in and around it | the text with the inner comments, without the outer |
| [`theTextOfASubqueryTellsItsTokensApart:144`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/QuerySyntaxTest.java#L144) | R37 R38 | `… WHERE p = 7 AND n = NULL`, the 7 a parameter without a type, the NULL one of type DOUBLE | `… WHERE p = $1 AND n = NULL::DOUBLE` |
| [`errorPositions:565`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserTest.java#L565) | R41 | `select a from`; `select a b c`; `select 'abc` | refused at 13, the end; at 11, the `c`; at 7, the quote |
| [`depthIsLimited:27`](../../../../../../../test/java/dev/marregui/cdb/internal/sql/ParserDepthTest.java#L27) | R24 | each of ten shapes one level below the limit, one above it, and a hundred times as deep | parsed and planned in 1 MiB of stack; refused; refused |

## 10. Performance and threads

| Rule | | Code |
|---|---|---|
| **P1** | Time and heap grow in proportion to the length of the text. The exception is T6 | [`tokenize:37`](Lexer.java#L37), [`parse:151`](Parser.java#L151) |
| **P2** | The lexer goes through the text once. To tell what stands before a `[`, `SqlJson` goes through it once more, and never back | [`isAfterValue:122`](SqlJson.java#L122) |
| **P3** | The parser looks at the next token and at most two behind it. The exception is a bracket in a lambda, which is searched up to its end for an operator | [`peekAt:2036`](Parser.java#L2036), [`isJsonTestGroup:1584`](Parser.java#L1584) |
| **P4** | Nothing is kept between two calls: no cache, no pool, no lock. Any number of threads parse at once | [`parse:151`](Parser.java#L151) |

### Figures

The load is three statements ([bench](../../../../../../../../../bench/README.md)): `DASHBOARD`, a query with a common
table expression, conditions and hourly means, 95 tokens; `INSERT`, 100 rows of six values, 1,403 tokens; `JSON`, a
query with paths, two lambdas and a JSON literal, 65 tokens.

**Counts** are limits. [`SqlCountsTest`](../../../../../../../../../bench/src/test/java/dev/marregui/cdb/internal/sql/SqlCountsTest.java) holds them in every build.

| Heap of a parse, in bytes (P1) | Not compiled | Once compiled | Limit |
|---|---:|---:|---:|
| `DASHBOARD` | 17,560 | 17,168 | 18,500 |
| `INSERT` | 252,904 | 243,280 | 270,000 |
| `JSON` | 16,632 | 15,704 | 16,900 |
| an INSERT of 1,000 rows | 2,477,656 | 2,453,632 | 12 times that of 100 rows |

Once compiled, the figure is the highest of three JVMs after 60,000 parses, 6,000 of the 1,000 rows. Code that is not
yet compiled, as the test's is, and makes one object of 16 bytes more per token is over each of the first three limits.

**Times** are no limits, as they are the machine's. The limit is the ratio to the build before, on one machine: over
1.10 is slower, and fails the run of `perf.yml` unless a commit accepts it. Measured on 2 January 2027 with Temurin 25;
the engine is that of commit `869928a`. GitHub's column is the lowest and the highest of 10 machines.

| Benchmark | Statement | Apple M2 Max, µs | GitHub's Linux machines, µs |
|---|---|---:|---:|
| `LexerBenchmark.tokenize` | `DASHBOARD` | 3.7 | 3.5 to 5.5 |
| | `INSERT` | 71 | 71 to 114 |
| | `JSON` | 3.6 | 3.3 to 5.8 |
| `ParserBenchmark.parse`, its tokens included | `DASHBOARD` | 5.5 | 6.5 to 10 |
| | `INSERT` | 85 | 88 to 147 |
| | `JSON` | 5.1 | 5.5 to 8.8 |

### Threads

`Parser`, `Lexer` and `SqlJson` objects belong to one call and one thread. A tree may be read by any thread.

## 11. Rebuilding the package

| | |
|---|---|
| **Given** | This file, [the grammar and the lexical rules](../../../../../../../../../docs/cdb-sql.md#142-grammar), `Ast.java`, and the packages of section 1 |
| **Produce** | `Parser`, `Lexer` and `SqlJson`, and one test per case of section 9 |
| **Free** | Everything private: names, helpers, data structures, algorithms, and whether a list of tokens exists at all, as long as R1 holds. The column *Code* names private members of today's implementation; they bind nobody |
| **Fixed** | Sections 2 to 8, the rules of section 10, and the [coding standard as cdb applies it](../../../../../../../../../docs/development.md#4-the-coding-standard). The texts of refusals above all: users and clients see them |
| **Accepted when** | The tests of this package, of `internal.planner` and of `internal.exec` pass against the new classes, and no benchmark is slower |

## 12. Known traps and gaps

**Traps.** What the package does that a reader would not expect. All were run against this implementation. Ids are
permanent: T5, T12, T13 and T16 were defects, and are fixed.

| | What happens | In cdb today |
|---|---|---|
| **T1** | `ſelect 1`, with U+017F, is a query: keywords compare letters as Java's `equalsIgnoreCase` does, and that takes `ſ` for an `s`. Reserved words are compared in lower case, where it is another letter: so `isReserved("ſelect")` is false, and `nameText` writes it without quotes (R16, R42) | such a name cannot be read back; nobody is known to have one |
| **T2** | `nameText` puts no quotes around `if` and `column`, and some statements read them as keywords where a name stands, and are refused: `IF` after `CREATE` or `DROP` with `TABLE` or `MATERIALIZED VIEW`, after `ADD`, and after `DROP COLUMN`; `COLUMN` after `ADD` (R42) | not met: `Listings` writes the name after `CREATE` in single quotes, and prints no `DROP` |
| **T3** | `SELECT array[1]` is an array with the one element 1. The element of a column called `array` is `"array"[1]`, and `nameText("array")` has no quotes (R19, R42) | not met: `Listings` prints no element |
| **T4** | `-9223372036854775808::LONG` is out of range, as the cast comes before the minus (R28). PostgreSQL does the same. Write `(-9223372036854775808)::LONG` | as specified |
| **T6** | A subquery in an expression keeps its text (R37), and so does each one around it. A list of 590 KB under 80 subqueries takes 280 MB of heap and 0.19 s, for 32 MB and 0.02 s alone (P1) | the depth limit bounds the factor |
| **T7** | `SqlJson.start` with an offset before an earlier one answers from what it has read since, and may be wrong. It does not check (step 2 of section 8) | both callers read from start to end |
| **T8** | `1e400` is the number Infinity, and `1e-400` is 0, without a refusal (R34) | a query answers Infinity; PostgreSQL has an exact number there |
| **T9** | `SELECT 1a` is the number 1 with the alias `a`, as a word may follow a number without a space (R6). `SELECT 1ex` is refused | PostgreSQL refuses both since version 15 |
| **T10** | `EXPLAIN EXPLAIN CREATE MATERIALIZED VIEW v AS SELECT $1` is refused for an unexpected `$`, not for the parameter: R8 knows one `EXPLAIN` | only the message differs |
| **T11** | Some refusals give the position in the exception alone, not in their text: a schema on a generated column, an interval or a tolerance out of range, a LIKE pattern that ends in its escape, an array index and an ordering in a lambda, `*` in a lambda (R41) | a client that shows only the text leaves the user to search |
| **T14** | `t.order[1]` is refused: `order` is a name there (R17), but R10 takes it for the reserved word, and `[1]` is JSON. `t."order"[1]` reads the element | the message names `[1]` and not the reason |
| **T15** | `a[json:2]` is the element at the JSON value 2, not a slice from a column `json`, which is `a[json :2]` (R9) | as specified |

**Gaps.**

| | What is missing |
|---|---|
| **G1** | No figure for: statements that are refused, a text of megabytes, `createsView`, `nameText`, `SqlJson` as the PostgreSQL port uses it |
| **G2** | No test here for: a tree that cannot be changed (R30), `IS` before a described parameter (R40), `nameText` (R42), and the trees of arrays, `ABSENT ON NULL` and `information_schema.columns`, which other packages test by their answers |
| **G3** | The [grammar](../../../../../../../../../docs/cdb-sql.md#142-grammar) writes the name after `CREATE TABLE` and `CREATE MATERIALIZED VIEW` as a name alone, without the single quotes of R18. It leaves out the `COLUMNS` of `json_each`, and `(NULL)` except in a lambda (section 7). It allows `INSERT INTO t (SELECT 1)`, which is refused: a bracket after the table opens the list of columns. The comment of `Ast.Literal` leaves out the condition of a lambda (R34) |
| **G4** | The package has not been rebuilt from this file. Until it has, what the file leaves out is unknown |

## Where next

- [The page of this package](../../../../../../../../../docs/packages/sql.md): the same ground, taught.
- [cdb SQL, the reference](../../../../../../../../../docs/cdb-sql.md#14-reference): the grammar, and what each statement answers.
- [The package `internal.plan`](../../../../../../../../../docs/packages/plan.md): the tree after names and types are found.

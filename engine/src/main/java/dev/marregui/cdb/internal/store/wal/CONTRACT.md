# Contract: `dev.marregui.cdb.internal.store.wal`

**Given the commits of one table in order, the package keeps each of them safe from the moment it is answered until its
rows are in the column files. It says at any time which commits are on the device and which are in doubt, and it gives
the commits back after a crash. Until they are merged, it holds their rows outside the Java heap.**

This file specifies the package; the Java beside it is one implementation. An implementation is correct when it obeys
every rule here and gives the results of section 8. Rules have permanent ids. Each links to the line that implements it
and to a test that holds it; "no test here" means that no test of this package does. Section 11 lists the known traps
and gaps.

![A commit's rows wait in a RowBlock in native memory while Wal writes their record to the file _wal; the applier and the checkpoint empty both](../../../../../../../../../../docs/images/pkg-store-wal-map.svg)

| To learn | Read |
|---|---|
| why the package is built this way | [its page](../../../../../../../../../../docs/packages/store-wal.md), which teaches; this file only binds |
| what goes in and what comes out | [1](#1-inputs), [2](#2-outputs) |
| the bytes on the disk | [3](#3-rules-the-file) |
| what a caller may rely on after a write, a failure, a crash | [4](#4-rules-writing-and-forcing), [5](#5-rules-cutting-and-reading-back) |
| how rows are held in memory | [6](#6-rules-rows-in-memory) |
| how to call the log: before, result, on failure | [7, step by step](#calling-wal-step-by-step) |
| how to rebuild the package | [7](#7-interface) to [10](#10-rebuilding-the-package) |
| what is wrong or unproven today | [11](#11-known-traps-and-gaps) |

## 1. Inputs

| Input | From | What the package relies on |
|---|---|---|
| a commit: `txn`, `truncate`, the new definition or null, a `RowBlock` | the table's one writer | `txn` rises. The block has the columns of the definition after the commit, and `size` rows, all set |
| `force()` | the timed forcer | any thread; may run beside a write |
| `resetThrough(txn)`, `reset()`, `holdingAppends(…)` | the checkpoint, the checkpointer | every commit up to `txn` is durable in the column files |
| `retract(txn)` | the writer | R23 |
| the folder of the table, with `_wal` or without | the open of the store | `scan` is called once, before the first write |
| `afterTxn` and the definition at it | the checkpoint found at the open | they belong together |

**One way of forcing per log.** A log is fed by `append` alone or by `write` and `force` alone. The store picks one for
all its tables (`DefaultWriter.log`). Mixed on one log, R13 does not hold (section 11, T3).

**Used from other packages.**

| Type | Relied on for |
|---|---|
| [`StoreFiles`](../files/StoreFiles.java) | Every change to the file. It tells a file that could not be opened (`NotWritten`) from a failed write, and a failed write from a failed force (`ForceFailed`). `truncate` forces the cut |
| [`TableFiles`](../files/TableFiles.java) | The text of a definition; the width of a type |
| [`TableDef`](../schema/TableDef.java), [`ColumnDef`](../schema/ColumnDef.java) | The columns, and whether a BOOLEAN keeps `false` for NULL |
| [`Vector`](../../vector/Vector.java), [`SymbolDictionary`](../../vector/SymbolDictionary.java) | Pages of values; texts by key |
| [`Json`](../../json/Json.java), [`JsonSchema`](../../json/JsonSchema.java) | The check of a JSON value |
| [`CommitInDoubtException`](../../../CommitInDoubtException.java), [`CdbException`](../../../CdbException.java) | A commit in doubt; a refusal |

## 2. Outputs

| Output | Holds |
|---|---|
| the file `_wal` | the header, one frame per commit, zeros (section 3) |
| the file `_wal.cut` | what the last cut that may have dropped records cut (R30) |
| `forcedSeq()` | the sequence number up to which every record is durable |
| `List<Wal.Entry>` | the commits after the checkpoint, each with a block the caller closes |
| `records()`, `bytes()`, `usedBytes()` | the log's size (R34) |
| `RowBlock` | the rows of one commit, by column |
| [`WalStatus`](WalStatus.java) | one row of `wal_tables()`. Plain values, filled in by `TableState`; `Long.MIN_VALUE` stands for unknown |

Outcomes of `write` and `append`:

| The caller gets | It means | What the caller must do |
|---|---|---|
| a return | the record is in the log; after `append` it is durable | go on |
| `Wal.Undone` | nothing of this commit is in the log, and the log takes the next one (R15). Records a checkpoint covers may have been cut (R8, R9) | refuse this commit, go on |
| another throw, `inDoubt()` false | nothing of the commit is in the file | refuse the commit; after an `IOException`, take no more commits |
| another throw, `inDoubt()` true | a replay may find the commit | answer "in doubt", take no more commits until the log is opened again |

## 3. Rules: the file

![A commit of two rows as a frame of 56 bytes, what else a body can hold, and the two ways a scan treats a frame it cannot use](../../../../../../../../../../docs/images/pkg-store-wal-frame.svg)

All numbers are little-endian. `txn` and the salt have 64 bits, lengths and counts 32, the column count 16 without sign.

| Rule | | Code | Test |
|---|---|---|---|
| **R1** | **Header**, 16 bytes: `CWAL`, version 2, a random salt of 8 bytes. Version 1 has 8 bytes and no salt. Such a log is read and appended to as it is, and becomes version 2 at its next cut | [`headerOf:256`](Wal.java#L256) | [`aFormatOneLogReadsAndBecomesFormatTwoAtItsCut:480`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTimedTest.java#L480) |
| **R2** | **Frame**: the body's length, a CRC32C, the body. The CRC runs over the salt, then the body; in version 1 over the body alone | [`checksum:277`](Wal.java#L277) | [`aFrameOfThePreviousGenerationIsCutAtScan:512`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTimedTest.java#L512), [`aFlippedBitInTheLastFrameNeverYieldsAWrongEntry:274`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTest.java#L274) |
| **R3** | **Body**: `txn`; a byte of flags (1: the commit empties the table, 2: a definition follows); with flag 2, the length and the UTF-8 text of the definition as `_meta` holds it; the rows; the columns; then the values, column by column, in the order they were written | [`encode:939`](Wal.java#L939) | [`everyTypeAndEntryKindRoundTrips:91`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTest.java#L91) |
| **R4** | **Values**: LONG, TIMESTAMP, TIMESTAMP_NS and the raw bits of a DOUBLE take 8 bytes. A UUID is its high half, then its low one. A BOOLEAN is one byte: 0, 1, or 3 for NULL. SYMBOL, VARCHAR, JSON, BINARY and the arrays are a length in bytes, −1 for NULL, and the bytes; array elements take 8 each. A symbol is logged as text, never as a key | [`encode:939`](Wal.java#L939) | [`everyTypeAndEntryKindRoundTrips:91`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTest.java#L91) |
| **R5** | A commit of more than 65 535 columns, or whose body is longer than 2³¹ − 9 bytes, is refused with a `CdbException` before a byte is written | [`encode:939`](Wal.java#L939) | [`aRecordOverTheColumnLimitIsRefused:108`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalRecordDamageTest.java#L108); the length: no test here |
| **R6** | **Space**: a frame of at most 8 KiB that ends past the end of the file writes 64 KiB of zeros after itself. A longer one writes none. Space is no record: `bytes()` leaves it out, and only the file's length tells how much there is | [`frame:657`](Wal.java#L657), [`AHEAD:72`](Wal.java#L72) | [`smallCommitsLandInsideTheFile:51`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalSpaceTest.java#L51), [`aLargeCommitLaysNothingOut:76`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalSpaceTest.java#L76) |

**Example.** The first commit of a table `(ts TIMESTAMP, v VARCHAR)`, one row `(1, 'a')`, salt `01 … 08`, without
space: 52 bytes. `scan(0, …)` reads it back.

```text
43 57 41 4c  02 00 00 00  01 02 03 04 05 06 07 08     CWAL, version 2, salt
1c 00 00 00  97 f5 56 39                              body of 28 bytes, its CRC
01 00 00 00 00 00 00 00  00                           txn 1, no flags
01 00 00 00  02 00                                    1 row, 2 columns
01 00 00 00 00 00 00 00                               ts: 1
01 00 00 00  61                                       v: 1 byte, 'a'
```

## 4. Rules: writing and forcing

![Commits 14 to 16 are in a running force while 17 and 18 are written behind it, and what each waiter is told](../../../../../../../../../../docs/images/pkg-store-wal-force.svg)

Terms used below:

| Term | Meaning |
|---|---|
| **sequence number** | the number of a record in this `Wal` object, from 1. Not the `txn`, which a retract gives back |
| **durable** | a power cut does not lose it |
| **the failure** | the first of these, kept until the log is opened again: a failed force of `force`; a failed cut of the log's end (R15, R17, R23); a new header that is in doubt or whose force failed (R25, R26). The first step of a cut to the header is none: when it fails it is thrown, and the next commit cuts again, or goes after the old records when the file could not be opened |
| **stale salt** | the device may hold old frames under the current salt: so after every open of an existing log, and after a cut that did not finish |

### Writing

| Rule | | Code | Test |
|---|---|---|---|
| **R7** | A record goes directly after the last one, at `bytes()`, whatever the file's length | [`frame:657`](Wal.java#L657) | [`smallCommitsLandInsideTheFile:51`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalSpaceTest.java#L51) |
| **R8** | `txn`s in the log have no gap. When the log has records and the new `txn` is not the last one plus 1, the log is first cut to its header (R25): a commit that went straight to the files came between, and its checkpoint covers the records | [`frame:657`](Wal.java#L657) | [`anAppendAfterADirectCommitCutsTheRecordsBeforeIt:701`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTest.java#L701) |
| **R9** | No record directly follows a header with a stale salt: the log is cut first, for a new one | [`frame:657`](Wal.java#L657) | [`aCutThatLeavesTheOldHeaderIsMadeAgain:96`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalCutFailureTest.java#L96) |
| **R10** | `write` returns the record's sequence number, one past the last one's. A number is never used twice, also after a retract | [`write:484`](Wal.java#L484) | [`aWriteAfterARetractGetsANewSequenceNumber:152`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTimedTest.java#L152) |
| **R11** | A record of `write` is durable once `forcedSeq()` has reached its number, and not known to be before | [`write:484`](Wal.java#L484) | [`aWriteIsCoveredOnlyByAForce:66`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTimedTest.java#L66) |

### Forcing

| Rule | | Code | Test |
|---|---|---|---|
| **R12** | `force` covers the records written before it began. It reads the last number before it forces. With nothing new it forces nothing | [`force:500`](Wal.java#L500) | [`aWriteGoesOnWhileAForceRuns:88`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTimedTest.java#L88), [`aWriteIsCoveredOnlyByAForce:66`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTimedTest.java#L66) |
| **R13** | When `append` returns, its record is durable | [`append:642`](Wal.java#L642) | [`sizeAndRecordsAnswerWhileAnAppendForces:49`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalReadersTest.java#L49) for its force |
| **R14** | `force` waits for no write, and no write waits for it. It does wait for a cut of the log's end, and such a cut waits for it: of the two, the later must see the other's failure, as a device tells an error once | [`force:500`](Wal.java#L500), [`cutBack:792`](Wal.java#L792) | [`aForceDoesNotWaitForADrain:407`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTimedTest.java#L407), [`aForceDuringAFailedCutCoversNothing:267`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTimedTest.java#L267) |

### When it fails

| Rule | | Code | Test |
|---|---|---|---|
| **R15** | **A failed write is undone.** When writing the record or its space fails, the file is cut back to the end of the last record, the cut is forced, and `Wal.Undone` is thrown with the failure as its cause. So it is, without a cut, when the file could not be opened or its length not read, and when the cut of R8 or R9 failed without becoming the failure | [`frame:657`](Wal.java#L657), [`Undone:1152`](Wal.java#L1152) | [`aFailedWriteIsUndoneAndAFailedForceIsNot:428`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTest.java#L428), [`aFailedWriteOfTheSpaceIsUndone:214`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalSpaceTest.java#L214) |
| **R16** | It is not undone, and the failure is thrown as it came, when the cut fails too, or when the log has the failure already. `inDoubt()` is then true if bytes of the record may have reached the file. Nor is it undone when the write threw something other than an `IOException`: the record is cut off, the throwable is thrown as it came, and `inDoubt()` is true | [`undone:736`](Wal.java#L736), [`inDoubt:759`](Wal.java#L759) | [`aFailedWriteAfterAFailedForceStaysInDoubt:259`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalCutFailureTest.java#L259), [`aRecordNeverWrittenAfterAFailedForceIsOutOfDoubt:238`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalCutFailureTest.java#L238) |
| **R17** | **A failed force of `append`** is thrown as it came, and `inDoubt()` is true. The record is cut off. When that cut holds, the log does not remember the failure and accepts the next commit. To refuse it is the caller's duty | [`frame:657`](Wal.java#L657) | [`aFailedForceLeavesTheLogAtItsOldLength:380`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTest.java#L380) |
| **R18** | **After the failure** `forcedSeq()` stays until a cut to the header (R25). Every later `force` with records to cover and every later `append` is refused, with the first failure as the cause. `write` is not refused, but nothing makes its record durable | [`failed:591`](Wal.java#L591) | [`aFailedForcePutsItsRecordsInDoubt:169`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTimedTest.java#L169), [`theFirstFailedForceStaysTheCause:191`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalCutFailureTest.java#L191) |
| **R19** | `awaitForced(seq, nanos)` is true once `forcedSeq()` has reached `seq`, also after the failure. Otherwise it throws `CommitInDoubtException` as soon as there is a failure, is false when the time is up, and throws `InterruptedException` on an interrupt | [`awaitForced:607`](Wal.java#L607) | [`aFailedForcePutsItsRecordsInDoubt:169`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTimedTest.java#L169), [`aWaitEndsAtItsTimeoutOrInterrupt:444`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTimedTest.java#L444) |
| **R20** | An interrupt that is pending when `force`, a cut to the header or the cut after a failed write starts does not fail it, and is set again after it. `write`, `append` and `retract` do not clear one: their caller does (T6) | [`force:500`](Wal.java#L500), [`cut:842`](Wal.java#L842) | [`aWaitEndsAtItsTimeoutOrInterrupt:444`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTimedTest.java#L444), [`anInterruptPendingWhileALogIsCutIsKept:118`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalCutFailureTest.java#L118) |
| **R21** | A force does not open the file. When an interrupt during a force closed the channel, the next cut opens it again | [`channel:535`](Wal.java#L535) | [`forcesDoNotOpenTheLog:51`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalChannelTest.java#L51), [`aCutAfterAnInterruptedForceOpensTheChannelAgain:99`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalChannelTest.java#L99) |
| **R22** | `close` can be called twice. After it a `force` with records to cover, and a cut to the header, are refused. That is no failure: the records are unforced, not in doubt. A force that runs while `close` does may fail, and that is the failure: stop the forcer first | [`close:558`](Wal.java#L558) | [`closeTwiceIsQuiet:139`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalChannelTest.java#L139), [`aForceAfterCloseFailsCleanly:156`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalChannelTest.java#L156) |

## 5. Rules: cutting and reading back

### Cutting

| Rule | | Code | Test |
|---|---|---|---|
| **R23** | `retract(txn)` cuts the last record off, forced, and is false with nothing changed when the last record is not `txn`. It may be called only for the record this object wrote last, and once. After the failure it cuts and then throws, as the cut proves nothing | [`retract:770`](Wal.java#L770) | [`onlyTheLastRecordIsRetracted:281`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalCutFailureTest.java#L281), [`aRetractDuringAForceThatFailsIsNotAnswered:339`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTimedTest.java#L339) |
| **R24** | `resetThrough(txn)` cuts the log to its header, unless a record after `txn` is in it: then it is false and nothing changes. `reset` cuts always | [`resetThrough:808`](Wal.java#L808) | [`resetThenAppendThenScan:362`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTest.java#L362); the refusal: no test here |
| **R25** | **The order of a cut to the header**: cut the file to its header, forced, unless it is that already; count every record written as covered, also after the failure, as the checkpoint holds them; write a version 2 header with a new salt; force it. No frame is written before that force has held | [`cut:842`](Wal.java#L842) | [`aCutKeepsForcingThroughTheChannel:72`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalChannelTest.java#L72), [`aFailedHeaderForceAtACutRefusesLaterForcesAndAppends:379`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTimedTest.java#L379) |
| **R26** | When writing the new header fails, the file decides. The new header is whole: the cut goes on. The old one is there alone: the cut throws, and the next commit cuts again. Anything else, or a file that cannot be read: the failure | [`writeHeader:880`](Wal.java#L880) | [`aHeaderThatLandedDespiteItsFailureIsKept:140`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalCutFailureTest.java#L140), [`aCutThatLeavesTheOldHeaderIsMadeAgain:96`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalCutFailureTest.java#L96), [`aHeaderInDoubtRefusesTheNextCommit:158`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalCutFailureTest.java#L158) |
| **R27** | `holdingAppends(drain)` runs `drain` while no other thread can write, and `drain` may call `resetThrough` | [`holdingAppends:821`](Wal.java#L821) | [`aForceDoesNotWaitForADrain:407`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTimedTest.java#L407) |

### Opening and scanning

| Rule | | Code | Test |
|---|---|---|---|
| **R28** | `open` creates a missing log: the header, forced, then the folder, forced. It does the same with a header a crash cut: a file under 8 bytes, or one of at most 16 whose first 8 bytes are a beginning of version 2's followed by zeros, or are whole with the salt cut short. Any other magic or version is refused. Opening an existing log writes nothing | [`open:160`](Wal.java#L160), [`isCutHeader:233`](Wal.java#L233) | [`openCreatesTheHeaderForcedWithItsFolder:66`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTest.java#L66), [`aTornHeaderIsCreatedAgain:539`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTest.java#L539), [`anUnknownHeaderIsRefused:520`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTest.java#L520) |
| **R29** | **A frame that is not whole ends the scan**: fewer than 8 bytes left, a body length under 15 (`txn`, flags, rows, columns) or past the end of the file, or a CRC that differs. The length is checked first: in version 1, which has no salt, the CRC of zeros holds. All from there on is cut off, forced. What is left is the log | [`scanInto:336`](Wal.java#L336) | [`aTornLastFrameIsCutAtEveryByte:121`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTest.java#L121), [`aTornTailIsCutAtEveryFrameBoundaryAndOneByteIn:77`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalWindowTest.java#L77) |
| **R30** | The cut is silent when only zeros follow. Otherwise it is logged as a warning. When at least 8 bytes are cut, not counting the zeros after the last written byte or after the length a torn frame gives itself, they are first copied to `_wal.cut`, forced, in place of an earlier copy, and `cutRecords()` is true. A copy that fails is logged and stops nothing | [`writtenEnd:425`](Wal.java#L425), [`keepCut:449`](Wal.java#L449) | [`whatACutDropsIsKeptBesideTheLog:191`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTest.java#L191), [`theSpaceIsCutInSilence:98`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalSpaceTest.java#L98), [`aRecordTornInsideTheSpaceIsCut:172`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalSpaceTest.java#L172), [`aCopyThatFailsStopsNoCut:243`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTest.java#L243) |
| **R31** | **A whole frame that makes no sense is refused**, with a `CdbException` that names the file, the offset and the `txn`, and nothing is cut: its CRC shows that these bytes were written. So are unknown flags, values past the body, bytes left over, a BOOLEAN other than 0, 1 or 3, a broken array, a number of columns other than the definition's | [`decode:1007`](Wal.java#L1007), [`decodeRows:1058`](Wal.java#L1058) | [`aRecordThatSaysNoCommitIsRefused:83`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalRecordDamageTest.java#L83), [`aWholeFrameOfAnotherDefinitionIsRefused:314`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTest.java#L314) |
| **R32** | So is a `txn` that is not the one before plus 1, and a first `txn` after the checkpoint that is not `afterTxn` + 1 | [`scanInto:336`](Wal.java#L336) | [`aTransactionGapIsRefused:296`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTest.java#L296), [`aLogThatSkipsCommitsAfterTheCheckpointIsRefused:689`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTest.java#L689) |
| **R33** | Frames at or below `afterTxn` are checked by R29 and R32, counted in `records()`, and not decoded: their columns may be fewer. A definition in a record holds from that record on. When the scan throws, it has closed every block it made | [`scanThrough:322`](Wal.java#L322) | [`framesUpToTheCheckpointAreSkipped:347`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTest.java#L347), [`aRecordThatSaysNoCommitIsRefused:83`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalRecordDamageTest.java#L83) |
| **R34** | `records()`, `bytes()`, `usedBytes()` and `forcedSeq()` never wait for a write or a force. `usedBytes()` also counts the record being written, and one that could not be cut back. `writtenBytes(file)` gives the size without space of a log that nobody has opened | [`usedBytes:932`](Wal.java#L932), [`writtenBytes:411`](Wal.java#L411) | [`sizeAndRecordsAnswerWhileAnAppendForces:49`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalReadersTest.java#L49), [`aLogWithoutASaltReadsWhole:79`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalCutFailureTest.java#L79) |
| **R35** | `firstColumns` gives the number of columns of the first record and changes no file. It is −1 when there is no whole record, when the record brings a definition, and when the format is unknown | [`firstColumns:184`](Wal.java#L184) | [`aFirstRecordWithADefinitionTellsNoColumns:294`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalCutFailureTest.java#L294) |
| **R36** | The scan never maps the file: a cut under a mapping ends the JVM | [`Window:1171`](Wal.java#L1171) | no test here |

## 6. Rules: rows in memory

![Three rows in a RowBlock: one segment for the timestamps, four for the texts](../../../../../../../../../../docs/images/pkg-store-wal-block.svg)

### One block

| Rule | | Code | Test |
|---|---|---|---|
| **R37** | A value reads back as it was set, bit for bit. `setNull` stores `Long.MIN_VALUE`, NaN, the NULL halves of a UUID, 3 for a BOOLEAN, and the length −1 for all others. A BOOLEAN column made without NULL stores `false` | [`setNull:438`](RowBlock.java#L438) | [`everyTypeReadsBackWhatWasSet:132`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/RowBlockTest.java#L132), [`copiedValuesReadAsTheyDid:20`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/RowBlockBinaryCopyTest.java#L20) |
| **R38** | Memory is not wiped. In a new block a row not yet set is NULL in a column of variable length, by its length alone: its `textChars`, `isShared` and `valueBytesAtMost` are any number. In a column of fixed width it holds any bytes. So the writer sets every fixed-width column of a row, and who reads a text looks at `valueLength` first | [`allocateColumn:824`](RowBlock.java#L824) | [`aBlockOnReusedMemoryReadsExactlyWhatWasWritten:39`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/RowBlockReuseTest.java#L39) |
| **R39** | `clear` drops the rows and keeps the memory. After it R38's NULL does not hold: a row not yet set may give an old length. The writer then sets every column | [`clear:649`](RowBlock.java#L649) | no test here |
| **R40** | The bytes of a column of variable length only grow until `clear`: a value set again leaves its old bytes behind. A full segment is replaced by one of twice the size, or of the size needed if that is more, and given back | [`room:793`](RowBlock.java#L793) | [`textGrowsPastItsFirstSegment:229`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/RowBlockTest.java#L229), [`aGrownTextSegmentLeavesTheBlocksBytes:80`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/RowBlockReuseTest.java#L80) |
| **R41** | `takesTexts` comes before `setColumn` for a page of texts. It is false, and the page is then set value by value, when a text may hold half a surrogate pair; it may say so of a text that has none. Each value of a dictionary is stored once, and its rows share it: `isShared` is true and `valueStart` is equal. A value set over a shared one leaves the other rows alone | [`takesTexts:311`](RowBlock.java#L311), [`setTexts:450`](RowBlock.java#L450) | [`rowsOfOneValueShareItsText:80`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/RowBlockTest.java#L80) |
| **R42** | Copied rows read as in their source. A copy of a column takes no more bytes for its values than the source holds, and no more than its rows have. The columns the source lacks stay as they were; `copyRows` with `int[]` needs the same columns in both and fills from row 0 | [`copyValues:711`](RowBlock.java#L711) | [`rowsCopiedTogetherReadAsTheyDid:50`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/RowBlockTest.java#L50), [`copiedRowsLeaveTheOtherRowsBytes:295`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/RowBlockTest.java#L295), [`copyRowsCopiesTheSourceColumns:246`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/RowBlockTest.java#L246) |
| **R43** | `takeStored(old)` lets a block that took over all rows of `old` go on sharing its texts, in each column whose bytes it copied whole | [`takeStored:638`](RowBlock.java#L638) | [`aBlockThatCopiedLessThanAllStoresItsTextsAgain:272`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/RowBlockTest.java#L272) |
| **R44** | `copyOf(columns, beside)` holds the named columns only and outlives its source. The others throw | [`copyOf:660`](RowBlock.java#L660) | [`aCopyHoldsOnlyItsColumns:188`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/RowBlockTest.java#L188) |
| **R45** | `setJson` and `setCheckedJson` store a value only when it is one valid JSON text, the second only when it also fits the schema; otherwise the row stays as it was, and the offset or the broken rule is returned. `setColumn` refuses a JSON column. `setText` does not check: its caller has | [`setJson:380`](RowBlock.java#L380), [`setCheckedJson:395`](RowBlock.java#L395) | [`uncheckedTextIsRefused:37`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/RowBlockJsonTest.java#L37), [`nullIsAValue:23`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/RowBlockJsonTest.java#L23) |
| **R46** | `close` gives the memory back once, however often it is called. Every access after it throws, on any thread; none ever reaches the bytes of another block. The columns let go of their segments before the epoch gets them | [`close:677`](RowBlock.java#L677) | [`closeTwiceFreesOnce:310`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/RowBlockTest.java#L310), [`readAfterCloseThrows:327`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/RowBlockTest.java#L327), [`readAfterCloseThrowsOnAnyThread:349`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/RowBlockTest.java#L349) |
| **R47** | One thread at a time writes a block. Several may read it while none writes or closes it. The last owner closes it, on every path | [`RowBlock:42`](RowBlock.java#L42) | [`blocksFilledOnProducersReadBackAndFreeOnTheConsumer:42`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/RowBlockThreadsTest.java#L42), [`concurrentWritersAndReadersLeaveNoBlockMemory:84`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/IngestLeakTest.java#L84) |

### Many blocks

![Blocks A, B and C share an epoch, which closes when C, the last one, leaves; inside it a segment given back is used again](../../../../../../../../../../docs/images/pkg-store-wal-epoch.svg)

Closing a shared `Arena` stops every thread of the process for a moment. So blocks share arenas: an **epoch** is one
arena and the blocks in it.

| Rule | | Code | Test |
|---|---|---|---|
| **R48** | A new block joins the current epoch. One that is 100 ms old or holds 16 MiB takes no more blocks, and the next block opens a new one | [`join:94`](BlockArenas.java#L94) | [`blocksOfOneEpochShareOneArena:36`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/BlockArenasTest.java#L36), [`aFullEpochEndsAtTheNextJoin:74`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/BlockArenasTest.java#L74) |
| **R49** | An arena closes exactly once: when no block is in its epoch, and a join has ended the epoch or it is past its age. The last block that leaves closes it, or the next join, or `sweep`. Never while a block is in it. A full epoch that is young is ended by the next join, not by the last block that leaves | [`leave:134`](BlockArenas.java#L134), [`sweep:151`](BlockArenas.java#L151) | [`anOldEpochClosesWhenItsLastBlockLeaves:54`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/BlockArenasTest.java#L54), [`theLeaveOrTheSweepClosesAnIdleEpoch:172`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/BlockArenasTest.java#L172), [`concurrentBlocksReadTheirOwnBytesAndEveryArenaCloses:199`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/BlockArenasTest.java#L199) |
| **R50** | No two segments in use overlap, whatever threads ask. A segment has the size and the alignment asked for, up to 8 bytes | [`allocate:252`](BlockArenas.java#L252) | [`concurrentSlicesNeverOverlap:115`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/BlockArenasTest.java#L115), [`threadsOfOneEpochNeverShareASegment:139`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/BlockArenasRecycleTest.java#L139) |
| **R51** | In `shared`, segments of up to a quarter of 1 MiB are cut from chunks of 1 MiB; a larger one is allocated alone. The epoch counts whole chunks | [`allocate:252`](BlockArenas.java#L252) | [`smallSegmentsAreCutFromChunksAndLargeOnesStandAlone:89`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/BlockArenasTest.java#L89) |
| **R52** | A segment given back is handed out again within its epoch, with its old bytes, to a request of its size class (the power of two at or below its size) that it can hold. An epoch keeps 64 per class; the others wait for the arena's close | [`free:294`](BlockArenas.java#L294), [`takeFree:350`](BlockArenas.java#L350) | [`aFreedSegmentIsReusedAsItsLastHolderLeftIt:52`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/BlockArenasRecycleTest.java#L52), [`aSizeClassKeepsAtMostFreeDepthSegments:88`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/BlockArenasRecycleTest.java#L88), [`aMisalignedFreedSegmentIsNotReused:72`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/BlockArenasRecycleTest.java#L72) |
| **R53** | Copies of R44 live in arenas of their own, `kept`, so a block that stays long does not hold the memory of those that pass. There an epoch has an age of 0 and a chunk of 8 bytes, so nearly every segment is allocated alone. The copies given as `beside` share one arena | [`kept:89`](BlockArenas.java#L89) | [`aCopyHoldsOnlyItsColumns:188`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/RowBlockTest.java#L188) |

## 7. Interface

Names, types and order are fixed: `internal.store`, `store.partition`, the SQL listings and the tests compile against
them.

<details>
<summary><b>Wal</b></summary>

```java
public final class Wal {
    public static final String FILE;       // _wal
    public static final String CUT_FILE;   // _wal.cut
    public static final int HEADER;        // 16
    static final int FRAME;                // 8
    static final int WINDOW;               // 1 MiB
    static final int AHEAD;                // 64 KiB
    static final int AHEAD_FRAME;          // 8 KiB

    public static Wal open(Path dir) throws IOException;
    public static int firstColumns(Path dir) throws IOException;
    public static long writtenBytes(Path file) throws IOException;

    public List<Entry> scan(long afterTxn, TableDef def) throws IOException;
    public boolean cutRecords();

    public long write(long txn, boolean truncate, TableDef def, RowBlock rows) throws IOException;
    public void append(long txn, boolean truncate, TableDef def, RowBlock rows) throws IOException;
    public boolean inDoubt();
    public boolean retract(long txn) throws IOException;

    public void force() throws IOException;
    public long forcedSeq();
    public boolean awaitForced(long seq, long timeoutNanos) throws InterruptedException;

    public boolean resetThrough(long txn) throws IOException;
    public void reset() throws IOException;
    public void holdingAppends(Runnable drain);
    public void close();

    public int records();
    public long bytes();
    public long usedBytes();

    @TestOnly List<Entry> scan(long afterTxn, TableDef def, int windowBytes) throws IOException;
    @TestOnly int scanBufferBytes();

    public static final class Undone extends IOException { }
    public record Entry(long txn, boolean truncate, TableDef def, RowBlock rows) { }  // def: null when unchanged
}
```

</details>

### Calling `Wal`, step by step

The methods in the order a table uses them. **Before** is what the caller makes sure of; the package does not check
it, unless a step says so. "Stop" means: take no more commits for this table until its log is opened again.

**1. `firstColumns(dir)`**, optional

- Before: the log is not open.
- Returns the number of columns of the first record, or −1 when it cannot be told.
- Throws `IOException`: the file could not be read. No file was changed.

**2. `open(dir)`**

- Before: the folder exists, and no other `Wal` is open on it.
- Returns the log. The caller closes it (step 11).
- Throws `CdbException`: the format is unknown. The file was not changed. Do not use the table.
- Throws `IOException`: the log could not be read or created. Do not use the table.

**3. `scan(afterTxn, def)`**

- Before: nothing was written through this object. `def` is the definition at `afterTxn`.
- Call it once for every log that existed before step 2.
- Returns the commits after `afterTxn`, in order. Close the block of each one when its rows are applied.
- Then read `cutRecords()`. When it is true, answered commits may be lost: `_wal.cut` holds the bytes, unless the copy
  failed.
- Throws `CdbException`: the log is damaged. Nothing was cut, and no block is left to close. Do not use the table.
- Throws `IOException`: no block is left to close. Open the log again before using it.
- Do not write to an existing log without this step (T8).

**4. `write(txn, truncate, def, rows)` or `append(txn, truncate, def, rows)`**

- Before, all of these:
  1. The store uses this one of the two for all commits of this log (T3).
  2. `txn` is the last commit's number plus 1, counting commits that went straight to the files.
  3. Every record of the log is in a durable checkpoint, if such a commit came between.
  4. `rows` has the columns of the definition after the commit, and every column of every row is set.
  5. `def` is null when the definition did not change.
  6. No interrupt is pending. Clear it, and set it again afterwards.
- `write` returns a sequence number. The commit is not durable yet: go to step 6 or 7.
- `append` returns nothing. The commit is durable.
- Throws: do what the table of outcomes in [section 2](#2-outputs) says. Read `inDoubt()` directly after the throw.
- The block stays the caller's. Close it, whatever the outcome.

**5. `retract(txn)`**, only for a commit that was logged and must be refused

- Before, all of these:
  1. `txn` is the record this object wrote last.
  2. It was not retracted already (T1).
  3. No interrupt is pending (T6).
- Call it once.
- Returns true: the record is gone, and its removal is forced. The next commit takes the same `txn`.
- Returns false: the last record is not `txn`. Nothing was changed.
- Throws: the commit is in doubt. Stop.
- Do not call it between step 3 and the first write (T2).

**6. `force()`**, with `write` only

- Before: nothing. Any thread may call it at any time before step 11.
- Returns: every record written before the call is durable.
- Throws: the records past `forcedSeq()` are in doubt. Stop. Do not try again: it is refused.

**7. `awaitForced(seq, nanos)`**, with `write` only

- Before: `seq` came from `write` of this object, and somebody will call `force`. This method does not.
- Returns true: the record is durable.
- Returns false: the time is up, and the record is not known to be durable. Wait again or tell the client so.
- Throws `CommitInDoubtException`: answer "in doubt". Stop.
- Throws `InterruptedException`: the wait ended. It says nothing about the record.

**8. `resetThrough(txn)`**, after a checkpoint

- Before: the checkpoint that names `txn` is durable, its folder entry too.
- Returns true: the log is empty.
- Returns false: a later commit is in the log. Nothing was changed. Call it again after the next checkpoint.
- Throws: no commit is lost, as the checkpoint holds them. Go on: the next `write` or `append` cuts again, or goes after
  the old records when the file could not even be opened, or the next `append` or `force` is refused. In the last case,
  stop.

**9. `reset()`**

- Before: every commit in the log is in a durable checkpoint. The method does not look.
- Returns and throws as step 8, but never answers false.

**10. `holdingAppends(drain)`**, when step 8 keeps returning false

- Before: `drain` waits for no thread that may be writing to this log. It would wait forever.
- Returns when `drain` has ended. Throws what `drain` throws.

**11. `close()`**

- Before, in this order: the writer of the table is closed; the timed forcer has stopped.
- Returns always. A failure is logged.
- It forces nothing. Call `force` first if records of `write` must be durable.
- It can be called again.

**At any time, from any thread:** `records()`, `bytes()`, `usedBytes()`, `forcedSeq()`. They do not wait and do not
throw. `writtenBytes(file)` is for a log that is not open.

### The other classes

<details>
<summary><b>RowBlock</b></summary>

```java
public final class RowBlock implements AutoCloseable {
    public final CdbType[] types;
    public int size;                       // rows set; only the writer changes it

    public RowBlock(List<ColumnDef> columns, int capacity);
    public RowBlock(String tag, List<ColumnDef> columns, int capacity);
    public String tag();

    public long getLong(int column, int row);
    public void setLong(int column, int row, long value);
    public double getDouble(int column, int row);
    public void setDouble(int column, int row, double value);
    public boolean getBoolean(int column, int row);
    public void setBoolean(int column, int row, boolean value);
    public byte getBits(int column, int row);
    public void setBits(int column, int row, byte value);
    public byte nullBits(int column);
    public long uuidHigh(int column, int row);
    public long uuidLow(int column, int row);
    public void setUuid(int column, int row, long high, long low);
    public void setNull(int column, int row);

    public boolean isVariable(int column);
    public int valueLength(int column, int row);          // bytes, -1 for NULL
    public long valueBytesAtMost(int column, int row);
    public long valueStart(int column, int row);
    public void copyValue(int column, int row, byte[] dst, int at);
    public void copyBytes(int column, long start, byte[] dst, int at, int n);

    public String textAt(int column, int row);
    public int textChars(int column, int row);            // UTF-16 length, 0 when set to NULL (R38)
    public boolean isShared(int column, int row);
    public boolean textEquals(int column, int a, int b);  // NULL equals NULL
    public int textHash(int column, int row);             // equal for equal values, 0 for NULL
    public void setText(int column, int row, String value);
    public void setText(int column, int row, byte[] utf8, int chars);
    public void setText(int column, int row, byte[] utf8, int from, int length);

    public int setJson(int column, int row, byte[] utf8, int chars);
    public String setCheckedJson(int column, int row, byte[] utf8, int chars, JsonSchema schema);

    public void setArray(int column, int row, byte[] stored);
    public void setDoubleArray(int column, int row, double[] value);
    public void setLongArray(int column, int row, long[] value);
    public byte[] binaryAt(int column, int row);
    public double[] doubleArrayAt(int column, int row);
    public long[] longArrayAt(int column, int row);

    public boolean takesTexts(int column, Vector v, int n);
    public void setColumn(int column, int row, Vector v, int n);
    public void copyFixed(int column, int row, int n, byte[] dst, int at);
    public void copyRows(RowBlock source, int from, int to, int n);
    public void copyRows(RowBlock source, int from, int to, int n, int columns);
    public void copyRows(RowBlock source, int[] rows, int n);
    public void takeStored(RowBlock old);
    public RowBlock copyOf(int[] columns, RowBlock beside);
    public void clear();
    public void close();

    static int arrayBytes(int elements);                  // refuses more than 268 435 454
    @TestOnly public static long liveBytes();
    @TestOnly long bytes();
}
```

</details>

<details>
<summary><b>BlockArenas</b></summary>

```java
public final class BlockArenas {
    static final long CHUNK_BYTES;    // 1 MiB
    static final int FREE_DEPTH;      // 64
    static final long ROTATE_BYTES;   // 16 MiB
    static final long ROTATE_NANOS;   // 100 ms

    public static BlockArenas shared();
    static BlockArenas kept();
    public void sweep();

    BlockArenas(long rotateNanos, long rotateBytes, long chunkBytes, LongSupplier clock);
    Epoch join();
    Epoch join(Epoch epoch);
    void leave(Epoch epoch);
    @TestOnly long openArenas();
    @TestOnly long heldBytes();

    static final class Epoch {
        MemorySegment allocate(long byteSize, long alignment);
        void free(MemorySegment segment);
        @TestOnly long bytes();
        @TestOnly int freeSegments(long byteSize);
    }
}
```

</details>

`WalStatus` is a record; its [source](WalStatus.java) is its interface. Texts of refusals are part of the contract where
a test compares them whole; all name the file, and the offset and the `txn` where there is one.

## 8. Worked cases

`w1` is `write` of commit 1, `a1` is `append`, `F` a `force` that holds, `F✗` one that fails. Each case starts with a new
log.

| Case | Rules | In | Out |
|---|---|---|---|
| [`aWriteIsCoveredOnlyByAForce:66`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTimedTest.java#L66) | R11 R12 | w1, F, F | `forcedSeq` 0, then 1; the second `F` reaches no device |
| [`aWriteGoesOnWhileAForceRuns:88`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTimedTest.java#L88) | R12 R14 | w1, `F` begins, w2, `F` ends | `forcedSeq` 1; 2 is not covered |
| [`aWriteAfterARetractGetsANewSequenceNumber:152`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTimedTest.java#L152) | R10 R23 | w1, w2, retract 2, w2 again, F | sequence numbers 1, 2, 3; `forcedSeq` 3; a scan gives 1 and the second 2 |
| [`aFailedForcePutsItsRecordsInDoubt:169`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTimedTest.java#L169) | R18 R19 R25 | w1, F, w2, w3, F✗, w4, F, reset | waits for 2, 3 and 4 throw, one for 1 is true; the last `F` is refused; after the reset `forcedSeq` is 4 |
| [`aFailedForceLeavesTheLogAtItsOldLength:380`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTest.java#L380) | R17 | a1, a2 with its force failing, a2 | the first a2 throws, the file is as after a1; the second holds |
| [`aFailedWriteIsUndoneAndAFailedForceIsNot:428`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTest.java#L428) | R15 R17 | a1, a2 with its write failing, a2, a3 with its force failing | `Undone`; then the force's own exception; a scan gives 1, 2 |
| [`aFailedWriteAfterAFailedResetIsCutToTheFileEnd:481`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTest.java#L481) | R15 R25 | a1, a reset whose first force fails, a2 with its write failing | `Undone`, and the file is its header |
| [`anAppendAfterADirectCommitCutsTheRecordsBeforeIt:701`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTest.java#L701) | R8 | a1, a2, a4 | 1 record; `scan(3)` gives 4 |
| [`aTornLastFrameIsCutAtEveryByte:121`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTest.java#L121) | R29 | a1, a2, the file cut at every byte of 2 | always 1, and the file ends at 1's end |
| [`whatACutDropsIsKeptBesideTheLog:191`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTest.java#L191) | R29 R30 | a1, a2, a3, a bit of 2 flipped | 1; `_wal.cut` holds the frames of 2 and 3 |
| [`theSpaceIsCutInSilence:98`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalSpaceTest.java#L98) | R30 | a1, then 1 to 65 536 zeros | 1; no warning, no copy, `cutRecords` false |
| [`aFrameOfThePreviousGenerationIsCutAtScan:512`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTimedTest.java#L512) | R2 R25 | a1, a2, reset, a3, the old frame of 2 back behind 3 | `scan(2)` gives 3 alone |
| [`aTransactionGapIsRefused:296`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTest.java#L296) | R32 | 7, then 9 in the file | refused, the file unchanged |
| [`framesUpToTheCheckpointAreSkipped:347`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/WalTest.java#L347) | R33 | a5, a6 with a wider definition, a7 | `scan(6)` gives 7; `records` is 3 |
| [`rowsOfOneValueShareItsText:80`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/RowBlockTest.java#L80) | R41 R42 | 4000 rows of 10 texts, copied whole and picked | every copy holds a text once |
| [`theLeaveOrTheSweepClosesAnIdleEpoch:172`](../../../../../../../../test/java/dev/marregui/cdb/internal/store/wal/BlockArenasTest.java#L172) | R49 | a block leaves a young epoch; 100 ms; `sweep` | the arena is open, then closed |

## 9. Performance and threads

| Rule | | Code |
|---|---|---|
| **P1** | A commit is one positional write of its record, one more when it lays space out, and with `append` one force. A force that did not grow the file leaves the file system's journal alone: that is what the space is for | [`frame:657`](Wal.java#L657) |
| **P2** | One `force` serves every commit written before it began | [`force:500`](Wal.java#L500) |
| **P3** | The scan's buffer is at most the window or the largest record it decodes, whichever is larger; a length a torn frame made up never grows it. Each byte of a record is read once from the file, except to grow the buffer and to find the end of the space | [`Window:1171`](Wal.java#L1171) |
| **P4** | No object per row when a block is written to the log or copied. The replay makes one per text, array or BINARY value | [`encode:939`](Wal.java#L939), [`copyValues:711`](RowBlock.java#L711) |
| **P5** | Arenas closed by `shared`: at most one per 100 ms, plus one per 16 MiB held | [`join:94`](BlockArenas.java#L94) |
| **P6** | No arena is closed, and so no thread waits for the process to stop, under the lock of `BlockArenas` | [`close:200`](BlockArenas.java#L200) |

### Figures

The load is rows of six columns, two of them texts: 10,000 in commits of one row or of 1,000, and blocks of 1,000
([bench](../../../../../../../../../../bench/README.md)).

**Counts** are limits. [`WalCountsTest`](../../../../../../../../../../bench/src/test/java/dev/marregui/cdb/internal/store/wal/WalCountsTest.java) holds them in every build.

| | Commit of 1 row | Commit of 1,000 rows | Limit |
|---|---:|---:|---|
| Writes of the file by 10,000 rows (P1) | 10,013 | 10 | exactly these; 13 of them lay space out |
| Forces by `write` | 0 | 0 | exactly these |
| Heap a commit takes, in bytes (P4) | 1,088; about 800 once compiled | 59,768; 59,504 once compiled | 1,300 and 62,000: an object more per row passes the second |
| Heap that two copies of 10,000 rows take, in bytes (P4) | | 3,376 | 10,000, a byte a row |

**Times** are no limits, as they are the machine's. The limit is the ratio to the build before, on one machine: over
1.10 is slower, and fails the run of `perf.yml` unless a commit accepts it. Measured on 2 January 2027 with Temurin 25 and files in memory; the engine is that of commit `4876225`.
GitHub's column is the lowest and the highest of its machines, 20 for the log and the arenas, 9 for the blocks.

| Benchmark | Apple M2 Max, ns | GitHub's Linux machines, ns | Per |
|---|---:|---:|---|
| `WalBenchmark.write`, commits of 1 row | 21,900 | 2,180 to 7,340 | row |
| `WalBenchmark.write`, commits of 1,000 rows | 52 | 28 to 72 | row |
| `WalBenchmark.scan`, commits of 1 row | 615 | 738 to 1,490 | row |
| `WalBenchmark.scan`, commits of 1,000 rows | 147 | 56 to 122 | row |
| `RowBlockBenchmark.fill` | 37 | 29 to 67 | row |
| `RowBlockBenchmark.copyRange` | 4.4 | 4.0 to 6.7 | row |
| `RowBlockBenchmark.copyPicked` | 79 | 52 to 103 | row |
| `BlockArenasBenchmark.alone` | 61 | 81 to 135 | block |
| `BlockArenasBenchmark.contended`, four threads | 396 | 430 to 810 | block and thread |

### Threads

| State | Guarded by |
|---|---|
| the end of the file, the last record, the salt, `inDoubt` | the monitor of the `Wal`; volatile where R34 reads them |
| a force of `force`, and a cut of the log's end | `deviceForce` |
| `forcedSeq` going up, the failure, the waiters | `forced` |
| the channel of the forces, `closed` | `channelLock` |
| the current epoch, the blocks of each | the lock of `BlockArenas` |
| the chunk and the free segments of an epoch | its `chunkLock` |

Locks are taken in this order: the monitor, `deviceForce`, then `forced` or `channelLock`. Nothing is taken under
`forced` or `channelLock`. The names are this implementation's; that a reader, a waiter and a force never queue behind
a write is the contract (R14, R34).

## 10. Rebuilding the package

| | |
|---|---|
| **Given** | This file and the packages of section 1 |
| **Produce** | The four classes of section 7, and one test per case of section 8 |
| **Free** | Everything private: names, helpers, locks, data structures, algorithms. The column *Code* names private members of today's implementation; they bind nobody |
| **Fixed** | Sections 2 to 7, the rules of section 9, and the [coding standard as cdb applies it](../../../../../../../../../../docs/development.md#4-the-coding-standard). The bytes of section 3 above all: stores on disk hold them |
| **Accepted when** | The tests of this package and of `internal.store` pass against the new classes, the power-cut tests among them; a log written by either implementation is read by the other |

## 11. Known traps and gaps

**Traps.** What the types allow and what goes wrong. T1 to T3 and T5 to T8 were run against this implementation.

| | What happens | In cdb today |
|---|---|---|
| **T1** | A second `retract` in a row, of the record before, returns true and lowers `records()`, but leaves the record in the file: a replay brings the commit back (R23) | the writer retracts only the commit it has just logged |
| **T2** | A `retract` after a `scan`, before a write, cuts the file to 0 bytes, its header too: a scan does not note where the last record starts (R23) | as above |
| **T3** | `append` and `force` on one log: when a `force` fails while the `append` writes, the `append` returns as if durable, and `forcedSeq()` stays (R13) | a store forces per commit or on a timer, for all its tables |
| **T4** | When a scan cuts a tail and keeps records, the salt stays, and R9 does not apply as records follow the header. Only the forced cut keeps the old frames from coming back | not shown to happen, and not shown to be impossible |
| **T5** | After `clear`, a text that was not set reads as the one before (R39) | the writer sets every column of a new row to NULL first, and every column a page does not bring |
| **T6** | A `retract` with an interrupt pending fails, and that is the failure: the log takes no more commits (R20) | not met: the writer clears the interrupt before it retracts |
| **T7** | A NULL text that `scan` read back can have the `textChars` of a text that had its memory before, and a `valueBytesAtMost` of three times that (R38): `decodeRows` leaves the row unset | not met: a replay commits without the two size estimates that use these numbers, and the other readers look at the length first |
| **T8** | A commit appended to an existing log before its `scan` returns as durable and is lost: it goes after the space, and the next scan ends where the space begins and cuts it off | not met: a new table opens a new log, and a recovery scans before the first commit |

**Gaps.**

| | What is missing |
|---|---|
| **G1** | No figure for: a log on a device, tables of many or of other columns, `append`, `retract`, `reset` |
| **G2** | No test here for: the 2 GB limit (R5), a `force` that starts while a `write` runs (R14; the test holds the log with a drain instead), the refusal of `resetThrough` (R24), `usedBytes` during a write (R34), the scan without a mapping (R36), `clear` (R39), the doubling (R40) |
| **G3** | The package has not been rebuilt from this file. Until it has, what the file leaves out is unknown |

## Where next

- [The page of this package](../../../../../../../../../../docs/packages/store-wal.md): the same ground, taught.
- [ADR 0002](../../../../../../../../../../docs/adr/0002-cdb-write-ahead-log.md), [0006](../../../../../../../../../../docs/adr/0006-cdb-timed-log-force.md), [0008](../../../../../../../../../../docs/adr/0008-cdb-row-block-epochs.md),
  [0033](../../../../../../../../../../docs/adr/0033-cdb-log-space-laid-out.md): why a log, a timed force, shared arenas, and the space.

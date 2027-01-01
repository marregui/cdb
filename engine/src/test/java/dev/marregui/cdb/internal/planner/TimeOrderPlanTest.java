package dev.marregui.cdb.internal.planner;

import java.util.Locale;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.plan.PlanText;
import dev.marregui.cdb.internal.sql.Parser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The order rows are read in: a time order the storage gives is read, not sorted.
class TimeOrderPlanTest {

    /// A table's rows are wanted newest first: its scan is read backwards, through a filter, a projection and a
    /// subquery, and no row is sorted.
    @Test
    void theNewestRowsAreReadFirst() {
        assertPlans("""
                SELECT * FROM trades ORDER BY ts DESC
                Scan trades [0, 1, 2, 3] [-inf, +inf) newest first

                SELECT qty, ts FROM trades WHERE abs(qty) > 1 ORDER BY ts DESC
                Project [qty:LONG=$3, ts:TIMESTAMP=$0]
                  Filter >(abs($3), 1)
                    Scan trades [0, 1, 2, 3] [-inf, +inf) newest first

                SELECT * FROM (SELECT qty, ts FROM trades) ORDER BY ts DESC
                Project [qty:LONG=$3, ts:TIMESTAMP=$0]
                  Scan trades [0, 1, 2, 3] [-inf, +inf) newest first

                SELECT qty + 1 AS n FROM (SELECT qty * 2 AS qty, ts FROM trades) WHERE qty > 3 ORDER BY ts DESC
                Project [n:LONG=+($0, 1)]
                  Filter >($0, 3)
                    Project [qty:LONG=*($3, 2), ts:TIMESTAMP=$0]
                      Scan trades [0, 1, 2, 3] [-inf, +inf) newest first
                """);
    }

    /// An order the storage does not give is sorted: what is below may cut or fold rows, the column is not the
    /// table's time, or ties have a key of their own.
    @Test
    void anotherOrderIsSorted() {
        assertPlans("""
                SELECT * FROM (SELECT * FROM trades LIMIT 5) ORDER BY ts DESC
                Sort [$0 desc]
                  Limit 0, 5
                    Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM (SELECT * FROM trades LIMIT 5) WHERE abs(qty) > 1 ORDER BY ts DESC
                Sort [$0 desc]
                  Filter >(abs($3), 1)
                    Limit 0, 5
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT qty + 1 AS n, ts FROM (SELECT qty, ts FROM (SELECT * FROM trades LIMIT 5)) ORDER BY ts DESC
                Sort [$1 desc]
                  Project [n:LONG=+($0, 1), ts:TIMESTAMP=$1]
                    Project [qty:LONG=$3, ts:TIMESTAMP=$0]
                      Limit 0, 5
                        Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT a.ts FROM trades a JOIN trades b ON a.qty = b.qty ORDER BY a.ts DESC
                Sort [$0 desc]
                  Project [ts:TIMESTAMP=$0]
                    Join inner on =($3, $7)
                      Scan trades [0, 1, 2, 3] [-inf, +inf)
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM trades ORDER BY ts
                Sort [$0]
                  Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM trades ORDER BY ts DESC, sym
                Sort [$0 desc, $1]
                  Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT DISTINCT ts FROM trades ORDER BY ts DESC
                Sort [$0 desc]
                  Distinct
                    Project [ts:TIMESTAMP=$0]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM kinds ORDER BY at DESC
                Sort [$1 desc]
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)

                SELECT * FROM plain ORDER BY ts DESC
                Sort [$0 desc]
                  Scan plain [0, 1] [-inf, +inf)

                SELECT qty FROM trades ORDER BY dateadd('h', 1, ts) DESC
                Project [qty:LONG=$0]
                  Sort [$1 desc]
                    Project [qty:LONG=$3, $order0:TIMESTAMP=dateadd('h', 1, $0)]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)
                """);
    }

    /// `LATEST ON` reads a table from its newest row; over anything else it reads its input as it comes.
    @Test
    void theLatestRowOfAKeyIsReadBackwards() {
        assertPlans("""
                SELECT * FROM trades LATEST ON ts PARTITION BY sym
                LatestOn ts=$0 partition=[1]
                  Scan trades [0, 1, 2, 3] [-inf, +inf) newest first

                SELECT * FROM trades WHERE abs(qty) > 1 LATEST ON ts PARTITION BY sym, qty
                LatestOn ts=$0 partition=[1, 3]
                  Filter >(abs($3), 1)
                    Scan trades [0, 1, 2, 3] [-inf, +inf) newest first

                SELECT * FROM (SELECT ts, sym FROM trades) LATEST ON ts PARTITION BY sym
                LatestOn ts=$0 partition=[1]
                  Project [ts:TIMESTAMP=$0, sym:SYMBOL=$1]
                    Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM (SELECT * FROM trades LIMIT 9) WHERE abs(qty) > 1 LATEST ON ts PARTITION BY sym
                LatestOn ts=$0 partition=[1]
                  Filter >(abs($3), 1)
                    Limit 0, 9
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM kinds LATEST ON at PARTITION BY n
                LatestOn ts=$1 partition=[6]
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)
                """);
    }

    /// The newest buckets alone are folded (`latest`) when a query keeps the first of them newest first, wherever its
    /// output holds the time.
    @Test
    void theNewestBucketsAreFoldedAlone() {
        assertPlans("""
                SELECT ts, sum(qty) AS q FROM trades SAMPLE BY 1h ORDER BY ts DESC LIMIT 2
                Limit 0, 2
                  Sort [$0 desc]
                    SampleBy 1h ts=$0 keys=[] aggs=[q:LONG=sum($3)] latest=2
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT ts AS hour, sum(qty) + 1 AS q FROM trades SAMPLE BY 1h ORDER BY hour DESC LIMIT 2
                Limit 0, 2
                  Sort [$0 desc]
                    Project [hour:TIMESTAMP=$0, q:LONG=+($1, 1)]
                      SampleBy 1h ts=$0 keys=[] aggs=[sum(qty):LONG=sum($3)] latest=2
                        Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT sum(qty) AS q, ts FROM trades SAMPLE BY 1h ORDER BY 2 DESC LIMIT 2
                Limit 0, 2
                  Sort [$1 desc]
                    Project [q:LONG=$1, ts:TIMESTAMP=$0]
                      SampleBy 1h ts=$0 keys=[] aggs=[sum(qty):LONG=sum($3)] latest=2
                        Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT sum(qty) AS q FROM trades SAMPLE BY 1h ORDER BY ts DESC LIMIT 2
                Project [q:LONG=$0]
                  Limit 0, 2
                    Sort [$1 desc]
                      Project [q:LONG=$1, $order0:TIMESTAMP=$0]
                        SampleBy 1h ts=$0 keys=[] aggs=[sum(qty):LONG=sum($3)] latest=2
                          Scan trades [0, 1, 2, 3] [-inf, +inf)
                """);
    }

    /// Every bucket is folded when another order, another cut, a fill, a key, a random value or `DISTINCT` needs
    /// them.
    @Test
    void everyBucketIsFolded() {
        assertPlans("""
                SELECT ts, sum(qty) AS q FROM trades SAMPLE BY 1h ORDER BY ts DESC
                Sort [$0 desc]
                  SampleBy 1h ts=$0 keys=[] aggs=[q:LONG=sum($3)]
                    Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT ts, sum(qty) AS q FROM trades SAMPLE BY 1h ORDER BY ts DESC LIMIT -2
                Limit -2, 0
                  Sort [$0 desc]
                    SampleBy 1h ts=$0 keys=[] aggs=[q:LONG=sum($3)]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT ts, sum(qty) AS q FROM trades SAMPLE BY 1h ORDER BY ts DESC LIMIT 0
                Limit 0, 0
                  Sort [$0 desc]
                    SampleBy 1h ts=$0 keys=[] aggs=[q:LONG=sum($3)]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT ts, sum(qty) AS q FROM trades SAMPLE BY 1h ORDER BY ts DESC LIMIT 1, 2
                Limit 1, 2
                  Sort [$0 desc]
                    SampleBy 1h ts=$0 keys=[] aggs=[q:LONG=sum($3)]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT ts, sum(qty) AS q FROM trades SAMPLE BY 1h ORDER BY ts LIMIT 2
                Limit 0, 2
                  Sort [$0]
                    SampleBy 1h ts=$0 keys=[] aggs=[q:LONG=sum($3)]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT ts, sum(qty) AS q FROM trades SAMPLE BY 1h ORDER BY q DESC LIMIT 2
                Limit 0, 2
                  Sort [$1 desc]
                    SampleBy 1h ts=$0 keys=[] aggs=[q:LONG=sum($3)]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT ts, sum(qty) AS q FROM trades SAMPLE BY 1h ORDER BY ts DESC, q LIMIT 2
                Limit 0, 2
                  Sort [$0 desc, $1]
                    SampleBy 1h ts=$0 keys=[] aggs=[q:LONG=sum($3)]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT ts, sym, sum(qty) AS q FROM trades SAMPLE BY 1h ORDER BY ts DESC LIMIT 2
                Limit 0, 2
                  Sort [$0 desc]
                    SampleBy 1h ts=$0 keys=[sym:SYMBOL=$1] aggs=[q:LONG=sum($3)]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT ts, sum(qty) AS q FROM trades SAMPLE BY 1h FILL(0) ORDER BY ts DESC LIMIT 2
                Limit 0, 2
                  Sort [$0 desc]
                    SampleBy 1h ts=$0 keys=[] aggs=[q:LONG=sum($3)] fill=[0]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT DISTINCT ts, sum(qty) AS q FROM trades SAMPLE BY 1h ORDER BY ts DESC LIMIT 2
                Limit 0, 2
                  Sort [$0 desc]
                    Distinct
                      SampleBy 1h ts=$0 keys=[] aggs=[q:LONG=sum($3)]
                        Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT ts, sum(qty) + rnd_double() AS q FROM trades SAMPLE BY 1h ORDER BY ts DESC LIMIT 2
                Limit 0, 2
                  Sort [$0 desc]
                    Project [ts:TIMESTAMP=$0, q:DOUBLE=+($1, rnd_double())]
                      SampleBy 1h ts=$0 keys=[] aggs=[sum(qty):LONG=sum($3)]
                        Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT ts, sum(qty) AS q FROM trades SAMPLE BY 1h LIMIT 2
                Limit 0, 2
                  SampleBy 1h ts=$0 keys=[] aggs=[q:LONG=sum($3)]
                    Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT dateadd('h', 1, ts) AS t, sum(qty) AS q FROM trades SAMPLE BY 1h ORDER BY t DESC LIMIT 2
                Limit 0, 2
                  Sort [$0 desc]
                    Project [t:TIMESTAMP=$1, q:LONG=$2]
                      SampleBy 1h ts=$0 keys=[dateadd('h', 1, ts):TIMESTAMP=dateadd('h', 1, $0)] \
                aggs=[sum(qty):LONG=sum($3)]
                        Scan trades [0, 1, 2, 3] [-inf, +inf)
                """);
    }

    /// A side of an ASOF join that keeps its table's time order, or is sorted by its time, is read as it comes.
    @Test
    void anAsofSideKeepsItsTimeOrder() {
        assertPlans("""
                SELECT * FROM (SELECT * FROM trades WHERE qty > 1) a ASOF JOIN trades b
                AsOfJoin left ts=$0 right ts=$0
                  Filter >($3, 1)
                    Scan trades [0, 1, 2, 3] [-inf, +inf) terms [$3 > 1]
                  Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM (SELECT qty, ts FROM trades LIMIT 5) a ASOF JOIN trades b
                AsOfJoin left ts=$1 right ts=$0
                  Limit 0, 5
                    Project [qty:LONG=$3, ts:TIMESTAMP=$0]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)
                  Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM (SELECT at FROM kinds ORDER BY at) TIMESTAMP(at) a ASOF JOIN trades b
                AsOfJoin left ts=$0 right ts=$0
                  Sort [$0]
                    Project [at:TIMESTAMP=$1]
                      Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)
                  Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM (SELECT a.ts FROM trades a ASOF JOIN trades b) TIMESTAMP(ts) a ASOF JOIN trades b
                AsOfJoin left ts=$0 right ts=$0
                  Project [ts:TIMESTAMP=$0]
                    AsOfJoin left ts=$0 right ts=$0
                      Scan trades [0, 1, 2, 3] [-inf, +inf)
                      Scan trades [0, 1, 2, 3] [-inf, +inf)
                  Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM (SELECT a.ts FROM trades a JOIN trades b ON a.qty = b.qty) TIMESTAMP(ts) a ASOF JOIN \
                trades b
                AsOfJoin left ts=$0 right ts=$0
                  Project [ts:TIMESTAMP=$0]
                    Join inner on =($3, $7)
                      Scan trades [0, 1, 2, 3] [-inf, +inf)
                      Scan trades [0, 1, 2, 3] [-inf, +inf)
                  Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM (SELECT a.ts FROM trades a CROSS JOIN json_each('[1]') e) TIMESTAMP(ts) a ASOF JOIN \
                trades b
                AsOfJoin left ts=$0 right ts=$0
                  Project [ts:TIMESTAMP=$0]
                    JsonEach '[1]'
                      Scan trades [0, 1, 2, 3] [-inf, +inf)
                  Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM (SELECT ts, ts AS at, qty FROM trades) TIMESTAMP(at) a ASOF JOIN trades b
                AsOfJoin left ts=$1 right ts=$0
                  Project [ts:TIMESTAMP=$0, at:TIMESTAMP=$0, qty:LONG=$3]
                    Scan trades [0, 1, 2, 3] [-inf, +inf)
                  Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM trades a ASOF JOIN trades b ON a.sym = b.sym AND b.qty = a.qty TOLERANCE 1h
                AsOfJoin left ts=$0 right ts=$0 key=$1=$1 key=$3=$3 tolerance=3600000000us
                  Scan trades [0, 1, 2, 3] [-inf, +inf)
                  Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT a.ts, b.ts FROM (SELECT a.ts FROM trades a CROSS JOIN json_each('[1]') e) a ASOF JOIN trades b
                Project [ts:TIMESTAMP=$0, ts_2:TIMESTAMP=$1]
                  AsOfJoin left ts=$0 right ts=$0
                    Project [ts:TIMESTAMP=$0]
                      JsonEach '[1]'
                        Scan trades [0, 1, 2, 3] [-inf, +inf)
                    Scan trades [0, 1, 2, 3] [-inf, +inf)
                """);
    }

    /// Only a table's own rows are read backwards: over any other input, however it is ordered, a sort stays.
    @Test
    void theRowsOfAnotherInputAreSorted() {
        assertPlans("""
                SELECT * FROM table_partitions('trades') ORDER BY minTimestamp DESC
                Sort [$3 desc]
                  Source table_partitions[trades]

                SELECT * FROM trades a JOIN trades b ON a.qty = b.qty ORDER BY a.ts DESC
                Sort [$0 desc]
                  Join inner on =($3, $7)
                    Scan trades [0, 1, 2, 3] [-inf, +inf)
                    Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM trades a ASOF JOIN trades b ORDER BY a.ts DESC
                Sort [$0 desc]
                  AsOfJoin left ts=$0 right ts=$0
                    Scan trades [0, 1, 2, 3] [-inf, +inf)
                    Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM trades a CROSS JOIN json_each('[1]') e ORDER BY ts DESC
                Sort [$0 desc]
                  JsonEach '[1]'
                    Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT ts, row_number() OVER () AS n FROM trades ORDER BY ts DESC
                Sort [$0 desc]
                  Project [ts:TIMESTAMP=$0, n:LONG=$4]
                    Window [row_number():LONG=row_number() over(partition=[] order=[])]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM (SELECT ts, count() AS n FROM trades SAMPLE BY 1h) ORDER BY ts DESC
                Sort [$0 desc]
                  SampleBy 1h ts=$0 keys=[] aggs=[n:LONG=count()]
                    Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM (SELECT * FROM trades LATEST ON ts PARTITION BY sym) ORDER BY ts DESC
                Sort [$0 desc]
                  LatestOn ts=$0 partition=[1]
                    Scan trades [0, 1, 2, 3] [-inf, +inf) newest first

                SELECT * FROM (SELECT DISTINCT ts FROM trades) ORDER BY ts DESC
                Sort [$0 desc]
                  Distinct
                    Project [ts:TIMESTAMP=$0]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM (SELECT ts FROM trades UNION ALL SELECT ts FROM trades ORDER BY ts) ORDER BY ts DESC
                Sort [$0 desc]
                  Sort [$0]
                    SetOp union all
                      Project [ts:TIMESTAMP=$0]
                        Scan trades [0, 1, 2, 3] [-inf, +inf)
                      Project [ts:TIMESTAMP=$0]
                        Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM (SELECT ts, count() AS n FROM trades GROUP BY ts) ORDER BY ts DESC
                Sort [$0 desc]
                  Aggregate keys=[ts:TIMESTAMP=$0] aggs=[n:LONG=count()]
                    Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM (SELECT * FROM trades ORDER BY ts DESC) ORDER BY ts DESC
                Sort [$0 desc]
                  Scan trades [0, 1, 2, 3] [-inf, +inf) newest first

                SELECT ts, count() AS n FROM trades SAMPLE BY 1h FILL(NULL) ORDER BY ts DESC LIMIT 1
                Limit 0, 1
                  Sort [$0 desc]
                    SampleBy 1h ts=$0 keys=[] aggs=[n:LONG=count()] fill=[null]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT ts, sym, sum(qty) AS q FROM trades SAMPLE BY 1h ORDER BY sym
                Sort [$1]
                  SampleBy 1h ts=$0 keys=[sym:SYMBOL=$1] aggs=[q:LONG=sum($3)]
                    Scan trades [0, 1, 2, 3] [-inf, +inf)
                """);
    }

    /// `LATEST ON` over an input that is no table reads it as it comes, and the input's own scan stays forwards.
    @Test
    void theLatestRowOfAnotherInput() {
        assertPlans("""
                SELECT * FROM table_partitions('trades') LATEST ON minTimestamp PARTITION BY name
                LatestOn ts=$3 partition=[2]
                  Source table_partitions[trades]

                SELECT * FROM trades a CROSS JOIN (SELECT qty AS q FROM trades) b LATEST ON ts PARTITION BY sym
                LatestOn ts=$0 partition=[1]
                  Join cross
                    Scan trades [0, 1, 2, 3] [-inf, +inf)
                    Project [q:LONG=$3]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM trades a ASOF JOIN (SELECT ts AS t FROM trades) b LATEST ON ts PARTITION BY sym
                LatestOn ts=$0 partition=[1]
                  AsOfJoin left ts=$0 right ts=$0
                    Scan trades [0, 1, 2, 3] [-inf, +inf)
                    Project [t:TIMESTAMP=$0]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM (SELECT * FROM trades LIMIT 5) LATEST ON ts PARTITION BY sym
                LatestOn ts=$0 partition=[1]
                  Limit 0, 5
                    Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM (SELECT * FROM trades ORDER BY ts) LATEST ON ts PARTITION BY sym
                LatestOn ts=$0 partition=[1]
                  Sort [$0]
                    Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM (SELECT DISTINCT ts, sym FROM trades) LATEST ON ts PARTITION BY sym
                LatestOn ts=$0 partition=[1]
                  Distinct
                    Project [ts:TIMESTAMP=$0, sym:SYMBOL=$1]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM (SELECT ts, sym FROM trades UNION SELECT ts, sym FROM trades) LATEST ON ts PARTITION BY \
                sym
                LatestOn ts=$0 partition=[1]
                  SetOp union
                    Project [ts:TIMESTAMP=$0, sym:SYMBOL=$1]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)
                    Project [ts:TIMESTAMP=$0, sym:SYMBOL=$1]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM (SELECT ts, sym, count() AS n FROM trades GROUP BY ts, sym) LATEST ON ts PARTITION BY sym
                LatestOn ts=$0 partition=[1]
                  Aggregate keys=[ts:TIMESTAMP=$0, sym:SYMBOL=$1] aggs=[n:LONG=count()]
                    Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM (SELECT ts, sym, count() AS n FROM trades SAMPLE BY 1h) LATEST ON ts PARTITION BY sym
                LatestOn ts=$0 partition=[1]
                  SampleBy 1h ts=$0 keys=[sym:SYMBOL=$1] aggs=[n:LONG=count()]
                    Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM (SELECT * FROM trades LATEST ON ts PARTITION BY sym) LATEST ON ts PARTITION BY qty
                LatestOn ts=$0 partition=[3]
                  LatestOn ts=$0 partition=[1]
                    Scan trades [0, 1, 2, 3] [-inf, +inf) newest first

                SELECT sym FROM trades a CROSS JOIN json_each('[1]') e LATEST ON ts PARTITION BY sym
                Project [sym:SYMBOL=$1]
                  LatestOn ts=$0 partition=[1]
                    JsonEach '[1]'
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM (SELECT a.ts, a.sym FROM trades a JOIN trades b ON a.qty = b.qty) LATEST ON ts \
                PARTITION BY sym
                LatestOn ts=$0 partition=[1]
                  Project [ts:TIMESTAMP=$0, sym:SYMBOL=$1]
                    Join inner on =($3, $7)
                      Scan trades [0, 1, 2, 3] [-inf, +inf)
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM (SELECT a.ts, a.sym FROM trades a ASOF JOIN trades b) LATEST ON ts PARTITION BY sym
                LatestOn ts=$0 partition=[1]
                  Project [ts:TIMESTAMP=$0, sym:SYMBOL=$1]
                    AsOfJoin left ts=$0 right ts=$0
                      Scan trades [0, 1, 2, 3] [-inf, +inf)
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                WITH a AS (SELECT DISTINCT ts, sym FROM trades) SELECT count() AS n FROM (SELECT * FROM a ORDER BY ts \
                DESC) p CROSS JOIN (SELECT * FROM a LATEST ON ts PARTITION BY sym) q
                Aggregate keys=[] aggs=[n:LONG=count()]
                  Join cross
                    Sort [$0 desc]
                      Shared a
                        Distinct
                          Project [ts:TIMESTAMP=$0, sym:SYMBOL=$1]
                            Scan trades [0, 1, 2, 3] [-inf, +inf)
                    LatestOn ts=$0 partition=[1]
                      Shared a
                        Distinct
                          Project [ts:TIMESTAMP=$0, sym:SYMBOL=$1]
                            Scan trades [0, 1, 2, 3] [-inf, +inf)
                """);
    }

    /// An order, a limit or an output that is not that of the newest buckets leaves every bucket to fold.
    @Test
    void anotherOrderOfTheBucketsFoldsThemAll() {
        assertPlans("""
                SELECT ts, count() AS n FROM trades SAMPLE BY 1h ORDER BY n DESC LIMIT 5
                Limit 0, 5
                  Sort [$1 desc]
                    SampleBy 1h ts=$0 keys=[] aggs=[n:LONG=count()]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT ts, count() AS n FROM trades SAMPLE BY 1h LIMIT 5
                Limit 0, 5
                  SampleBy 1h ts=$0 keys=[] aggs=[n:LONG=count()]
                    Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT ts + 1 AS t, count() AS n FROM trades SAMPLE BY 1h ORDER BY t DESC LIMIT 5
                Limit 0, 5
                  Sort [$0 desc]
                    Project [t:TIMESTAMP=$1, n:LONG=$2]
                      SampleBy 1h ts=$0 keys=[ts + 1:TIMESTAMP=+($0, 1)] aggs=[count():LONG=count()]
                        Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT ts, rnd_double() AS n FROM trades SAMPLE BY 1h ORDER BY ts DESC LIMIT 5
                Limit 0, 5
                  Sort [$0 desc]
                    Project [ts:TIMESTAMP=$0, n:DOUBLE=rnd_double()]
                      SampleBy 1h ts=$0 keys=[] aggs=[]
                        Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT ts, count() AS n FROM trades SAMPLE BY 1h FILL(NULL) ORDER BY ts DESC LIMIT 5
                Limit 0, 5
                  Sort [$0 desc]
                    SampleBy 1h ts=$0 keys=[] aggs=[n:LONG=count()] fill=[null]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT ts, sym, count() AS n FROM trades SAMPLE BY 1h ORDER BY ts DESC LIMIT 5
                Limit 0, 5
                  Sort [$0 desc]
                    SampleBy 1h ts=$0 keys=[sym:SYMBOL=$1] aggs=[n:LONG=count()]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT ts, abs(count()) AS n FROM trades SAMPLE BY 1h ORDER BY n DESC LIMIT 5
                Limit 0, 5
                  Sort [$1 desc]
                    Project [ts:TIMESTAMP=$0, n:LONG=abs($1)]
                      SampleBy 1h ts=$0 keys=[] aggs=[count():LONG=count()]
                        Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT ts, date_trunc('hour', max(sym)::varchar::timestamp) AS n FROM trades \
                SAMPLE BY 1h ORDER BY ts DESC LIMIT 5
                Limit 0, 5
                  Sort [$0 desc]
                    Project [ts:TIMESTAMP=$0, n:TIMESTAMP=date_trunc('hour', cast($1)::TIMESTAMP)]
                      SampleBy 1h ts=$0 keys=[] aggs=[max(sym):VARCHAR=max($1)]
                        Scan trades [0, 1, 2, 3] [-inf, +inf)
                """);
    }

    /// Two names of a WITH that stand for one query are shared under the lesser name, whichever is written first.
    @Test
    void oneQueryOfTwoNamesIsSharedUnderTheLesser() {
        assertPlans("""
                WITH a AS (SELECT DISTINCT qty FROM trades), b AS (SELECT * FROM a) \
                SELECT a.qty FROM a JOIN b ON a.qty = b.qty
                Project [qty:LONG=$0]
                  Join inner on =($0, $1)
                    Shared a
                      Distinct
                        Project [qty:LONG=$3]
                          Scan trades [0, 1, 2, 3] [-inf, +inf)
                    Shared a
                      Distinct
                        Project [qty:LONG=$3]
                          Scan trades [0, 1, 2, 3] [-inf, +inf)

                WITH b AS (SELECT DISTINCT qty FROM trades), a AS (SELECT * FROM b) \
                SELECT a.qty FROM a JOIN b ON a.qty = b.qty
                Project [qty:LONG=$0]
                  Join inner on =($0, $1)
                    Shared a
                      Distinct
                        Project [qty:LONG=$3]
                          Scan trades [0, 1, 2, 3] [-inf, +inf)
                    Shared a
                      Distinct
                        Project [qty:LONG=$3]
                          Scan trades [0, 1, 2, 3] [-inf, +inf)
                """);
    }

    /// A side whose rows come in no promised order is refused for an ASOF join, though the column named is a time.
    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT ts, row_number() OVER (ORDER BY qty) AS n FROM trades",
            "SELECT DISTINCT ts FROM trades",
            "SELECT ts FROM trades UNION ALL SELECT ts FROM trades",
            "SELECT ts, count() AS n FROM trades GROUP BY ts",
            "SELECT ts, sym, count() AS n FROM trades SAMPLE BY 1h",
            "SELECT ts, sym FROM trades LATEST ON ts PARTITION BY sym",
            "SELECT ts FROM (SELECT DISTINCT ts FROM trades) ORDER BY ts DESC",
    })
    void aSideInNoTimeOrderIsRefused(final String side) {
        final String written = '(' + side + ") TIMESTAMP(ts)";
        assertRefusedForOrder("SELECT * FROM " + written + " a ASOF JOIN trades b", "left");
        assertRefusedForOrder("SELECT * FROM trades a ASOF JOIN " + written + " b", "right");
    }

    private static void assertRefusedForOrder(final String sql, final String side) {
        assertThatThrownBy(() -> Planner.plan(Parser.parse(sql),
                name -> QueryRefusalTest.TABLES.get(name.toLowerCase(Locale.ROOT)), QueryRefusalTest.NOW)).as(sql)
                .isInstanceOf(CdbException.class)
                .hasMessageContaining("ASOF input requires an ascending designated timestamp [side=" + side + ']');
    }

    /// Plans each case of `cases`: a statement on its first line, its plan on the lines below, a blank line between
    /// two.
    static void assertPlans(final String cases) {
        for (final String written : cases.split("\n\n")) {
            final String sql = written.lines().findFirst().orElseThrow();
            assertThat(PlanText.of(Planner.plan(Parser.parse(sql),
                    name -> QueryRefusalTest.TABLES.get(name.toLowerCase(Locale.ROOT)), QueryRefusalTest.NOW)).strip())
                    .as(sql).isEqualTo(written.substring(sql.length() + 1).strip());
        }
    }
}

package dev.marregui.cdb.internal.store.files;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.json.JsonPath;
import dev.marregui.cdb.internal.store.StoreRows;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.Generated;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.RefreshPolicy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.ViewDef;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.store.schema.ViewMapping;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The `_meta` text of [TableFiles] preserves column types, options and schemas across its formats.
/// The `_txn` text reads with or without a checkpoint's `@` lines.
class TableFilesTest {

    private static final String FORMAT_ONE = "format=1\nname=t\npartitionBy=DAY\ntimestamp=0\nttl=0\ndedup=\n"
            + "col=ts:TIMESTAMP\ncol=s:SYMBOL\n";

    /// A table written in the current format reads back equal, every SYMBOL option included.
    @Test
    void currentFormatKeepsSymbolOptions() {
        final TableDef def = new TableDef("t", List.of(
                new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("plain", CdbType.SYMBOL),
                new ColumnDef("tuned", CdbType.SYMBOL, 4096, false, true, 1024),
                new ColumnDef("cachedIndex", CdbType.SYMBOL, 65536, true, true, 256),
                new ColumnDef("v", CdbType.VARCHAR)
        ), 0, PartitionBy.MONTH, List.of("ts", "plain"), 3_600_000_000L);
        final String text = TableFiles.encodeMeta(def);
        assertThat(text).startsWith("format=2\n");
        assertThat(TableFiles.decodeMeta(text, "_meta")).isEqualTo(def);
    }

    /// A format 1 definition, written before columns had options, reads with QuestDB's defaults.
    @Test
    void previousFormatReadsWithDefaults() {
        final TableDef def = TableFiles.decodeMeta(FORMAT_ONE, "_meta");
        assertThat(def.columns()).containsExactly(
                new ColumnDef("ts", CdbType.TIMESTAMP, 0, false, false, 0),
                new ColumnDef("s", CdbType.SYMBOL, 256, true, false, 256)
        );
    }

    /// Adding a nanosecond column changes the format number and leaves the existing JSON schema bytes intact.
    @Test
    void nanosecondFormatKeepsTheJsonSchema() {
        final String schema = Base64.getEncoder().encodeToString("{\"type\":\"object\"}"
                .getBytes(StandardCharsets.UTF_8));
        final String formatThree = "format=3\nname=t\npartitionBy=DAY\ntimestamp=0\nttl=0\ndedup=\n"
                + "col=ts:TIMESTAMP\ncol=doc:JSON:schema=" + schema + '\n';
        final String nanoColumn = "col=precise:TIMESTAMP_NS";
        assertThat(TableFiles.encodeMeta(TableFiles.decodeMeta(formatThree, "_meta"))).isEqualTo(formatThree);
        assertCorrupt(formatThree + nanoColumn + '\n', nanoColumn);
        final String formatFour = formatThree.replace("format=3", "format=4") + nanoColumn + '\n';
        assertThat(TableFiles.encodeMeta(TableFiles.decodeMeta(formatFour, "_meta"))).isEqualTo(formatFour);
    }

    /// A UUID column needs its own format number, and leaves the lines of the other columns as they were.
    @Test
    void uuidFormatKeepsTheOtherLines() {
        final String formatFour = "format=4\nname=t\npartitionBy=DAY\ntimestamp=0\nttl=0\ndedup=\n"
                + "col=ts:TIMESTAMP\ncol=precise:TIMESTAMP_NS\n";
        final String uuidColumn = "col=id:UUID";
        assertCorrupt(formatFour + uuidColumn + '\n', uuidColumn);
        final String formatFive = formatFour.replace("format=4", "format=5") + uuidColumn + '\n';
        assertThat(TableFiles.encodeMeta(TableFiles.decodeMeta(formatFive, "_meta"))).isEqualTo(formatFive);
    }

    /// An array column needs its own format number, and leaves the lines of the other columns as they were.
    @Test
    void arrayFormatKeepsTheOtherLines() {
        final String formatFive = "format=5\nname=t\npartitionBy=DAY\ntimestamp=0\nttl=0\ndedup=\n"
                + "col=ts:TIMESTAMP\ncol=id:UUID\n";
        final String doubles = "col=da:DOUBLE_ARRAY";
        final String longs = "col=la:LONG_ARRAY";
        assertCorrupt(formatFive + doubles + '\n', doubles);
        assertCorrupt(formatFive + longs + '\n', longs);
        final String formatSix = formatFive.replace("format=5", "format=6") + doubles + '\n' + longs + '\n';
        assertThat(TableFiles.encodeMeta(TableFiles.decodeMeta(formatSix, "_meta"))).isEqualTo(formatSix);
    }

    /// A BINARY column needs its own format number, with a generated column and an array beside it too, and leaves the
    /// lines of the other columns as they were.
    @Test
    void binaryFormatKeepsTheOtherLines() {
        final String path = Base64.getEncoder().encodeToString("$.a".getBytes(StandardCharsets.UTF_8));
        final String formatSeven = "format=7\nname=t\npartitionBy=DAY\ntimestamp=0\nttl=0\ndedup=\n"
                + "col=ts:TIMESTAMP\ncol=da:DOUBLE_ARRAY\ncol=doc:JSON\ncol=s:VARCHAR:generated=text,doc," + path
                + '\n';
        final String binary = "col=payload:BINARY";
        assertCorrupt(formatSeven + binary + '\n', binary);
        final String formatEight = formatSeven.replace("format=7", "format=8") + binary + '\n';
        assertThat(TableFiles.encodeMeta(TableFiles.decodeMeta(formatEight, "_meta"))).isEqualTo(formatEight);
        final String without = formatSeven.replace("format=7", "format=8");
        assertThat(TableFiles.encodeMeta(TableFiles.decodeMeta(without, "_meta"))).as("without the column")
                .isEqualTo(formatSeven);
    }

    /// Compression needs its own format number; a table without it keeps the format of its columns.
    @Test
    void compressionHasItsOwnFormat() {
        final String plain = "format=2\nname=t\npartitionBy=DAY\ntimestamp=0\nttl=0\ndedup=\ncol=ts:TIMESTAMP\n";
        final String line = "compressed=true";
        final String compressed = plain.replace("format=2", "format=9").replace("col=", line + "\ncol=");
        assertThat(TableFiles.decodeMeta(compressed, "_meta").compressed()).isTrue();
        assertThat(TableFiles.encodeMeta(TableFiles.decodeMeta(compressed, "_meta"))).isEqualTo(compressed);
        assertThat(TableFiles.encodeMeta(TableFiles.decodeMeta(compressed, "_meta").withCompressed(false)))
                .isEqualTo(plain);
        assertCorrupt(compressed.replace("format=9", "format=8"), line);
        assertCorrupt(compressed.replace(line, "compressed=maybe"), "compressed=maybe");
    }

    /// A compressed partition's line comes back, attached and detached, beside plain and Parquet ones; a prefix in
    /// another order is refused.
    @Test
    void compressedPartitionsComeBack() {
        final String lines = "5\n@packed=2026-11-01.3\t10\t2\n2026-11-02.1\t7\t2\n"
                + "@packed=@detached=2026-11-03.4\t1\t2\n"
                + "@parquet=2026-11-04.5\t3\t2\t1\t2\n";
        final TableFiles.Txn txn = TableFiles.decodeTxn(lines, "_txn");
        assertThat(txn.partitions()).extracting(TableFiles.Entry::packed).containsExactly(true, false, true, false);
        assertThat(txn.partitions()).extracting(TableFiles.Entry::detached).containsExactly(false, false, true, true);
        assertThat(txn.partitions().getFirst().folder()).isEqualTo("2026-11-01.3");
        assertThat(TableFiles.encodeTxn(5L, txn.partitions())).isEqualTo(lines);
        for (final String bad : new String[] {"@detached=@packed=a.1\t1\t1", "@packed=@parquet=a.1\t1\t1\t1\t1",
            "@packed=\t1\t1"}) {
            assertThatThrownBy(() -> TableFiles.decodeTxn("1\n" + bad + '\n', "_txn"))
                    .isInstanceOf(CdbException.class);
        }
    }

    /// The parts of one partition each have a mark an older release refuses, before any other, and come back as they
    /// were; a partition in one part has none.
    @Test
    void partsOfAPartitionComeBackMarked() {
        final String lines = "5\n2026-11-01.3\t10\t2\n@part=@packed=2026-11-02.1\t7\t2\n@part=2026-11-02.4\t5\t2\n"
                + "@part=2026-11-02.4.1\t2\t2\n@part=@detached=2026-11-03.2\t1\t2\n"
                + "@part=@detached=2026-11-03.4\t1\t2\n";
        final TableFiles.Txn txn = TableFiles.decodeTxn(lines, "_txn");
        assertThat(txn.partitions()).extracting(TableFiles.Entry::folder).containsExactly("2026-11-01.3",
                "2026-11-02.1", "2026-11-02.4", "2026-11-02.4.1", "2026-11-03.2", "2026-11-03.4");
        assertThat(txn.partitions()).extracting(TableFiles.Entry::packed)
                .containsExactly(false, true, false, false, false, false);
        assertThat(txn.partitions()).extracting(TableFiles.Entry::detached)
                .containsExactly(false, false, false, false, true, true);
        assertThat(TableFiles.encodeTxn(5L, txn.partitions())).isEqualTo(lines);
        assertThat(TableFiles.encodeTxn(5L, txn.partitions().subList(0, 2))).as("one part each")
                .isEqualTo("5\n2026-11-01.3\t10\t2\n@packed=2026-11-02.1\t7\t2\n");
    }

    /// A BOOLEAN column that can be NULL needs its own format number and comes back as one; without the option it
    /// keeps false for a missing value, in the format the table had. The option is refused in an earlier format, on
    /// another type and twice.
    @Test
    void aBooleanThatCanBeNullHasItsOwnFormat() {
        final String formatTwo = "format=2\nname=t\npartitionBy=DAY\ntimestamp=0\nttl=0\ndedup=\n"
                + "col=ts:TIMESTAMP\ncol=old:BOOLEAN\n";
        final TableDef old = TableFiles.decodeMeta(formatTwo, "_meta");
        assertThat(old.columns().get(1).nullAsFalse()).isTrue();
        assertThat(TableFiles.encodeMeta(old)).isEqualTo(formatTwo);
        final String line = "col=b:BOOLEAN:nullable";
        assertCorrupt(formatTwo + line + '\n', line);
        assertCorrupt(formatTwo.replace("format=2", "format=10") + line + '\n', line);
        final String formatEleven = formatTwo.replace("format=2", "format=11");
        final TableDef mixed = TableFiles.decodeMeta(formatEleven + line + '\n', "_meta");
        assertThat(mixed.columns()).extracting(ColumnDef::nullAsFalse).containsExactly(false, true, false);
        assertThat(TableFiles.encodeMeta(mixed)).isEqualTo(formatEleven + line + '\n');
        assertThat(TableFiles.encodeMeta(TableFiles.decodeMeta(formatEleven, "_meta"))).as("without the column")
                .isEqualTo(formatTwo);
        for (final String bad : List.of("col=v:LONG:nullable", "col=v:SYMBOL:nullable", "col=v:JSON:nullable",
                line + ":nullable", "col=b:BOOLEAN:Nullable")) {
            assertCorrupt(formatEleven + bad + '\n', bad);
        }
    }

    /// A compressed table, one with a generated BOOLEAN and a materialised view's each write that format for a BOOLEAN
    /// that can be NULL, and read back equal.
    @Test
    void aBooleanThatCanBeNullStandsBesideEveryOtherOption() {
        final ColumnDef flag = new ColumnDef("b", CdbType.BOOLEAN);
        final ColumnDef made = new ColumnDef("made", CdbType.BOOLEAN)
                .withGenerated(new Generated("doc", JsonPath.parse("$.a"), true));
        final TableDef def = new TableDef("t", List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("doc", CdbType.JSON), flag, made, made.withName("old").asNullAsFalse()), 0,
                PartitionBy.DAY, List.of(), 0L);
        final ViewDef view = new ViewDef("SELECT ts, b FROM base", new RefreshPolicy(RefreshPolicy.Kind.ON_READ, 0L),
                List.of(new ViewInput("base", ViewMapping.EXACT, 0L, "", 0L, 0L)));
        for (final TableDef each : List.of(def, def.withCompressed(true), def.withView(view))) {
            final String text = TableFiles.encodeMeta(each);
            assertThat(text).startsWith("format=11\n").contains("\ncol=made:BOOLEAN:nullable:generated=text,doc,")
                    .contains("\ncol=old:BOOLEAN:generated=text,doc,");
            assertThat(TableFiles.decodeMeta(text, "_meta")).isEqualTo(each);
        }
    }

    /// A format newer than this build is refused, naming the formats it reads.
    @Test
    void unknownFormatIsRefused() {
        for (final int format : List.of(0, 12)) {
            assertThatThrownBy(() -> TableFiles.decodeMeta(FORMAT_ONE.replace("format=1", "format=" + format),
                    "_meta"))
                    .isInstanceOf(CdbException.class)
                    .hasMessage("refuse table of unknown format [file=_meta, format=" + format
                            + ", supported=1..11]");
        }
    }

    /// A generated column needs its own format number, comes back with its lookup beside the options of its type, and
    /// leaves the lines of the other columns as they were.
    @Test
    void generatedFormatKeepsTheOtherLines() {
        final String formatThree = "format=3\nname=t\npartitionBy=DAY\ntimestamp=0\nttl=0\ndedup=\n"
                + "col=ts:TIMESTAMP\ncol=doc:JSON:schema="
                + Base64.getEncoder().encodeToString("{\"type\":\"object\"}".getBytes(StandardCharsets.UTF_8)) + '\n';
        final String path = Base64.getEncoder().encodeToString("$.a[0].b".getBytes(StandardCharsets.UTF_8));
        final String asText = "col=s:SYMBOL:capacity=256:generated=text,doc," + path;
        final String asJson = "col=j:JSON:generated=json,doc," + path;
        assertCorrupt(formatThree + asText + '\n', asText);
        assertCorrupt(formatThree + asJson + '\n', asJson);
        final String formatSeven = formatThree.replace("format=3", "format=7") + asText + '\n' + asJson + '\n';
        final TableDef def = TableFiles.decodeMeta(formatSeven, "_meta");
        assertThat(def.columns().get(2).generated())
                .isEqualTo(new Generated("doc", JsonPath.parse("$.a[0].b"), true));
        assertThat(def.columns().get(3).generated())
                .isEqualTo(new Generated("doc", JsonPath.parse("$.a[0].b"), false));
        assertThat(TableFiles.encodeMeta(def)).isEqualTo(formatSeven);
        final String withArray = formatSeven + "col=da:DOUBLE_ARRAY\n";
        assertThat(TableFiles.encodeMeta(TableFiles.decodeMeta(withArray, "_meta"))).as("with an array column too")
                .isEqualTo(withArray);
    }

    /// A generated column whose line is damaged, or whose JSON column is not in the file, is refused.
    @Test
    void corruptGeneratedColumnsAreRefused() {
        final String table = "format=7\nname=t\npartitionBy=DAY\ntimestamp=0\nttl=0\ndedup=\n"
                + "col=ts:TIMESTAMP\ncol=doc:JSON\n";
        final String path = Base64.getEncoder().encodeToString("$.b".getBytes(StandardCharsets.UTF_8));
        for (final String line : List.of("col=v:LONG:generated=text,doc", "col=v:LONG:generated=other,doc," + path)) {
            assertCorrupt(table + line + '\n', line);
        }
        final String noPath = Base64.getEncoder().encodeToString("b".getBytes(StandardCharsets.UTF_8));
        for (final String damaged : List.of("!!!", noPath)) {
            assertThatThrownBy(() -> TableFiles.decodeMeta(table + "col=v:LONG:generated=text,doc," + damaged + '\n',
                    "_meta"))
                    .isInstanceOf(CdbException.class)
                    .hasMessage("cannot read path of generated column [file=_meta, table=t, "
                            + "line=col=v:LONG:generated=text,doc," + damaged + ']');
        }
        final String made = table + "col=made:JSON:generated=json,doc," + path + '\n';
        for (final String source : List.of("ts", "gone", "made")) {
            assertThatThrownBy(() -> TableFiles.decodeMeta(made + "col=v:LONG:generated=text," + source + ',' + path
                    + '\n', "_meta"))
                    .isInstanceOf(CdbException.class)
                    .hasMessage("cannot read generated column without its JSON column [file=_meta, column=v, source="
                            + source + ']');
        }
    }

    /// Damaged schema encoding and an invalid stored schema name the affected table and column.
    @Test
    void corruptSchemasIdentifyTheColumn() {
        final String prefix = FORMAT_ONE.replace("format=1", "format=3").replace("s:SYMBOL", "doc:JSON:schema=")
                .stripTrailing();
        final String unsupported = Base64.getEncoder().encodeToString(
                "{\"type\":\"unsupported\"}".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> TableFiles.decodeMeta(prefix + "!!!\n", "_meta"))
                .isInstanceOf(CdbException.class)
                .hasMessage("cannot read table JSON schema [file=_meta, table=t, column=doc]")
                .hasCauseInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TableFiles.decodeMeta(prefix + unsupported + '\n', "_meta"))
                .isInstanceOf(CdbException.class)
                .hasMessage("cannot read table JSON schema [file=_meta, table=t, column=doc]")
                .hasCauseInstanceOf(CdbException.class);
    }

    /// Column options are refused in format 1, on a type other than SYMBOL, and when unknown.
    @Test
    void misplacedColumnOptionsAreRefused() {
        assertCorrupt(FORMAT_ONE.replace("col=s:SYMBOL", "col=s:SYMBOL:nocache"), "col=s:SYMBOL:nocache");
        final String formatTwo = FORMAT_ONE.replace("format=1", "format=2");
        assertCorrupt(formatTwo.replace("col=ts:TIMESTAMP", "col=ts:TIMESTAMP:capacity=8"),
                "col=ts:TIMESTAMP:capacity=8");
        assertCorrupt(formatTwo.replace("col=s:SYMBOL", "col=s:SYMBOL:posting"), "col=s:SYMBOL:posting");
    }

    /// A `_txn` written before the log, partitions only, reads back as not checkpointed, naming no definition.
    @Test
    void txnBeforeTheLogRoundTrips() {
        final List<TableFiles.Entry> partitions = List.of(new TableFiles.Entry("2026-11-14.3", 10L, -1),
                new TableFiles.Entry("2026-11-15.7", 4L, -1));
        final TableFiles.Txn txn = TableFiles.decodeTxn(TableFiles.encodeTxn(7L, partitions), "_txn");
        assertThat(txn.number()).isEqualTo(7L);
        assertThat(txn.partitions()).isEqualTo(partitions);
        assertThat(txn.checkpointed()).isFalse();
        assertThat(txn.columns()).isEqualTo(-1);
        assertThat(txn.symbolBytes()).isEmpty();
    }

    /// A checkpoint's `_txn` keeps every `@` line: the column count, the TTL and each SYMBOL column's file length,
    /// -1 for the columns that are not SYMBOL; a table with no partitions and no SYMBOL column too.
    @Test
    void checkpointedTxnRoundTripsEveryAtLine() {
        final List<TableFiles.Entry> partitions = List.of(new TableFiles.Entry("default.12", 3L, 4));
        final TableFiles.Txn txn = new TableFiles.Txn(12L, partitions, 4, 3_600_000_000L,
                new long[] {-1L, 0L, -1L, 12_345L});
        final String text = TableFiles.encodeTxn(txn);
        assertThat(text).isEqualTo("12\ndefault.12\t3\t4\n@columns=4\n@ttl=3600000000\n@sym=1:0\n@sym=3:12345\n");
        final TableFiles.Txn read = TableFiles.decodeTxn(text, "_txn");
        assertThat(read.number()).isEqualTo(12L);
        assertThat(read.partitions()).isEqualTo(partitions);
        assertThat(read.checkpointed()).isTrue();
        assertThat(read.columns()).isEqualTo(4);
        assertThat(read.ttlMicrosOrMonths()).isEqualTo(3_600_000_000L);
        assertThat(read.symbolBytes()).containsExactly(-1L, 0L, -1L, 12_345L);

        final TableFiles.Txn bare = TableFiles.decodeTxn(TableFiles.encodeTxn(new TableFiles.Txn(1L, List.of(), 2, 0L,
                new long[] {-1L, -1L})), "_txn");
        assertThat(bare.partitions()).isEmpty();
        assertThat(bare.checkpointed()).isTrue();
        assertThat(bare.ttlMicrosOrMonths()).isZero();
        assertThat(bare.symbolBytes()).containsExactly(-1L, -1L);
    }

    /// An `@` line this build does not know is refused, not skipped: it may name state the table needs.
    @Test
    void unknownAtLineInTxnIsRefused() {
        assertThatThrownBy(() -> TableFiles.decodeTxn("3\n@columns=1\n@ttl=0\n@wal=9\n", "_txn"))
                .isInstanceOf(CdbException.class)
                .hasMessage("cannot read table file line [file=_txn, line=@wal=9]");
    }

    /// A `_meta` line without its `=`, of an unknown key, of a key its format does not know or with a value cut short
    /// is refused, and the error gives the line.
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {"2;name", "2;color=red", "8;compressed=true", "9;compressed=yes",
            "10;nullBooleans=true", "11;nullBooleans=no", "9;view=AA==", "9;refresh=NONE:1", "9;viewInput=x",
            "10;refresh=IMMEDIATE", "10;viewInput=a,1,-,0,0", "10;viewInput=a,1,-,0,0,", "2;col=x", "2;col=:LONG",
            "2;col=x:LONG:nocache", "2;col=x:SYMBOL:colour", "3;col=x:JSON:other", "7;col=x:LONG:generated=text,doc",
            "7;col=x:LONG:generated=blob,doc,JC5h", "7;col=x", "3;col=x:LONG:other",
            "3;col=x:JSON:schema=e30=:more", "10;col=x:BOOLEAN:nullable", "1;col=x:SYMBOL:nocache"})
    void aDamagedMetaLineIsRefused(final int format, final String line) {
        assertCorrupt("format=" + format + "\nname=t\npartitionBy=DAY\n" + line + '\n', line);
    }

    /// A `_meta` without its format, name or partitioning, with a part of a view only, or with a number or a name that
    /// reads as none is refused, and the error gives the file.
    @ParameterizedTest
    @ValueSource(strings = {"", "name=t\npartitionBy=DAY\n", "format=2\npartitionBy=DAY\n", "format=2\nname=t\n",
            "format=10\nname=t\npartitionBy=DAY\nview=AAAA\n",
            "format=11\nname=t\npartitionBy=DAY\nnullBooleans=true\n",
            "format=x\n", "format=2\npartitionBy=CENTURY\n", "format=2\nname=t\npartitionBy=DAY\ncol=a:BLOB\n",
            "format=10\nname=t\npartitionBy=DAY\nview=!\n"})
    void aMetaThatMissesAPartIsRefused(final String text) {
        assertThatThrownBy(() -> TableFiles.decodeMeta(text, "_meta")).isInstanceOf(CdbException.class)
                .hasMessageContaining("file=_meta");
    }

    /// Empty lines of a `_meta` and of a `_txn` are passed over.
    @Test
    void emptyLinesSayNothing() {
        assertThat(TableFiles.decodeMeta("\n" + FORMAT_ONE + "\n\n", "_meta"))
                .isEqualTo(TableFiles.decodeMeta(FORMAT_ONE, "_meta"));
        assertThat(TableFiles.decodeTxn("3\n\n2026-11-01\t5\t2\n\n", "_txn").partitions())
                .isEqualTo(TableFiles.decodeTxn("3\n2026-11-01\t5\t2\n", "_txn").partitions()).hasSize(1);
    }

    /// A `_txn` line cut short, or with a count no partition or column has, is refused; so is one that is no number.
    @ParameterizedTest
    @ValueSource(strings = {"2026-11-01", "\t5\t2", "2026-11-01\t0\t2", "2026-11-01\t-1", "2026-11-01\t5\t-1",
            "2026-11-01\tfive\t2", "@packed=@packed=2026-11-01\t5\t2", "@detached=\t5\t2", "@columns=-1",
            "@columns=1000000", "@columns=x", "@ttl=x", "@sym=1", "@sym=:1", "@sym=-1:1", "@sym=0:-1",
            "@parquet=2026-11-01\t5\t2\t1", "@parquet=\t5\t2\t1\t2", "@parquet=2026-11-01\t0\t2\t1\t2",
            "@parquet=2026-11-01\t5\t0\t1\t2", "@parquet=2026-11-01\t5\t2\t3\t2"})
    void aDamagedTxnLineIsRefused(final String line) {
        assertThatThrownBy(() -> TableFiles.decodeTxn("3\n" + line + '\n', "_txn"))
                .isInstanceOf(CdbException.class).hasMessageContaining("file=_txn");
    }

    /// The definition before a change comes back with its transaction; one without a positive transaction or without
    /// the line that gives it is refused.
    @Test
    void aPreviousDefinitionNamesItsTransaction() {
        final TableFiles.Prev prev = new TableFiles.Prev(4L, FORMAT_ONE);
        assertThat(TableFiles.decodePrev(TableFiles.encodePrev(prev), "_meta.prev")).isEqualTo(prev);
        for (final String damaged : List.of("", "txn=4", FORMAT_ONE, "txn=0\nx", "txn=-2\nx", "txn=four\nx")) {
            assertThatThrownBy(() -> TableFiles.decodePrev(damaged, "_meta.prev")).as(damaged)
                    .isInstanceOf(CdbException.class).hasMessageContaining("file=_meta.prev");
        }
    }

    /// A name that could leave its folder or break a line of `_meta` is refused.
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", ".", ".a", "a/b", "a\\b", "a:b", "a,b", "a\nb", "a\u007fb"})
    void aNameThatIsNoFileNameIsRefused(final String name) {
        assertThatThrownBy(() -> TableFiles.checkName(name, "table")).isInstanceOf(CdbException.class)
                .hasMessageContaining("name=" + name);
    }

    /// A point inside, a space and a letter that is not ASCII are allowed in a name.
    @Test
    void aNameOfOneFileIsTaken() {
        assertThatCode(() -> TableFiles.checkName("a.b c\u00e9", "table")).doesNotThrowAnyException();
    }

    /// A `@sym` line for a column at or past `@columns`, or with no `@columns` at all, is refused.
    @Test
    void symPastTheColumnsIsRefused() {
        assertThatThrownBy(() -> TableFiles.decodeTxn("3\n@columns=2\n@ttl=0\n@sym=2:10\n", "_txn"))
                .isInstanceOf(CdbException.class)
                .hasMessage("cannot read table file line [file=_txn, line=@sym=2:10]");
        assertThatThrownBy(() -> TableFiles.decodeTxn("3\n@sym=0:10\n", "_txn"))
                .isInstanceOf(CdbException.class)
                .hasMessage("cannot read table file line [file=_txn, line=@sym without @columns]");
    }

    private static void assertCorrupt(final String text, final String line) {
        assertThatThrownBy(() -> TableFiles.decodeMeta(text, "_meta"))
                .isInstanceOf(CdbException.class)
                .hasMessage("cannot read table file line [file=_meta, line=" + line + ']');
    }

    /// A `_meta` written before months were kept apart reads its positive `ttl=` as the same span in microseconds,
    /// and a month TTL, negative, round-trips.
    @Test
    void aPositiveTtlStaysASpanAndMonthsRoundTrip() {
        final TableDef span = TableFiles.decodeMeta(FORMAT_ONE.replace("ttl=0", "ttl=2592000000000"), "_meta");
        assertThat(span.ttlMicrosOrMonths()).isEqualTo(30L * Retention.DAY_MICROS);
        final long jan1 = StoreRows.micros("2026-01-01T00:00:00Z");
        assertThat(Retention.expired(jan1, PartitionBy.DAY, span.ttlMicrosOrMonths(),
                StoreRows.micros("2026-01-31T23:59:59Z"))).isFalse();
        assertThat(Retention.expired(jan1, PartitionBy.DAY, span.ttlMicrosOrMonths(),
                StoreRows.micros("2026-02-01T00:00:00Z"))).isTrue();
        final TableDef months = span.withTtlMicrosOrMonths(-3L);
        assertThat(TableFiles.decodeMeta(TableFiles.encodeMeta(months), "_meta")).isEqualTo(months);
    }
}

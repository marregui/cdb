package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import dev.marregui.cdb.ArraySamples;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.UuidSamples;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.SymbolDictionary;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;

/// A table keyed by a TIMESTAMP bucket then a SYMBOL key, the shape of `SAMPLE BY 1h` with one SYMBOL key, finds each
/// row's group through its cache of the current bucket's groups by dictionary key, and answers as the table that finds
/// every group by hash: the same groups in the same order, the same keys and every aggregate bit for bit, serially and
/// merged from frames in frame order. The DOUBLE values are quarters, so their sums are exact in any order. Seed in the
/// output; replay with `-Dcdb.sample_symbol.seed=<seed>`.
class SampleBySymbolCacheTest {

    private static final long SEED = Long.getLong("cdb.sample_symbol.seed", System.nanoTime());
    private static final long HOUR = 3_600_000_000L;
    private static final CdbType[] COLUMNS = {CdbType.LONG, CdbType.DOUBLE, CdbType.TIMESTAMP, CdbType.SYMBOL};
    private static final List<CdbType> KEY_TYPES = List.of(CdbType.TIMESTAMP, CdbType.SYMBOL);
    private static final Bound X = new Bound.Column(0, CdbType.LONG);
    private static final Bound D = new Bound.Column(1, CdbType.DOUBLE);
    private static final List<Bound.Agg> AGGS = List.of(
            agg("count", CdbType.LONG),
            agg("sum", CdbType.LONG, X),
            agg("avg", CdbType.DOUBLE, D),
            agg("min", CdbType.LONG, X),
            agg("max", CdbType.DOUBLE, D),
            agg("first", CdbType.LONG, X),
            agg("last", CdbType.DOUBLE, D),
            agg("count_distinct", CdbType.LONG, X));
    private static final int TRIALS = 12;
    private static final int HIT_BUCKETS = 100;
    private static final int HIT_ROWS_PER_BUCKET = 2_000;
    private static final int HIT_SYMBOLS = 100;

    private Random random;
    // values the test's dictionaries gave since the test last reset it: a table finding a keyed row's group by hash
    // reads the row's text from the dictionary to hash it, and a row the cache groups reads none, so the reads a cached
    // table saves on the pages a hashed table is fed are the rows the cache grouped
    private long lookups;

    /// A generator per test, from the run's seed and the test's name, so one test replays alone.
    @BeforeEach
    void seed(final TestInfo info) {
        System.out.println(info.getDisplayName() + " seed=" + SEED);
        random = new Random(SEED ^ info.getDisplayName().hashCode());
    }

    /// Random pages: bucket runs of random length that sometimes return to an earlier bucket, interleaved symbols, NULL
    /// symbols and NULL buckets, rows of a keyed page held as text, pages of a second dictionary and pages of text
    /// only, and a dictionary that grows across pages. The cached table answers as the hashed one fed the same pages;
    /// partial tables of frames merged in frame order, then fed more pages, answer alike and as the serial table.
    @Test
    void cachedGroupsAnswerAsHashedGroups() {
        for (int t = 0; t < TRIALS; t++) {
            final List<Page> pages = pages(2_000 + random.nextInt(30_000));
            final int fed = random.nextInt(pages.size() + 1);
            final int frames = 1 + random.nextInt(6);
            final int[] cuts = new int[frames + 1];
            for (int f = 1; f < frames; f++) {
                cuts[f] = random.nextInt(fed + 1);
            }
            cuts[frames] = fed;
            Arrays.sort(cuts);
            final AggTable cached = feed(new AggTable(KEY_TYPES, AGGS, 0), pages, 0, pages.size());
            final AggTable hashed = feed(AggTable.hashedOnly(KEY_TYPES, AGGS, 0), pages, 0, pages.size());
            final AggTable cachedMerged = merged(pages, cuts, true);
            final AggTable hashedMerged = merged(pages, cuts, false);
            final String trial = "trial " + t + ", cuts " + Arrays.toString(cuts);
            // mixed pages can favour probing once per run; the interleaved-symbol tests measure cache hits
            final List<List<Object>> expected = cells(hashed);
            assertThat(cells(cached)).as(trial).containsExactlyElementsOf(expected);
            assertThat(cells(hashedMerged)).as(trial).containsExactlyElementsOf(expected);
            assertThat(cells(cachedMerged)).as(trial).containsExactlyElementsOf(expected);
        }
    }

    /// `SAMPLE BY 1h` keyed by a SYMBOL of 100 values interleaved row by row: of 200,000 rows in 100 hourly buckets,
    /// over 90 % find their group through the cache, and none in the hashed table.
    @Test
    void interleavedSymbolsTakeTheCache() {
        final Dictionary dictionary = new Dictionary();
        for (int s = 0; s < HIT_SYMBOLS; s++) {
            dictionary.add("s" + s);
        }
        final int rows = HIT_BUCKETS * HIT_ROWS_PER_BUCKET;
        final List<Page> pages = new ArrayList<>();
        for (int start = 0; start < rows; start += Page.CAPACITY) {
            final int size = Math.min(Page.CAPACITY, rows - start);
            final Vector[] columns = columns(size);
            for (int i = 0; i < size; i++) {
                final int row = start + i;
                columns[0].setLong(i, random.nextInt(1_000));
                columns[1].setDouble(i, random.nextInt(400) / 4.0);
                columns[2].setLong(i, (long) (row / HIT_ROWS_PER_BUCKET) * HOUR);
                columns[3].setSymbol(i, dictionary, random.nextInt(HIT_SYMBOLS));
            }
            pages.add(new Page(columns, size));
        }
        lookups = 0;
        final AggTable cached = feed(new AggTable(KEY_TYPES, AGGS, 0), pages, 0, pages.size());
        final long cachedLookups = lookups;
        lookups = 0;
        final AggTable hashed = feed(AggTable.hashedOnly(KEY_TYPES, AGGS, 0), pages, 0, pages.size());
        final long hits = lookups - cachedLookups;
        System.out.println("hitRate=" + hits * 100.0 / rows + '%');
        assertThat(cached.groups()).isEqualTo(HIT_BUCKETS * HIT_SYMBOLS);
        assertThat(hits).isGreaterThan(rows * 9L / 10);
        assertThat(cells(cached)).containsExactlyElementsOf(cells(hashed));
    }

    /// A dictionary of 2,000,000 keys, 100 buckets of the same 2,000 low keys, then one bucket of 20 keys spread to
    /// the dictionary's end: the cache of a bucket's groups is sized by what one bucket holds, not by the groups of
    /// every bucket, so it stays within 32 bytes per group and never outgrows the dictionary.
    @Test
    void bucketCacheIsBoundedByOneBucket() {
        final Dictionary dictionary = new Dictionary();
        for (int s = 0; s < 2_000_000; s++) {
            dictionary.add("s" + s);
        }
        final int buckets = 100;
        final int symbols = 2_000;
        final int spread = 20;
        final int rows = buckets * symbols + spread;
        final AggKeys keys = new AggKeys(KEY_TYPES);
        final int[] out = new int[Page.CAPACITY];
        for (int start = 0; start < rows; start += Page.CAPACITY) {
            final int size = Math.min(Page.CAPACITY, rows - start);
            final Vector[] columns = columns(size);
            for (int i = 0; i < size; i++) {
                final int row = start + i;
                final boolean last = row >= buckets * symbols;
                final int r = row - buckets * symbols;
                columns[2].setLong(i, (last ? buckets : row / symbols) * HOUR);
                columns[3].setSymbol(i, dictionary, last ? 800_000 + r * 39_000 : row % symbols);
            }
            assertThat(keys.groupsOf(keys(columns), size, out)).isTrue();
        }
        final long slots = keys.bucketCacheSlots();
        System.out.println("groups=" + keys.size() + " cacheSlots=" + slots + " bytesPerGroup="
                + slots * Long.BYTES / keys.size());
        assertThat(keys.size()).isEqualTo(rows);
        assertThat(slots * Long.BYTES / keys.size()).isLessThanOrEqualTo(32L);
        assertThat(slots).isLessThanOrEqualTo(dictionary.size());
    }

    /// `SAMPLE BY 1h` keyed by a SYMBOL of 20,000 values, past the cache's 4,096-slot floor, interleaved row by row:
    /// of 10,000,000 rows in 50 hourly buckets, over 80 % find their group through the cache.
    @Test
    void manySymbolsTakeTheCache() {
        final int symbols = 20_000;
        final int buckets = 50;
        final int perBucket = 200_000;
        final Dictionary dictionary = new Dictionary();
        for (int s = 0; s < symbols; s++) {
            dictionary.add("s" + s);
        }
        // every symbol in every bucket, in one random order repeated
        final int[] order = new int[symbols];
        for (int s = 0; s < symbols; s++) {
            final int j = random.nextInt(s + 1);
            order[s] = order[j];
            order[j] = s;
        }
        final long rows = (long) buckets * perBucket;
        final AggKeys keys = new AggKeys(KEY_TYPES);
        final long cachedLookups = lookups(keys, dictionary, order, perBucket, rows);
        final long hits = lookups(new AggKeys(KEY_TYPES, false), dictionary, order, perBucket, rows) - cachedLookups;
        System.out.println("hitRate=" + hits * 100.0 / rows + "% cacheSlots=" + keys.bucketCacheSlots());
        assertThat(keys.size()).isEqualTo(buckets * symbols);
        assertThat(hits).isGreaterThan(rows * 8 / 10);
    }

    // the dictionary reads of `keys` grouping `rows` rows, `perBucket` rows per hourly bucket, the symbols `order`
    // repeated: through its cache where it has one, else row by row by hash
    private long lookups(
            final AggKeys keys,
            final Dictionary dictionary,
            final int[] order,
            final int perBucket,
            final long rows
    ) {
        final int[] out = new int[Page.CAPACITY];
        final Vector[] columns = columns(Page.CAPACITY);
        final Vector[] keyVectors = keys(columns);
        lookups = 0;
        for (long start = 0; start < rows; start += Page.CAPACITY) {
            final int size = (int) Math.min(Page.CAPACITY, rows - start);
            for (int i = 0; i < size; i++) {
                columns[2].setLong(i, (start + i) / perBucket * HOUR);
                columns[3].setSymbol(i, dictionary, order[(int) ((start + i) % order.length)]);
            }
            if (!keys.groupsOf(keyVectors, size, out)) {
                for (int i = 0; i < size; i++) {
                    keys.groupOf(keyVectors, i);
                }
            }
        }
        return lookups;
    }

    private static AggTable feed(final AggTable table, final List<Page> pages, final int from, final int to) {
        for (int p = from; p < to; p++) {
            final Page page = pages.get(p);
            table.add(page, keys(page.columns));
        }
        return table;
    }

    // the pages [cuts[f], cuts[f + 1]) of each frame in a table of their own, merged in frame order into the first or
    // into an empty table, then the pages after the last cut fed to the merged table
    private AggTable merged(final List<Page> pages, final int[] cuts, final boolean cache) {
        final List<AggTable> frames = new ArrayList<>();
        for (int f = 0; f + 1 < cuts.length; f++) {
            frames.add(feed(table(cache), pages, cuts[f], cuts[f + 1]));
        }
        final boolean intoFirst = random.nextBoolean();
        final AggTable merged = intoFirst ? frames.getFirst() : table(cache);
        for (int f = intoFirst ? 1 : 0; f < frames.size(); f++) {
            merged.merge(frames.get(f), QueryContext.uncancellable());
        }
        return feed(merged, pages, cuts[cuts.length - 1], pages.size());
    }

    private static AggTable table(final boolean cache) {
        return cache ? new AggTable(KEY_TYPES, AGGS, 0) : AggTable.hashedOnly(KEY_TYPES, AGGS, 0);
    }

    // `rows` rows in pages of 1 to Page.CAPACITY rows
    private List<Page> pages(final int rows) {
        final Dictionary dictionary = new Dictionary();
        final Dictionary other = new Dictionary();
        final List<String> names = new ArrayList<>();
        final List<Page> pages = new ArrayList<>();
        long bucket = 0;
        int runLeft = 0;
        long runBucket = bucket;
        for (int start = 0; start < rows;) {
            final int size = Math.min(rows - start, 1 + random.nextInt(Page.CAPACITY));
            // most pages keyed by the table's dictionary, some by another, some held as text only
            final int pick = random.nextInt(100);
            final Dictionary by = pick < 85 ? dictionary : pick < 93 ? other : null;
            final Vector[] columns = columns(size);
            for (int i = 0; i < size; i++) {
                if (runLeft == 0) {
                    runLeft = 1 + random.nextInt(random.nextBoolean() ? 8 : 600);
                    final int kind = random.nextInt(100);
                    if (kind < 5) {
                        runBucket = Vector.NULL_LONG;
                    } else if (kind < 12 && bucket > 0) {
                        runBucket = random.nextInt((int) (bucket / HOUR) + 1) * HOUR;
                    } else {
                        bucket += random.nextInt(3) * HOUR;
                        runBucket = bucket;
                    }
                }
                runLeft--;
                columns[0].setLong(i, random.nextInt(10) == 0 ? Vector.NULL_LONG : random.nextInt(1_000));
                columns[1].setDouble(i, (random.nextInt(400) - 200) / 4.0);
                columns[2].setLong(i, runBucket);
                // a new symbol now and then, so the dictionary grows across pages
                if (names.isEmpty() || random.nextInt(200) == 0) {
                    names.add("s" + names.size());
                }
                final String name = names.get(random.nextInt(names.size()));
                final int kind = random.nextInt(100);
                if (kind < 5) {
                    columns[3].setText(i, null);
                } else if (by == null || kind < 10) {
                    columns[3].setText(i, name);
                } else {
                    columns[3].setSymbol(i, by, by.keyOrAdd(name));
                }
            }
            pages.add(new Page(columns, size));
            start += size;
        }
        return pages;
    }

    private static Vector[] columns(final int size) {
        final Vector[] columns = new Vector[COLUMNS.length];
        for (int c = 0; c < columns.length; c++) {
            columns[c] = Vector.of(COLUMNS[c], size);
        }
        return columns;
    }

    // the key vectors of a page: the bucket, then the symbol
    private static Vector[] keys(final Vector[] columns) {
        return new Vector[] {columns[2], columns[3]};
    }

    // every group in order, a row of its keys then its aggregates, DOUBLE as raw bits
    private static List<List<Object>> cells(final AggTable table) {
        final List<List<Object>> cells = new ArrayList<>();
        final Vector bucket = Vector.of(CdbType.TIMESTAMP, 1);
        final Vector symbol = Vector.of(CdbType.SYMBOL, 1);
        for (int g = 0; g < table.groups(); g++) {
            final List<Object> row = new ArrayList<>();
            table.writeKey(g, 0, bucket, 0);
            row.add(bucket.getLong(0));
            table.writeKey(g, 1, symbol, 0);
            row.add(String.valueOf(symbol.textAt(0)));
            for (int a = 0; a < table.aggregates(); a++) {
                final Vector out = Vector.of(AGGS.get(a).type(), 1);
                table.writeAggregate(g, a, out, 0);
                row.add(switch (out.type) {
                    case LONG, TIMESTAMP, TIMESTAMP_NS -> out.getLong(0);
                    case DOUBLE -> Double.doubleToRawLongBits(out.getDouble(0));
                    case BOOLEAN -> out.getBoolean(0);
                    case SYMBOL, VARCHAR, JSON -> String.valueOf(out.textAt(0));
                    case UUID -> UuidSamples.at(out, 0);
                    case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> ArraySamples.at(out, 0);
                });
            }
            cells.add(row);
        }
        return cells;
    }

    private static Bound.Agg agg(final String function, final CdbType type, final Bound... args) {
        return new Bound.Agg(function, List.of(args), false, type);
    }

    /// A dictionary that keys its values densely from 0 in the order they are added, grows, and counts the values it
    /// gives in the test's `lookups`.
    private final class Dictionary implements SymbolDictionary {

        private final Map<String, Integer> keys = new HashMap<>();
        private final List<String> values = new ArrayList<>();

        @Override
        public String valueOf(final int key) {
            lookups++;
            return values.get(key);
        }

        @Override
        public int size() {
            return values.size();
        }

        @Override
        public int keyOf(final String value) {
            final Integer key = keys.get(value);
            return key == null ? -1 : key;
        }

        int add(final String value) {
            keys.put(value, values.size());
            values.add(value);
            return values.size() - 1;
        }

        int keyOrAdd(final String value) {
            final int key = keyOf(value);
            return key < 0 ? add(value) : key;
        }
    }
}

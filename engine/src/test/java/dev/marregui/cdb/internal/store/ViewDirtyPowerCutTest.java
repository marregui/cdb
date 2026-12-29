package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.Executor;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.RefreshPolicy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.store.schema.ViewDef;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.store.schema.ViewMapping;

import static dev.marregui.cdb.internal.store.PowerCuts.delete;
import static dev.marregui.cdb.internal.store.PowerCuts.fingerprint;
import static dev.marregui.cdb.internal.store.PowerCuts.mix;
import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;

/// A power cut after any operation of a table's commits and of its view's refreshes leaves a disk on which every day
/// whose stored sum differs from the sum of the table's rows is still marked: to be computed, or as one whose rows
/// were dropped. The view here is one sum per day, refreshed by the test through the calls a refresh makes, so no
/// query is involved. One seeded workload runs once under a [DiskModel], as in [StorePowerCutTest]; every cut point is
/// then checked on the images the model builds of it, each image refreshed once to show that it converges.
class ViewDirtyPowerCutTest {

    static final long DAY1 = micros("2026-11-01T00:00:00Z");
    static final long DAY2 = DAY1 + Retention.DAY_MICROS;
    static final long DAY3 = DAY2 + Retention.DAY_MICROS;
    static final long DAY4 = DAY3 + Retention.DAY_MICROS;
    static final TableDef B = new TableDef("b", List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("v", CdbType.LONG)), 0, PartitionBy.DAY, List.of(), 0L);
    static final TableDef MV = new TableDef("mv", List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("total", CdbType.LONG)), 0, PartitionBy.DAY, List.of(), 0L)
            .withView(new ViewDef("SELECT ts, sum(v) total FROM b SAMPLE BY 1d",
                    new RefreshPolicy(RefreshPolicy.Kind.ON_READ, 0L),
                    List.of(new ViewInput("b", ViewMapping.EXACT, 1L, "d", 0L, 0L))));
    private static final long[] DAYS = {DAY1, DAY2, DAY3, DAY4};
    private static final long SEED = Long.getLong("cdb.powercut.seed", System.nanoTime());
    // adversarial images at every third point, as the column change power-cut test, whose workload is of this size
    private static final int STRIDE = 3;
    // the workload holds no writer across another's request: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;
    // the clock of the planned changes: none of them reads it
    private static final long NOW_MICROS = DAY4;

    @TempDir
    private static Path dir;

    private static DiskModel model;

    @BeforeAll
    static void runTheWorkload() throws IOException {
        System.out.println("ViewDirtyPowerCutTest seed=" + SEED);
        final Path root = dir.resolve("store");
        Files.createDirectories(root);
        model = new DiskModel(root);
        final Random random = new Random(SEED);
        StoreFiles.recorder = model;
        try {
            beforeReopen(root, random);
            afterReopen(root, random);
        } finally {
            StoreFiles.recorder = null;
        }
        System.out.println("ViewDirtyPowerCutTest operations=" + model.operations());
    }

    /// The durable state after every operation has a mark for every day the view is behind on.
    @Test
    void everyStrictImageKeepsItsMarks() throws IOException {
        final Set<String> verified = new HashSet<>();
        for (int k = 0; k <= model.operations(); k++) {
            verify(verified, "strict", k, model.at(k).strictImage(), SEED);
        }
    }

    /// The same check on adversarial images: at every third operation, one seeded mix of what was not forced.
    @Test
    void everyAdversarialImageKeepsItsMarks() throws IOException {
        final Set<String> verified = new HashSet<>();
        for (int k = 0; k <= model.operations(); k += STRIDE) {
            final long seed = mix(SEED * 1_000_003L + k);
            verify(verified, "adversarial", k, model.at(k).adversarialImage(seed), seed);
        }
    }

    static void change(final Store store, final String sql) {
        final Plan.Change plan = (Plan.Change) Planner.plan(Parser.parse(sql), store::def, NOW_MICROS);
        Executor.execute(plan, store, NOW_MICROS);
    }

    // each day whose stored sum is not that of the table's rows is marked; returns the stored sums
    static Map<Long, Long> checkMarks(final Store store, final String cut) {
        final Map<Long, Long> truth = sums(store, B.name());
        final Map<Long, Long> stored = sums(store, MV.name());
        final TimeSpans toCompute = toCompute(store);
        final TimeSpans removed = removed(store);
        for (final long day : DAYS) {
            if (!Objects.equals(truth.get(day), stored.get(day))) {
                assertThat(isTouched(toCompute, day) || isTouched(removed, day))
                        .as("day " + day + " is marked, its table has " + truth.get(day) + " and its view "
                                + stored.get(day) + cut).isTrue();
            }
            if (isTouched(removed, day)) {
                assertThat(truth.get(day)).as("day " + day + " marked as dropped has no rows" + cut).isNull();
            }
        }
        // the workload takes the first day's rows away by a drop alone: its sum is never to be computed from nothing
        if (stored.containsKey(DAY1) && !truth.containsKey(DAY1)) {
            assertThat(isTouched(removed, DAY1)).as("the dropped day is marked as such" + cut).isTrue();
        }
        return stored;
    }

    static boolean isTouched(final TimeSpans spans, final long day) {
        return !spans.intersect(TimeSpans.of(day, day + Retention.DAY_MICROS - 1L)).isEmpty();
    }

    static void membership(final Store store, final PartitionAction action) {
        try (final TableWriter b = store.writer(B.name(), WAIT_MILLIS)) {
            assertThat(b.changePartitionMembership(action, new long[] {DAY2})).isOne();
        }
    }

    // stores the sum of every marked day whose rows were not dropped, by the calls a refresh of the view makes
    static void refresh(final Store store) {
        final Map<String, Long> upTo = store.views().begin(MV.name());
        final Map<Long, Long> truth;
        final TimeSpans toCompute;
        final TimeSpans removed;
        try (final TableReader reader = store.freshReader(B.name())) {
            toCompute = toCompute(store);
            removed = removed(store);
            truth = sums(reader);
        }
        final Map<Long, Long> stored = sums(store, MV.name());
        ScopedValue.where(Store.VIEW_WRITE, MV.name()).run(() -> {
            try (final TableWriter writer = store.writer(MV.name(), WAIT_MILLIS)) {
                boolean changed = false;
                boolean appended = false;
                for (final long day : DAYS) {
                    if (!isTouched(toCompute, day) || isTouched(removed, day)) {
                        continue;
                    }
                    if (stored.containsKey(day)) {
                        writer.dropPartition(day);
                        changed = true;
                    }
                    if (truth.containsKey(day)) {
                        row(writer, day, truth.get(day));
                        changed = true;
                        appended = true;
                    }
                }
                if (changed) {
                    if (!appended) {
                        writer.markDelete();
                    }
                    writer.commit();
                }
            }
        });
        store.views().cleared(MV.name(), TimeSpans.ALL, Map.of(B.name(), TimeSpans.ALL), upTo);
    }

    static TimeSpans removed(final Store store) {
        return store.views().dirty(MV.name()).removed().getOrDefault(B.name(), TimeSpans.NONE);
    }

    static void row(final TableWriter writer, final long ts, final long value) {
        writer.newRow(ts);
        writer.putLong(1, value);
        writer.endRow();
    }

    // by day, the sum of the second column's values
    static Map<Long, Long> sums(final Store store, final String table) {
        try (final TableReader reader = store.freshReader(table)) {
            return sums(reader);
        }
    }

    static TimeSpans toCompute(final Store store) {
        final Views.Dirty dirty = store.views().dirty(MV.name());
        return dirty.own().union(dirty.input().getOrDefault(B.name(), TimeSpans.NONE));
    }

    // after a reopen, a day dropped, one detached and attached again, one replaced and emptied, and all truncated
    private static void afterReopen(final Path root, final Random random) {
        try (final Store store = open(root)) {
            refresh(store);
            change(store, "ALTER TABLE b DROP PARTITION LIST '2026-11-01'");
            commit(store, random, DAY3);
            refresh(store);
            membership(store, PartitionAction.DETACH);
            commit(store, random, DAY4);
            refresh(store);
            membership(store, PartitionAction.ATTACH);
            commit(store, random, DAY2);
            refresh(store);
            change(store, "INSERT INTO b REPLACE WHERE ts IN '2026-11-03' VALUES ('2026-11-03T01:00:00.000000Z', 7)");
            commit(store, random, DAY4);
            change(store, "INSERT INTO b REPLACE WHERE ts IN '2026-11-04' SELECT * FROM b WHERE v = 0 AND v = 1");
            refresh(store);
            commit(store, random, DAY3);
            try (final TableWriter b = store.writer(B.name(), WAIT_MILLIS)) {
                b.truncate();
                row(b, DAY2 + random.nextLong(Retention.DAY_MICROS), 5L);
                b.commit();
            }
            commit(store, random, DAY3);
        }
    }

    // logged commits over three days, late rows, an UPDATE and a DELETE, each before a refresh, and one that waits for
    // the next open
    private static void beforeReopen(final Path root, final Random random) {
        try (final Store store = open(root)) {
            store.create(B, false);
            commit(store, random, DAY1);
            store.create(MV, false);
            commit(store, random, DAY1);
            refresh(store);
            for (final long day : new long[] {DAY2, DAY3, DAY2, DAY1}) {
                commit(store, random, day);
            }
            refresh(store);
            commit(store, random, DAY3);
            commit(store, random, DAY1);
            refresh(store);
            change(store, "UPDATE b SET v = v + 1 WHERE ts >= '2026-11-02' AND ts < '2026-11-03'");
            commit(store, random, DAY3);
            refresh(store);
            change(store, "DELETE FROM b WHERE ts >= '2026-11-03' AND ts < '2026-11-04'");
            refresh(store);
            commit(store, random, DAY2);
        }
    }

    private static void check(final Path image, final String cut) {
        try (final Store store = open(image)) {
            if (store.def(MV.name()) == null) {
                return;
            }
            final Map<Long, Long> kept = checkMarks(store, cut);
            refresh(store);
            final Map<Long, Long> truth = sums(store, B.name());
            final Map<Long, Long> stored = sums(store, MV.name());
            for (final long day : DAYS) {
                if (isTouched(removed(store), day)) {
                    assertThat(stored.get(day)).as("a refresh keeps a dropped day's sum" + cut)
                            .isEqualTo(kept.get(day));
                } else {
                    assertThat(stored.get(day)).as("a refresh stores the sum of day " + day + cut)
                            .isEqualTo(truth.get(day));
                }
            }
            assertThat(toCompute(store).isEmpty()).as("a refresh leaves nothing to compute" + cut).isTrue();
        } catch (final RuntimeException e) {
            throw new AssertionError("cannot open the image or refresh its view" + cut, e);
        }
        try (final Store store = open(image)) {
            checkMarks(store, cut + " reopened");
        }
    }

    private static void commit(final Store store, final Random random, final long day) {
        try (final TableWriter b = store.writer(B.name(), WAIT_MILLIS)) {
            row(b, day + random.nextLong(Retention.DAY_MICROS), 1L + random.nextInt(1_000));
            b.commit();
        }
    }

    private static Store open(final Path root) {
        final Store store = Store.open(root);
        // a checkpoint every third commit, so marks are stored while later commits wait in the log
        store.checkpointRecords = 3;
        return store;
    }

    private static Map<Long, Long> sums(final TableReader reader) {
        final Map<Long, Long> sums = new TreeMap<>();
        for (final String row : rows(reader)) {
            final int bar = row.indexOf('|');
            sums.merge(Retention.floor(Long.parseLong(row.substring(0, bar)), PartitionBy.DAY),
                    Long.parseLong(row.substring(bar + 1)), Long::sum);
        }
        return sums;
    }

    // checks the image of cut point k unless verified holds an equal one
    private static void verify(final Set<String> verified, final String kind, final int k,
            final SortedMap<String, byte[]> image, final long seed) throws IOException {
        if (!verified.add(fingerprint(image))) {
            return;
        }
        final Path target = dir.resolve(kind + "-" + k + "-" + verified.size());
        DiskModel.write(target, image);
        try {
            check(target, " [kind=" + kind + ", k=" + k + ", op=" + model.describe(k - 1) + ", seed=" + SEED
                    + ", imageSeed=" + seed + ']');
        } finally {
            delete(target);
        }
    }
}

package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.store.files.ViewFiles;
import dev.marregui.cdb.internal.store.schema.TimeSpans;

import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.B;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.DAY1;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.DAY2;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.MV;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.refresh;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.row;
import static dev.marregui.cdb.internal.store.ViewPowerCutTest.QUERY;
import static dev.marregui.cdb.internal.store.ViewPowerCutTest.text;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A view's state file: what it holds reads back the same, what is not one is refused, and a store writes it when a
/// checkpoint finds it changed and reads it at open.
class ViewFilesTest {

    private static final String SOURCE = "test";
    // no test holds a writer across another's request: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;

    /// A checkpoint that finds the state as it is on disk does not write it again.
    @Test
    void aCheckpointWritesTheStateOnlyWhenChanged(@TempDir final Path root) throws IOException {
        try (final Store store = refreshed(root)) {
            // each commit is a checkpoint
            store.directRows = 1;
            commit(store, DAY2);
            final Path file = stateFile(root);
            Files.delete(file);
            commit(store, DAY2);

            assertThat(file).doesNotExist();

            commit(store, DAY1);

            assertThat(file).exists();
        }
    }

    /// A lost state file with a day whose rows were dropped: the view says it is invalid, and the stored day stays.
    @Test
    void aLostStateKeepsADroppedDay(@TempDir final Path root) throws IOException {
        try (final Cdb cdb = Cdb.open(root)) {
            createView(cdb);
            cdb.run("ALTER TABLE b DROP PARTITION LIST '2026-11-01'");
        }
        Files.delete(stateFile(root));
        try (final Cdb cdb = Cdb.open(root)) {
            assertThatThrownBy(() -> cdb.run("REFRESH MATERIALIZED VIEW mv")).isInstanceOf(CdbException.class);
            assertThat(text(cdb.run("SELECT * FROM mv ORDER BY ts"))).contains(DAY1 + "=1");
        }
    }

    /// A view with stored rows whose state is lost or cannot be read has all of it yet to store and is invalid, as
    /// which of its rows have no source left is not known; one that stored nothing yet needs no file. The store opens
    /// either way.
    @Test
    void aLostStateLeavesAllToStore(@TempDir final Path root) throws IOException {
        try (final Store store = Store.open(root)) {
            store.create(B, false);
            store.create(MV, false);
        }
        final Path file = root.resolve(MV.name()).resolve(ViewFiles.VIEW);
        Files.deleteIfExists(file);
        try (final Store store = Store.open(root)) {
            assertThat(store.views().dirty(MV.name()).own()).isEqualTo(TimeSpans.ALL);
            assertThat(store.views().statuses().getFirst().state()).isEqualTo("filling");
            commit(store, DAY1);
            refresh(store);
        }
        // none, then two of a later release, the second with a cause this one does not know
        for (final String text : List.of("", "format=9\n", "format=1\nown=\ninvalid=other:\nend=\n")) {
            Files.delete(file);
            if (!text.isEmpty()) {
                Files.writeString(file, text);
            }
            try (final Store store = Store.open(root)) {
                assertThat(store.views().dirty(MV.name()).own()).as(text).isEqualTo(TimeSpans.ALL);
                assertThat(store.views().statuses().getFirst().state()).as(text).isEqualTo("invalid");
                assertThat(store.views().statuses().getFirst().invalidityOrNull()).as(text)
                        .isEqualTo(Views.Invalidity.STATE_UNREADABLE);
                // a change to store, for the next text to replace
                commit(store, DAY1);
            }
        }
    }

    /// A folder says its state lacks changes from the mark until it is cleared, and either can be done twice; the state
    /// itself is left as it is.
    @Test
    void aMissedStateIsMarkedBesideIt(@TempDir final Path dir) throws IOException {
        ViewFiles.write(dir, "one");

        assertThat(ViewFiles.isMissed(dir)).isFalse();

        ViewFiles.markMissed(dir);
        ViewFiles.markMissed(dir);

        assertThat(ViewFiles.isMissed(dir)).isTrue();
        assertThat(ViewFiles.read(dir)).isEqualTo("one");

        ViewFiles.clearMissed(dir);
        ViewFiles.clearMissed(dir);

        assertThat(ViewFiles.isMissed(dir)).isFalse();
        assertThat(ViewFiles.read(dir)).isEqualTo("one");
    }

    /// The state cut after its first two lines, a prefix of what was written, does not read as a view with nothing to
    /// store and nothing gone.
    @Test
    void aStateCutAtALineIsNotRead(@TempDir final Path root) throws IOException {
        try (final Store store = refreshed(root)) {
            commit(store, DAY1);
        }
        final Path file = stateFile(root);
        final String text = Files.readString(file);
        assertThat(text).contains("\ninput=");
        Files.writeString(file, text.substring(0, text.indexOf("\ninput=") + 1));
        try (final Store store = Store.open(root)) {
            assertThat(store.views().statuses().getFirst().invalidityOrNull())
                    .isEqualTo(Views.Invalidity.STATE_UNREADABLE);
        }
    }

    /// A state of a later format is not read, and stays for the release that wrote it, whatever is committed, until a
    /// full refresh makes the view valid.
    @Test
    void aStateOfALaterFormatIsKept(@TempDir final Path root) throws IOException {
        try (final Cdb cdb = Cdb.open(root)) {
            createView(cdb);
        }
        final Path file = stateFile(root);
        final String later = Files.readString(file).replace("format=1\n", "format=2\n");
        assertThat(later).startsWith("format=2\n");
        Files.writeString(file, later);
        Cdb.open(root).close();

        assertThat(file).content().isEqualTo(later);

        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("INSERT INTO b VALUES ('2026-11-01T03:00:00Z', 5)");
            cdb.run("ALTER TABLE b DROP PARTITION LIST '2026-11-02'");
        }

        assertThat(file).content().isEqualTo(later);

        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("REFRESH MATERIALIZED VIEW mv FULL");
            assertThat(text(cdb.run("SELECT * FROM mv ORDER BY ts"))).contains(DAY1 + "=6", DAY2 + "=2");
        }

        assertThat(file).content().startsWith("format=1\n");
    }

    /// What a view has yet to store survives a close and an open, with the reason it cannot be refreshed.
    @Test
    void aStoreReadsTheStateAtOpen(@TempDir final Path root) {
        final Views.Dirty before;
        try (final Store store = refreshed(root)) {
            commit(store, DAY2);
            store.views().markOwn(MV.name(), TimeSpans.of(DAY1, DAY1));
            store.views().invalid(MV.name(), Views.Invalidity.NOT_PLANNED, "no column v");
            commit(store, DAY2 + 5L);
            before = store.views().dirty(MV.name());
        }
        try (final Store store = Store.open(root)) {
            final Views.Dirty after = store.views().dirty(MV.name());
            assertThat(after.own()).isEqualTo(before.own()).isEqualTo(TimeSpans.of(DAY1, DAY1));
            assertThat(after.input()).isEqualTo(before.input()).isNotEmpty();
            assertThat(after.removed()).isEqualTo(before.removed());
            assertThat(store.views().statuses().getFirst().reason()).isEqualTo("no column v");
            assertThat(store.views().statuses().getFirst().invalidityOrNull())
                    .isEqualTo(Views.Invalidity.NOT_PLANNED);
            assertThat(store.def(MV.name())).isEqualTo(MV);
        }
    }

    /// Every field reads back, a reason in any script and no time at all included.
    @Test
    void readsBackWhatItWrote() {
        final Map<String, ViewFiles.Input> inputs = new LinkedHashMap<>();
        inputs.put("b", new ViewFiles.Input(7L, 9L,
                new TimeSpans(new long[] {-5L, 10L}, new long[] {0L, Long.MAX_VALUE}),
                TimeSpans.of(Long.MIN_VALUE, -9L), List.of(new ViewFiles.Change(8L, false, TimeSpans.of(1L, 2L)),
                new ViewFiles.Change(9L, true, TimeSpans.of(1L, 1L)))));
        inputs.put("other", new ViewFiles.Input(0L, 0L, TimeSpans.NONE, TimeSpans.NONE, List.of()));
        final ViewFiles.Stored full = new ViewFiles.Stored(TimeSpans.ALL, inputs, 11L, 12L, "not-planned",
                "no column=\u00e9:v\n");
        final ViewFiles.Stored least = new ViewFiles.Stored(TimeSpans.NONE, Map.of(), 0L, 0L, null, null);

        assertThat(ViewFiles.decode(ViewFiles.encode(full), SOURCE)).isEqualTo(full);
        assertThat(ViewFiles.decode(ViewFiles.encode(least), SOURCE)).isEqualTo(least);
    }

    /// A folder without the file has none, and a write replaces the one there is.
    @Test
    void readsNoneAndReplacesOne(@TempDir final Path dir) throws IOException {
        assertThat(ViewFiles.read(dir)).isNull();

        ViewFiles.write(dir, "one");
        ViewFiles.write(dir, "two");

        assertThat(ViewFiles.read(dir)).isEqualTo("two");
    }

    /// A format of a later release, a key not known, spans out of order, a change of a table not read, and a file cut
    /// short are refused, not skipped.
    @Test
    void refusesWhatItCannotRead() {
        for (final String text : List.of(
                "",
                "format=1\nend=\n",
                "own=1,2\nend=\n",
                "format=2\nown=\nend=\n",
                "format=1\nown=\nmore=1\nend=\n",
                "format=1\nown\nend=\n",
                "format=1\nown=1\nend=\n",
                "format=1\nown=x,2\nend=\n",
                "format=1\nown=2,1\nend=\n",
                "format=1\nown=5,6;1,2\nend=\n",
                "format=1\nown=1,2;3,4\nend=\n",
                "format=1\nown=\nrefreshed=1\nend=\n",
                "format=1\nown=\ninvalid=%\nend=\n",
                "format=1\nown=\ninvalid=not-planned\nend=\n",
                "format=1\nown=\ninvalid=not-planned:%\nend=\n",
                "format=1\nown=\ninput=b:1::\nend=\n",
                "format=1\nown=\nchange=b:1:gone:1,2\nend=\n",
                "format=1\nown=\ninput=b:1:1::\nchange=b:1:lost:1,2\nend=\n",
                "format=1\nown=\ninput=b:1:1::\n",
                "format=1\nown=\nend=\ninput=b:1:1::\n")) {
            assertThatThrownBy(() -> ViewFiles.decode(text, SOURCE)).as(text).isInstanceOf(CdbException.class);
        }
        assertThat(ViewFiles.decode("format=1\nown=\ninput=b:1:1::\nend=\n", SOURCE).inputs()).containsKey("b");
    }

    static Path stateFile(final Path root) throws IOException {
        try (final Stream<Path> files = Files.walk(root)) {
            return files.filter(file -> file.getFileName().toString().equals(ViewFiles.VIEW)).findFirst()
                    .orElseThrow();
        }
    }

    private static void commit(final Store store, final long ts) {
        try (final TableWriter b = store.writer(B.name(), WAIT_MILLIS)) {
            row(b, ts, 1L);
            b.commit();
        }
    }

    // a table with a row on each of two days, and its view with both stored
    private static void createView(final Cdb cdb) {
        cdb.run("CREATE TABLE b (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO b VALUES ('2026-11-01T01:00:00Z', 1), ('2026-11-02T01:00:00Z', 2)");
        cdb.run("CREATE MATERIALIZED VIEW mv REFRESH ON READ PARTITION BY DAY AS " + QUERY);
        cdb.run("REFRESH MATERIALIZED VIEW mv");
    }

    private static Store refreshed(final Path root) {
        final Store store = Store.open(root);
        store.create(B, false);
        store.create(MV, false);
        commit(store, DAY1);
        refresh(store);
        return store;
    }
}

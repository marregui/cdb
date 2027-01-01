package dev.marregui.cdb.internal.entry;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.request.StatementOptions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The engine as a server uses it: what a statement is asked with reaches it, and the answer says what it was.
class EngineTest {

    private static final StatementOptions PLAIN = StatementOptions.of(0L, 0, null, null);

    @TempDir
    private Path root;
    private Cdb cdb;
    private Engine engine;

    /// A store with one table of three rows.
    @BeforeEach
    void open() {
        cdb = Cdb.open(root);
        engine = Engine.of(cdb);
        cdb.run("CREATE TABLE t (ts TIMESTAMP, n LONG) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO t VALUES (1, 1), (2, 2), (3, 3)");
    }

    /// Closes the store.
    @AfterEach
    void close() {
        cdb.close();
    }

    /// Each answer carries the kind of the statement that ran, beside its rows or its count.
    @Test
    void anAnswerSaysWhatRan() {
        final Answer created = engine.run("CREATE TABLE u (ts TIMESTAMP) TIMESTAMP(ts) PARTITION BY DAY", PLAIN);
        final Answer changed = engine.run("UPDATE t SET n = 9 WHERE n = 1", PLAIN);
        final Answer read = engine.run("SELECT n FROM t", PLAIN);

        assertThat(created.kind()).isEqualTo(StatementKind.CREATE_TABLE);
        assertThat(changed.kind()).isEqualTo(StatementKind.CHANGE);
        assertThat(changed.result().updateCount()).isEqualTo(1L);
        assertThat(read.kind()).isEqualTo(StatementKind.READ);
        assertThat(read.result().rowCount()).isEqualTo(3);
        assertThatThrownBy(() -> engine.run("CREATE TABLE", PLAIN)).isInstanceOf(CdbException.class);
    }

    /// The offset and the row limit bound a run and a stream alike, and a cancelled statement ends.
    @Test
    void theOptionsReachTheStatement() {
        final StatementOptions second = StatementOptions.of(1L, 1, null, 0L);
        final List<Long> streamed = new ArrayList<>();

        assertThat(engine.run("SELECT n FROM t", second).result().getLong(0, 0)).isEqualTo(2L);
        engine.<RuntimeException>stream("SELECT n FROM t", second, page -> {
            assertThat(page.columnName(0)).isEqualTo("n");
            assertThat(page.type(0)).isEqualTo(CdbType.LONG);
            final byte[] value = new byte[Long.BYTES];
            for (int row = 0; row < page.rowCount(); row++) {
                page.column(0).copyTo(value, 0, row, 1);
                streamed.add((long) value[0]);
            }
        });

        assertThat(streamed).containsExactly(2L);
        final CdbCancel cancel = new CdbCancel();
        cancel.cancel();
        final StatementOptions cancelled = StatementOptions.of(0L, 0, cancel, null);
        assertThatThrownBy(() -> engine.run("SELECT n FROM t", cancelled)).isInstanceOfSatisfying(CdbException.class,
                e -> assertThat(e.isCancellation()).isTrue());
        assertThatThrownBy(() -> StatementOptions.of(0L, 0, null, -1L)).isInstanceOf(CdbException.class);
    }

    /// A query without rows streams one page that names its columns; a change is refused and changes nothing.
    @Test
    void aStreamIsOfAQuery() {
        final List<RowPage> pages = new ArrayList<>();

        engine.<RuntimeException>stream("SELECT n FROM t WHERE n > 5", PLAIN, pages::add);

        assertThat(pages).hasSize(1);
        assertThat(pages.getFirst().rowCount()).isZero();
        assertThat(pages.getFirst().columnCount()).isEqualTo(1);
        assertThatThrownBy(() -> engine.<RuntimeException>stream("UPDATE t SET n = 0", PLAIN, pages::add))
                .isInstanceOf(CdbException.class);
        assertThat(cdb.run("SELECT sum(n) FROM t").getLong(0, 0)).isEqualTo(6L);
    }

    /// A table is found by its name in any case.
    @Test
    void tablesAreFoundInAnyCase() {
        assertThat(engine.exists("T")).isTrue();
        assertThat(engine.exists("missing")).isFalse();
    }
}

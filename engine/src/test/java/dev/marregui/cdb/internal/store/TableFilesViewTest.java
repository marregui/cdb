package dev.marregui.cdb.internal.store;

import java.util.List;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.schema.RefreshPolicy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.ViewDef;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.store.schema.ViewMapping;

import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.B;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.MV;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A materialised view's definition on disk: a format of its own that earlier releases refuse, while every table
/// without a view is written as before.
class TableFilesViewTest {

    private static final String SOURCE = "test";
    private static final int VIEW_FORMAT = 10;
    private static final int NULL_BOOLEAN_FORMAT = 11;

    /// A table without a view keeps the format it had, so an earlier release still opens it.
    @Test
    void aTableWithoutAViewKeepsItsFormat() {
        assertThat(TableFiles.format(B)).isEqualTo(TableFiles.FORMAT);
        assertThat(TableFiles.encodeMeta(MV.withView(null))).startsWith("format=" + TableFiles.FORMAT + "\n")
                .doesNotContain("view");
    }

    /// Query, refresh and inputs read back, with each kind of refresh, an input without a bucket and a name with the
    /// separator in it.
    @Test
    void readsBackAView() {
        for (final RefreshPolicy.Kind kind : RefreshPolicy.Kind.values()) {
            final TableDef view = B.withView(new ViewDef("SELECT ts,\n sum(v) \u00e9 FROM x = 'a:b'",
                    new RefreshPolicy(kind, 60_000_000L), List.of(
                    new ViewInput("b", ViewMapping.EXACT, 15L, "m", 0L, 0L),
                    new ViewInput("a,b", ViewMapping.BOUNDED, 1L, null, 5L, 7L)))).withTtlMicrosOrMonths(-3L);
            final String text = TableFiles.encodeMeta(view);

            assertThat(TableFiles.format(view)).isEqualTo(VIEW_FORMAT);
            assertThat(text).startsWith("format=" + VIEW_FORMAT + "\n");
            assertThat(TableFiles.decodeMeta(text, SOURCE)).isEqualTo(view);
        }
    }

    /// A view whose query computes a BOOLEAN that can be NULL has a line and a format of its own, and reads back.
    @Test
    void readsBackAViewOfNullBooleans() {
        final ViewDef plain = MV.view();
        final TableDef view = MV.withView(new ViewDef(plain.query(), plain.refresh(), plain.inputs(), true));
        final String text = TableFiles.encodeMeta(view);

        assertThat(text).startsWith("format=" + NULL_BOOLEAN_FORMAT + "\n").contains("\nnullBooleans=true\n");
        assertThat(TableFiles.decodeMeta(text, SOURCE)).isEqualTo(view).isNotEqualTo(MV);
        for (final String broken : List.of(
                text.replace("format=" + NULL_BOOLEAN_FORMAT, "format=" + VIEW_FORMAT),
                text.replace("nullBooleans=true", "nullBooleans=false"),
                without(without(without(text, "view="), "refresh="), "viewInput="))) {
            assertThatThrownBy(() -> TableFiles.decodeMeta(broken, SOURCE)).as(broken)
                    .isInstanceOf(CdbException.class);
        }
    }

    /// A view's line in an earlier format, a part of a definition without the others, and a part that is not one are
    /// refused.
    @Test
    void refusesWhatIsNoView() {
        final String text = TableFiles.encodeMeta(MV);
        for (final String broken : List.of(
                text.replace("format=" + VIEW_FORMAT, "format=" + (VIEW_FORMAT - 1)),
                text.replace("format=" + VIEW_FORMAT, "format=" + (NULL_BOOLEAN_FORMAT + 1)),
                without(text, "view="),
                without(text, "refresh="),
                without(text, "viewInput="),
                text.replace("refresh=ON_READ:0", "refresh=ON_READ"),
                text.replace("refresh=ON_READ", "refresh=NEVER"),
                text.replace("viewInput=EXACT,", "viewInput=GUESSED,"),
                text.replace("viewInput=EXACT,1,d,0,0,b", "viewInput=EXACT,1,d,0,0"),
                text.replace("viewInput=EXACT,1,d,0,0,b", "viewInput=EXACT,1,d,0,0,"))) {
            assertThat(broken).isNotEqualTo(text);
            assertThatThrownBy(() -> TableFiles.decodeMeta(broken, SOURCE)).as(broken)
                    .isInstanceOf(CdbException.class);
        }
    }

    private static String without(final String text, final String key) {
        final int from = text.indexOf("\n" + key) + 1;
        return text.substring(0, from) + text.substring(text.indexOf('\n', from) + 1);
    }
}

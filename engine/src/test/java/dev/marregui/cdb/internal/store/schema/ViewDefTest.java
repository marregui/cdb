package dev.marregui.cdb.internal.store.schema;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.TableFiles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The definition of a materialised view: a value of its query's text, its refresh and the tables it reads, which
/// nobody changes once it is made, and which a table's definition file gives back as it was.
class ViewDefTest {

    static final RefreshPolicy ON_READ = new RefreshPolicy(RefreshPolicy.Kind.ON_READ, 0L);
    static final ViewInput TRADES = new ViewInput("trades", ViewMapping.EXACT, 1L, "h", 0L, 0L);
    private static final String QUERY = "SELECT ts, sum(qty) AS total FROM trades SAMPLE BY 1h";
    private static final ViewInput QUOTES = new ViewInput("quotes", ViewMapping.BOUNDED, 1L, "h", 0L, 10L);
    private static final String SOURCE = "test";

    /// A view of no table is refused as it is made, and from the file: no change would ever reach it.
    @Test
    void aViewOfNoTableIsRefused() {
        assertThatThrownBy(() -> new ViewDef(QUERY, ON_READ, List.of())).isInstanceOf(IllegalArgumentException.class);

        final String text = text(new ViewDef(QUERY, ON_READ, List.of(TRADES)));
        final String without = text.replaceAll("viewInput=.*\n", "");
        assertThat(without).isNotEqualTo(text);
        assertThatThrownBy(() -> read(without)).isInstanceOf(CdbException.class);
    }

    /// Two are equal when text, refresh and inputs are, the inputs in order. A query that only reads the same is
    /// another one: the text is what is planned again.
    @Test
    void equalsOneOfTheSameParts() {
        final ViewDef view = new ViewDef(QUERY, ON_READ, List.of(TRADES, QUOTES));

        assertThat(new ViewDef(QUERY, ON_READ, new ArrayList<>(List.of(TRADES, QUOTES)))).isEqualTo(view)
                .hasSameHashCodeAs(view);
        assertThat(new ViewDef(QUERY + ' ', ON_READ, view.inputs())).isNotEqualTo(view);
        assertThat(new ViewDef(QUERY, new RefreshPolicy(RefreshPolicy.Kind.ON_COMMIT, 0L), view.inputs()))
                .isNotEqualTo(view);
        assertThat(new ViewDef(QUERY, ON_READ, List.of(QUOTES, TRADES))).isNotEqualTo(view);
    }

    /// The inputs are those there were when the view was defined: a later change of the list given is not seen, and
    /// the list handed out takes none.
    @Test
    void keepsItsOwnInputs() {
        final List<ViewInput> given = new ArrayList<>(List.of(TRADES));
        final ViewDef view = new ViewDef(QUERY, ON_READ, given);
        given.add(QUOTES);

        assertThat(view.inputs()).containsExactly(TRADES);
        assertThatThrownBy(() -> view.inputs().add(QUOTES)).isInstanceOf(UnsupportedOperationException.class);
    }

    /// One input or many come back in the order of the plan, the same table twice when two parts of the query read it.
    @Test
    void readsBackItsInputsInOrder() {
        final ViewInput again = new ViewInput("trades", ViewMapping.BOUNDED, 1L, "h", 5L, 0L);
        for (final List<ViewInput> inputs : List.of(List.of(TRADES), List.of(TRADES, QUOTES, again))) {
            assertThat(readBack(new ViewDef(QUERY, ON_READ, inputs)).inputs()).isEqualTo(inputs);
        }
    }

    /// The query's text comes back from the file character for character: its line ends, comments and quotes, and what
    /// looks like a line of the file.
    @ParameterizedTest
    @ValueSource(strings = {
            QUERY,
            "SELECT ts, -- the hour\r\n\tsum(qty) /* all */ AS \"to:tal\"\nFROM trades SAMPLE BY 1h",
            "SELECT 'a=b:c,d'\nrefresh=EVERY:1\nviewInput=FULL,0,-,0,0,x",
            "SELECT 'précio € \uD83D\uDCC8' FROM trades",
            " "
    })
    void readsBackItsQueryAsWritten(final String query) {
        assertThat(readBack(new ViewDef(query, ON_READ, List.of(TRADES))).query()).isEqualTo(query);
    }

    /// A query is kept in Base64, and a line that is none is refused.
    @Test
    void refusesAQueryThatIsNoBase64() {
        final String text = text(new ViewDef(QUERY, ON_READ, List.of(TRADES)));
        final String damaged = text.replace("view=", "view=*");

        assertThat(damaged).isNotEqualTo(text);
        assertThatThrownBy(() -> read(damaged)).isInstanceOf(CdbException.class);
    }

    /// A view without a query, a refresh or a list of inputs, or with an input that is none, is refused as it is made.
    @Test
    void refusesPartsThatAreMissing() {
        assertThatThrownBy(() -> new ViewDef(null, ON_READ, List.of(TRADES))).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ViewDef(QUERY, null, List.of(TRADES))).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ViewDef(QUERY, ON_READ, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ViewDef(QUERY, ON_READ, Collections.singletonList(null)))
                .isInstanceOf(NullPointerException.class);
    }

    // the view a definition file of that text holds
    static ViewDef read(final String text) {
        return TableFiles.decodeMeta(text, SOURCE).view();
    }

    static ViewDef readBack(final ViewDef view) {
        return read(text(view));
    }

    // the definition file of a table that is that view
    static String text(final ViewDef view) {
        return TableFiles.encodeMeta(new TableDef("v", List.of(new ColumnDef("ts", CdbType.TIMESTAMP)), 0,
                PartitionBy.DAY, List.of(), 0L).withView(view));
    }
}

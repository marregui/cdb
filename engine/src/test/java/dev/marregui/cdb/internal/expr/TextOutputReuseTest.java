package dev.marregui.cdb.internal.expr;

import java.util.List;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;

/// A function with a text result empties its output vector before each page, so the vector's bytes settle into one
/// array. Written over without that, the values of the page before count as live, and each page copies them into a
/// new array: half of what a loaded server allocated (jfrq-live, 2026-12-20).
class TextOutputReuseTest {

    /// After the first pages of one size, the output's byte array stays the same, and the values are the page's.
    @ParameterizedTest
    @ValueSource(strings = {"upper", "concat", "coalesce", "case", "replace", "substring", "split_part", "json_object",
            "json_array", "json_scalar", "json_member", "json_set", "json_remove", "json_project", "json_extract_json",
            "cast"})
    void theOutputKeepsItsArray(final String function) {
        final VectorFn fn = Functions.compile(call(function), 0L);
        final Page first = page("a");
        final Page second = page("b");
        fn.eval(first);
        fn.eval(second);
        final byte[] settled = fn.eval(first).utf8(0);
        for (int round = 0; round < 20; round++) {
            final Vector out = fn.eval(round % 2 == 0 ? second : first);
            assertThat(out.utf8(0)).as("round " + round).isSameAs(settled);
            assertThat(out.textAt(Page.CAPACITY - 1).toLowerCase()).contains(round % 2 == 0 ? "b1023" : "a1023");
        }
    }

    private static Bound.Call call(final String function) {
        final Bound text = new Bound.Column(0, CdbType.VARCHAR);
        final Bound document = new Bound.Column(1, CdbType.JSON);
        final Bound one = new Bound.Constant(1L, CdbType.LONG);
        final Bound name = constant("k");
        return switch (function) {
            case "upper", "concat" -> new Bound.Call(function, List.of(text), CdbType.VARCHAR);
            case "coalesce" -> new Bound.Call(function, List.of(text, name), CdbType.VARCHAR);
            case "case" -> new Bound.Call(function, List.of(new Bound.Constant(true, CdbType.BOOLEAN), text),
                    CdbType.VARCHAR);
            case "replace" -> new Bound.Call(function, List.of(text, name, name), CdbType.VARCHAR);
            case "substring" -> new Bound.Call(function, List.of(text, one, new Bound.Constant(9L, CdbType.LONG)),
                    CdbType.VARCHAR);
            case "split_part" -> new Bound.Call(function, List.of(text, name, one), CdbType.VARCHAR);
            case "json_object" -> new Bound.Call(function, List.of(name, text), CdbType.JSON);
            case "json_array", "json_scalar" -> new Bound.Call(function, List.of(text), CdbType.JSON);
            case "json_member" -> new Bound.Call(function, List.of(name, text), CdbType.VARCHAR);
            case "json_set" -> new Bound.Call(function, List.of(document, constant("$.z"), one), CdbType.JSON);
            case "json_remove" -> new Bound.Call(function, List.of(document, constant("$.z")), CdbType.JSON);
            case "json_project" -> new Bound.Call(function, List.of(document, constant("$.v"), constant("$.w")),
                    CdbType.JSON);
            case "json_extract_json" -> new Bound.Call(function, List.of(document, constant("$.v")), CdbType.JSON);
            case "cast" -> new Bound.Call(function, List.of(document), CdbType.VARCHAR);
            default -> throw new IllegalArgumentException(function);
        };
    }

    private static Bound constant(final String value) {
        return new Bound.Constant(value, CdbType.VARCHAR);
    }

    // a full page: a text and a document per row, each naming the page and the row
    private static Page page(final String prefix) {
        final Vector texts = Vector.of(CdbType.VARCHAR, Page.CAPACITY);
        final Vector documents = Vector.of(CdbType.JSON, Page.CAPACITY);
        for (int i = 0; i < Page.CAPACITY; i++) {
            texts.setText(i, prefix + i);
            documents.setText(i, "{\"v\":\"" + prefix + i + "\"}");
        }
        return new Page(new Vector[] {texts, documents}, Page.CAPACITY);
    }
}

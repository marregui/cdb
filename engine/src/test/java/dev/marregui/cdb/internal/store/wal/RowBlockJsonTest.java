package dev.marregui.cdb.internal.store.wal;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.json.Json;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A JSON column of a row block takes one checked JSON text or NULL, and nothing that was not checked.
class RowBlockJsonTest {

    private static final List<ColumnDef> COLUMNS = List.of(new ColumnDef("j", CdbType.JSON));

    /// NULL is a value like a JSON text is, and replaces one; a text that breaks is refused by its offset.
    @Test
    void nullIsAValue() {
        try (final RowBlock block = new RowBlock("t", COLUMNS, 2)) {
            final byte[] utf8 = "{\"a\":1}".getBytes(StandardCharsets.UTF_8);
            assertThat(block.setJson(0, 0, utf8, utf8.length)).isEqualTo(Json.VALID);
            assertThat(block.textAt(0, 0)).isEqualTo("{\"a\":1}");
            assertThat(block.setJson(0, 0, null, 0)).isEqualTo(Json.VALID);
            assertThat(block.textAt(0, 0)).isNull();
            final byte[] broken = "{]".getBytes(StandardCharsets.UTF_8);
            assertThat(block.setJson(0, 1, broken, broken.length)).isEqualTo(1);
        }
    }

    /// A vector's texts are not copied into the column unchecked.
    @Test
    void uncheckedTextIsRefused() {
        try (final RowBlock block = new RowBlock("t", COLUMNS, 1)) {
            final Vector texts = Vector.of(CdbType.VARCHAR, 1);
            texts.setText(0, "{]");
            assertThatThrownBy(() -> block.setColumn(0, 0, texts, 1)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("tag=t");
        }
    }
}

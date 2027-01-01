package dev.marregui.cdb.internal.store.schema;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.json.JsonPath;
import dev.marregui.cdb.internal.json.JsonSchema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A [ColumnDef] refuses options its type cannot have.
class ColumnDefTest {

    /// A schema belongs to a JSON column, and only a schema can be pending.
    @Test
    void aSchemaNeedsAJsonColumn() {
        final JsonSchema schema = JsonSchema.compile("{\"type\":\"object\"}");
        final ColumnDef json = new ColumnDef("j", CdbType.JSON);
        assertThat(json.withSchema(schema, true).pending()).isTrue();
        assertThatThrownBy(() -> json.withSchema(null, true)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("column=j");
        assertThatThrownBy(() -> new ColumnDef("t", CdbType.VARCHAR).withSchema(schema, false))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("type=VARCHAR");
    }

    /// A generated column has no schema of its own: its value is part of a document already checked.
    @Test
    void aGeneratedColumnHasNoSchema() {
        final ColumnDef generated = new ColumnDef("g", CdbType.JSON)
                .withGenerated(new Generated("doc", JsonPath.parse("$.v"), false));
        assertThatThrownBy(() -> generated.withSchema(JsonSchema.compile("{\"type\":\"object\"}"), false))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("generated column [column=g]");
    }

    /// Only a BOOLEAN column can read NULL as false.
    @Test
    void onlyABooleanReadsNullAsFalse() {
        assertThat(new ColumnDef("b", CdbType.BOOLEAN).asNullAsFalse().nullAsFalse()).isTrue();
        final ColumnDef number = new ColumnDef("n", CdbType.LONG);
        assertThatThrownBy(number::asNullAsFalse).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("type=LONG");
    }
}

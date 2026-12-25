package dev.marregui.cdb.internal.plan;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.schema.Compare;
import dev.marregui.cdb.internal.vector.Field;

import static org.assertj.core.api.Assertions.assertThat;

/// The text of a plan's nodes, for the nodes built by hand here.
class PlanTextTest {

    /// A term on a UUID column of a file shows the whole value, that of the smallest high half too.
    @Test
    void aFileScansUuidTermIsTheValue() {
        final List<Field> fields = List.of(new Field("n", CdbType.LONG), new Field("id", CdbType.UUID));
        for (final String id : List.of("11111111-2222-3333-4444-555555555555",
                "80000000-0000-0000-0000-000000000001")) {
            final UUID value = UUID.fromString(id);
            final Plan.ScanTerm term = new Plan.ScanTerm(1, Compare.EQ, value.getMostSignificantBits(), Double.NaN,
                    null, value.getLeastSignificantBits());
            assertThat(PlanText.of(new Plan.FileScan("read_parquet", List.of(), -1, List.of(term), fields)))
                    .contains("terms [$1 = '" + id + "']");
        }
    }
}

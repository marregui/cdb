package dev.marregui.cdb.internal.catalog;

import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.Executor;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Page;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Every table function and listing is whole: a name that binds also opens, and its rows have the columns it bound.
class CatalogDefinitionsTest {

    private static final String TABLE = "t";

    @TempDir
    private Path root;

    /// Each name the catalog knows gives its fields, a cursor with the same fields, and pages with a column of the
    /// field's type for each of them, over a store with one table
    /// and one view that was refreshed.
    @Test
    void eachNameOpensWithTheFieldsItBinds() {
        try (final Store store = Store.open(root)) {
            createTable(store);
            for (final String function : Catalog.names()) {
                final List<String> args = args(function);
                final Plan.Source source = new Plan.Source(function, args, Catalog.fields(function, args));
                try (final Cursor cursor = Catalog.open(source, store)) {
                    assertThat(cursor.fields()).as(function).isEqualTo(source.fields());
                    final Page page = cursor.next();
                    if (function.startsWith("materialized_view")) {
                        assertThat(page).as(function).isNotNull();
                    }
                    if (page != null) {
                        final List<CdbType> types = new ArrayList<>();
                        for (int i = 0; i < page.columns.length; i++) {
                            types.add(page.columns[i].type);
                        }
                        assertThat(types).as(function)
                                .isEqualTo(source.fields().stream().map(field -> field.type()).toList());
                    }
                }
            }
        }
    }

    /// A function is described before its arguments have values: its fields are given for an argument that does not
    /// convert, and for too many of them it is refused.
    @Test
    void aFunctionIsDescribedWithoutConvertingItsArguments() {
        assertThat(Catalog.describeFields("long_sequence", List.of("no number")))
                .isEqualTo(Catalog.fields("long_sequence", List.of("3"))).isNotEmpty();
        assertThatThrownBy(() -> Catalog.describeFields("long_sequence", List.of("1", "2")))
                .isInstanceOf(CdbException.class);
    }

    /// The names are these: one that is missing would be refused as an unknown function.
    @Test
    void theNamesAreKnown() {
        assertThat(Catalog.names()).containsExactlyInAnyOrder("information_schema.columns", "long_sequence",
                "materialized_view_inputs", "materialized_view_stats", "materialized_views", "one_row",
                "show_columns", "show_create_table", "show_tables", "show_wal", "storage", "table_columns",
                "table_partitions", "tables", "wal_apply_stats", "wal_tables");
    }

    private static List<String> args(final String function) {
        return switch (function) {
            case "show_columns", "show_create_table", "table_columns", "table_partitions" -> List.of(TABLE);
            case "long_sequence" -> List.of("3");
            default -> List.of();
        };
    }

    private static void createTable(final Store store) {
        store.create(new TableDef(TABLE, List.of(new ColumnDef("ts", CdbType.TIMESTAMP)), 0, PartitionBy.DAY,
                List.of(), 0), false);
        try (final TableWriter writer = store.writer(TABLE, 1_000)) {
            writer.newRow(0L);
            writer.endRow();
            writer.commit();
        }
        for (final String sql : List.of("CREATE MATERIALIZED VIEW hourly PARTITION BY DAY AS SELECT"
                + " timestamp_floor('1h', ts) AS hour, count() AS n FROM " + TABLE + " GROUP BY hour",
                "REFRESH MATERIALIZED VIEW hourly")) {
            final long nowMicros = ChronoUnit.MICROS.between(Instant.EPOCH, Instant.now());
            Executor.execute((Plan.Change) Planner.plan(Parser.parse(sql), store::def, nowMicros), store, nowMicros);
        }
    }
}

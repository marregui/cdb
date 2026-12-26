package dev.marregui.cdb.internal.planner;

import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.expr.Signatures;
import dev.marregui.cdb.internal.json.JsonPath;
import dev.marregui.cdb.internal.sql.Ast;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.Generated;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * Reads the expression of {@code GENERATED ALWAYS AS (…) STORED}: one lookup with constant steps in a JSON column of
 * the table, written with {@code ->}, {@code ->>}, {@code json_extract} or {@code json_extract_json}, alone or in a
 * {@code CAST} to the column's own type. Lookups one inside the other are one lookup of all their steps.
 */
final class GeneratedColumn {

    private static final String ALLOWED = "one lookup with constant steps in a JSON column of the table: ->, ->>, "
            + "json_extract or json_extract_json, alone or in a CAST to the column's type";

    private GeneratedColumn() {
    }

    /** {@code column} as {@code expr} generates it from one of {@code columns}; a refusal carries {@code pos}. */
    static ColumnDef bind(
            final ColumnDef column,
            final Ast.Expr expr,
            final List<ColumnDef> columns,
            final int pos
    ) {
        if (!Vector.isKeyType(column.type())) {
            throw new CdbException("cannot generate " + (column.type().isArray() ? "an array" : "a BINARY")
                    + " column [column=" + column.name() + ", type=" + column.type() + ']', pos);
        }
        Ast.Expr lookup = expr;
        if (expr instanceof Ast.Cast(final Ast.Expr operand, final String type, final int _)) {
            final CdbType to = Ddl.type(type, pos);
            if (to != column.type()) {
                throw new CdbException("cannot generate column by a cast to another type [column=" + column.name()
                        + ", type=" + column.type() + ", cast=" + to + ']', pos);
            }
            lookup = operand;
        }
        final Generated named = lookup(column, lookup, pos);
        final ColumnDef source = columns.stream().filter(c -> c.name().equalsIgnoreCase(named.source())).findFirst()
                .orElseThrow(() -> new CdbException("cannot find source of generated column [column=" + column.name()
                        + ", source=" + named.source() + ']', pos));
        if (source.type() != CdbType.JSON) {
            throw new CdbException("cannot generate column from a column other than JSON [column=" + column.name()
                    + ", source=" + source.name() + ", type=" + source.type() + ']', pos);
        }
        if (source.generated() != null) {
            throw new CdbException("cannot generate column from a generated column [column=" + column.name()
                    + ", source=" + source.name() + ']', pos);
        }
        if (named.path().namesNothing()) {
            throw new CdbException("cannot generate column by an index that names no element [column=" + column.name()
                    + ']', pos);
        }
        final CdbType from = named.asText() ? CdbType.VARCHAR : CdbType.JSON;
        if (!Signatures.castable(from, column.type())) {
            throw new CdbException("cannot cast between types [type=" + from + ", target=" + column.type() + ']', pos);
        }
        return column.withGenerated(new Generated(source.name(), named.path(), named.asText()));
    }

    // the lookup as written: its source a name not yet looked up
    private static Generated lookup(final ColumnDef column, final Ast.Expr expr, final int pos) {
        final Ast.Expr operand;
        final JsonPath path;
        final boolean asText;
        switch (expr) {
            case Ast.Binary(final String op, final Ast.Expr left, Ast.Literal(final Object step, final int _),
                            final int _) when op.equals("->") || op.equals("->>") -> {
                operand = left;
                path = switch (step) {
                    case final String name -> JsonPath.member(name);
                    case final Long index -> JsonPath.element(index);
                    case null, default -> throw refused(column, pos);
                };
                asText = op.equals("->>");
            }
            case final Ast.Call call when call.args().size() == 2 && !call.distinct() && !call.star()
                    && call.over() == null && isExtract(call.name())
                    && call.args().getLast() instanceof Ast.Literal(final String text, final int _) -> {
                operand = call.args().getFirst();
                path = JsonPath.parse(text);
                asText = call.name().equalsIgnoreCase("json_extract");
            }
            default -> throw refused(column, pos);
        }
        if (operand instanceof Ast.Ident(final List<String> parts, final int _) && parts.size() == 1) {
            return new Generated(parts.getFirst(), path, asText);
        }
        final Generated inner = lookup(column, operand, pos);
        if (inner.asText()) {
            // the text of a string is not the string: a step into it would read JSON written inside it
            throw refused(column, pos);
        }
        return new Generated(inner.source(), inner.path().then(path), asText);
    }

    private static boolean isExtract(final String function) {
        return function.equalsIgnoreCase("json_extract") || function.equalsIgnoreCase("json_extract_json");
    }

    private static CdbException refused(final ColumnDef column, final int pos) {
        return new CdbException("cannot generate column by this expression [column=" + column.name() + ", allowed="
                + ALLOWED + ']', pos);
    }
}

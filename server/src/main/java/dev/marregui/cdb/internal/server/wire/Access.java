package dev.marregui.cdb.internal.server.wire;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.sql.Ast;
import dev.marregui.cdb.internal.sql.Parser;

/** What the read-only secret may run, the same rule for both listeners. */
public final class Access {

    private Access() {
    }

    /**
     * Whether {@code sql} only reads: a query, a {@code SHOW} or an {@code EXPLAIN} (of any statement, which plans it
     * without running it). Text that does not parse counts as reading: the engine then refuses it with its parse error,
     * and runs nothing.
     */
    public static boolean readOnly(final String sql) {
        final Ast.Statement statement;
        try {
            statement = Parser.parse(sql);
        } catch (final CdbException _) {
            return true;
        }
        return switch (statement) {
            case Ast.Query _, Ast.Show _, Ast.Explain _ -> true;
            case Ast.CreateTable _, Ast.Update _, Ast.Insert _, Ast.AlterTable _, Ast.SetCompression _,
                    Ast.DropTable _, Ast.Truncate _,
                    Ast.DropPartition _, Ast.Delete _, Ast.DropColumn _, Ast.RenameColumn _, Ast.SetJsonSchema _,
                    Ast.Backup _, Ast.CreateView _, Ast.DropView _, Ast.AlterView _, Ast.RefreshView _ -> false;
        };
    }
}

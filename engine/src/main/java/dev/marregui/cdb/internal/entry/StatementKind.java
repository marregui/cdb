package dev.marregui.cdb.internal.entry;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.sql.Ast;
import dev.marregui.cdb.internal.sql.Parser;

/** What a server has to know about a statement to decide who may run it, for how long, and how to answer it. */
public enum StatementKind {

    /** Only reads: a query, a SHOW, or an EXPLAIN of any statement, which is planned and not run. */
    READ,
    CREATE_TABLE,
    BACKUP,
    /** Any other change to the store. */
    CHANGE,
    /** Text that is no statement: running it answers the parse error and changes nothing. */
    INVALID;

    /** The kind of {@code sql}, which is parsed for it. */
    public static StatementKind of(final String sql) {
        final Ast.Statement statement;
        try {
            statement = Parser.parse(sql);
        } catch (final CdbException _) {
            return INVALID;
        }
        return of(statement);
    }

    public static StatementKind of(final Ast.Statement statement) {
        return switch (statement) {
            case Ast.Query _, Ast.Show _, Ast.Explain _ -> READ;
            case Ast.CreateTable _ -> CREATE_TABLE;
            case Ast.Backup _ -> BACKUP;
            case Ast.Update _, Ast.Insert _, Ast.AlterTable _, Ast.SetCompression _, Ast.DropTable _, Ast.Truncate _,
                    Ast.DropPartition _, Ast.Delete _, Ast.DropColumn _, Ast.RenameColumn _, Ast.SetJsonSchema _,
                    Ast.CreateView _, Ast.DropView _, Ast.AlterView _, Ast.RefreshView _ -> CHANGE;
        };
    }

    /**
     * Whether {@code sql} starts as a statement that creates a materialised view, or explains one that does, known by
     * its first words: the text need not parse, as one whose parameters have no values yet does not.
     */
    public static boolean createsView(final String sql) {
        return Parser.createsView(sql);
    }
}

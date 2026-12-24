package dev.marregui.cdb.internal.exec;

import java.util.List;

/// Test helper: one query written for both engines, and how much of its answer the query fixes: `columns` are the
/// output columns in order, `order` says which rows and which order both engines must answer, `keys` the columns a
/// partial order sorts by. `reversed` marks a reference query that answers its rows last to first. `unlimited` is the
/// reference query without its `LIMIT` where `order` is `KEYS`, else null.
record SqlStatement(
        Kind kind, String cdb, String ref, List<SqlExpr> columns, Order order, List<Integer> keys, boolean reversed,
        String unlimited) {

    /// The operator the statement is generated for.
    enum Kind {
        SCAN, INNER_JOIN, LEFT_JOIN, ASOF_JOIN, GROUP_BY, DISTINCT, SET_OP, WINDOW, JSON, IN_SUBQUERY
    }

    /// How much of the answer the statement fixes.
    enum Order {
        /// the rows, in any order
        ROWS,
        /// the rows in this order
        LIST,
        /// the rows, and the order of the key columns
        ROWS_AND_KEYS,
        /// the key columns in this order, each row one of the answer without the LIMIT: which of the rows that tie the
        /// LIMIT keeps is open
        KEYS
    }
}

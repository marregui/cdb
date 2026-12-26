package dev.marregui.cdb.internal.planner;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.internal.sql.Ast;
import dev.marregui.cdb.internal.sql.Parser;

import static org.assertj.core.api.Assertions.assertThat;

/// The canonical text by which the planner tells one expression from another: two texts are equal only when the
/// expressions are the same, whatever their columns are called, and the names shown to a user are not made from it.
class NamesTest {

    /// Expressions that read different columns, or read the same ones in another way, differ in their canonical text:
    /// a quoted name with a dot, an operator, a call or a quote in it, a qualified star, tests nested one way or the
    /// other, and a CASE beside a call of its shape.
    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '`', value = {
            "\"d\".\"x\" ; \"d.x\"",
            "x * 2 ; \"x * 2\"",
            "sum(x) ; \"sum(x)\"",
            "sum(d.x) ; sum(\"d.x\")",
            "f(a, b) ; f(\"a, b\")",
            "\"a\"\"b\" ; \"a\"\"\"\"b\"",
            "\"a\"\".\"\"b\" ; \"a\".\"b\"",
            "true ; \"true\"",
            "1 ; \"1\"",
            "1 ; 1.0",
            "1 ; '1'",
            "'x' ; x",
            "a[1] ; a[1:]",
            "a[1:2] ; a[1:]",
            "sum(distinct x) ; sum(x)",
            "row_number() over (partition by \"a, b\") ; row_number() over (partition by a, b)",
            "row_number() over (order by a) ; row_number() over (order by \"a desc\")",
            "(a = b) is null ; a = (b is null)",
            "(a = b) between c and d ; a = (b between c and d)",
            "(a = b) in (c) ; a = (b in (c))",
            "(a = b) like c ; a = (b like c)",
            "a like (b like c) ; (a like b) like c",
            "(a is null)::varchar ; a = (null::varchar)",
            "case a when b then c end ; switch(a, b, c)",
            "case a when b then c else d end ; case a when b then c when d then null end",
            "x::long ; x::double",
            "'2'::long ; 2",
            "a - (b - c) ; a - b - c",
    })
    void differentExpressionsDiffer(final String one, final String other) {
        assertThat(canonical(one)).isNotEqualTo(canonical(other));
    }

    /// The same expression has one canonical text: spaces, needless parentheses, the case of a name and the quotes
    /// around it make no difference.
    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '`', value = {
            "x*2 ; ( X * 2 )",
            "d.x ; \"D\".\"X\"",
            "sum(x) ; SUM(\"X\")",
            "a || b || c ; a || (b || c)",
            "case A when b then c end ; case a when B then C end",
            "(a = b) is null ; (A = B) IS NULL",
    })
    void theSameExpressionIsEqual(final String one, final String other) {
        assertThat(canonical(one)).isEqualTo(canonical(other));
    }

    /// The name a user sees keeps its form: no quotes, the case as written, no parentheses the canonical text adds.
    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '`', value = {
            "\"D\".\"X\" + 1 ; D.X + 1",
            "sum(\"a b\") ; sum(a b)",
            "(a is null) = b ; a = NULL = b",
            "case a when b then c else d end ; switch(a, b, c, d)",
    })
    void shownNamesAreUnquoted(final String expression, final String name) {
        assertThat(Names.text(parsed(expression), false)).isEqualTo(name);
    }

    private static String canonical(final String expression) {
        return Names.text(parsed(expression), true);
    }

    private static Ast.Expr parsed(final String expression) {
        final Ast.Query query = (Ast.Query) Parser.parse("select " + expression + " from t");
        return ((Ast.Select) query.body()).items().getFirst().expr();
    }
}

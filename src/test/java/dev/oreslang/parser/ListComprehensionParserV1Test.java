package dev.oreslang.parser;

/** No parser entry point may admit projection-first list syntax. */
public final class ListComprehensionParserV1Test {
    private static void check(String expression, String diagnostic) {
        String source = "pub fnc main(): int { val List<int> r = " + expression + "; return 42; }";
        for (boolean strict : new boolean[]{true, false}) {
            try {
                if (strict) Parser.parseStrictAtto(source);
                else Parser.parse(source);
                if (diagnostic != null) throw new AssertionError("unexpected admission of " + expression);
            } catch (IllegalArgumentException e) {
                if (diagnostic == null || !e.getMessage().contains(diagnostic))
                    throw new AssertionError(expression, e);
            }
        }
    }

    public static void main(String[] args) {
        String pending = "E_STD_COMP_LOWERING";
        String body = "for x in numbers, when x > 3, -> x * x";
        var baseline = new Parser(new Lexer("std.comp(" + body + ")").scan()).parseStdComp();
        if (baseline.clauses().size() != 2 || !(baseline.clauses().getFirst() instanceof Parser.CompFor)
                || !(baseline.clauses().getLast() instanceof Parser.CompWhen)
                || !(baseline.projection() instanceof dev.oreslang.ast.Ast.BinaryExpr))
            throw new AssertionError(baseline);
        for (String name : new String[]{"std.comp", "std.comprehension"}) {
            for (String expr : new String[]{name + "(" + body + ")", name + "!\n " + body}) {
                check(expr, pending);
                var syntax = new Parser(new Lexer(expr + ";").scan()).parseStdComp();
                if (!baseline.equals(syntax)) throw new AssertionError(expr);
            }
            check(name + "(1, -> 2)", null);
            check(name + "(for x in f(1, 2), when ok(x, 2), for y in [x, 3], -> y)", pending);
            check(name + "(for x in xs, -> if x > 3 then x else 0 fi)", pending);
            check(name + "(for x of xs, -> x)", "expected 'in'");
            check(name + "(for x in xs when x > 3, -> x)", "expected ','");
            check(name + "(for x in xs, => x)", "expected 'for'");
            check(name + "(for x in xs, -> x, -> y)", "expected ')'");
            check(name + "! for x in xs, -> x, 2", "expected ';'");
        }
        check("other.comp(1, -> 2)", null);
        check("comp(1, 2)", null);
        check("[]", null);
        check("[1, 2]", null);
        check("[if 1 eq 1 then 5 else 2 fi]", null);
        check("[numbers[0], numbers[1]]", null);
        check("[1, 2][0]", null);
        String rejected = "E_LIST_PROJECTION_FIRST";
        check("[x for x in xs]", rejected);
        check("[x * x\n for x in numbers\n if x > 3]", rejected);
        check("[y for x in xs if x eq 2 for y in [x, x + 1] if y > 2]", rejected);
        check("[[x for x in xs]]", rejected);
        check("[0, x for x in xs]", "E_LIST_COMPREHENSION_MIXED");
        check("arr[x for x in xs]", "expected ']' after arr literal");
        Parser.parseStrictAtto("pub fnc main(): int { for x in [1, 2] do return x; done return 42; }");
    }
}

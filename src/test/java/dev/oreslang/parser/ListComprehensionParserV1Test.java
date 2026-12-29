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

package dev.oreslang.parser;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static dev.oreslang.parser.Token.Type.*;

/**
 * Opt-in build-time lowering for the two identical single-word cells witness.
 * No runtime dispatch, reflection or fallback. The generated JVM descriptors
 * promise primitive components only, never native register placement.
 */
public final class ByvalPairSource {
    private final List<Token> tokens;
    private int position;
    private final Set<String> completed = new HashSet<>();
    private String root, left, right, leaf;

    private ByvalPairSource(String source) {
        if (source.length() > 16384 || source.indexOf('\0') >= 0)
            throw new IllegalArgumentException("E_BYVAL_INPUT");
        tokens = new Lexer(source).scan();
        if (tokens.size() > 2049) throw new IllegalArgumentException("E_BYVAL_BUDGET");
    }

    public static String compile(String source) {
        return new ByvalPairSource(source).module();
    }

    private Token token() { return tokens.get(position); }
    private IllegalArgumentException error(String reason) {
        return new IllegalArgumentException("E_BYVAL_" + reason + " at line " + token().line());
    }

    private boolean take(Token.Type kind) {
        if (token().type() != kind) return false;
        position++;
        return true;
    }

    private void need(Token.Type kind) {
        if (!take(kind)) throw error("EXPECTED_" + kind);
    }

    private boolean word(String text) {
        return token().type() == IDENT && token().lexeme().equals(text);
    }

    private void requireWord(String text) {
        if (!word(text)) throw error("EXPECTED_" + text);
        position++;
    }

    private String name() {
        String value = token().lexeme();
        if (token().type() != IDENT || !value.matches("[a-zA-Z_][a-zA-Z_0-9]{0,63}")
                || value.equals("u64") || value.equals("main"))
            throw error("NAME");
        position++;
        return value;
    }

    private String header() {
        need(DEFINE);
        need(STRUCT);
        String type = name();
        need(AS);
        return type;
    }

    private String module() {
        String cell = header();
        requireWord("u64");
        leaf = name();
        need(SEMICOLON);
        need(END);
        root = header();
        if (root.equals(cell) || root.equals("borrow") || root.equals("byval"))
            throw error("LAYOUT");
        requireWord(cell);
        left = name();
        need(SEMICOLON);
        requireWord(cell);
        right = name();
        if (left.equals(right)) throw error("LAYOUT");
        need(SEMICOLON);
        need(END);

        StringBuilder out = new StringBuilder("""
                public final class AttoPair {
                    private static long checkedAdd(long a, long b) {
                        long sum = a + b;
                        if (Long.compareUnsigned(sum, a) < 0)
                            throw new ArithmeticException("u64 overflow");
                        return sum;
                    }
                """);
        do {
            need(FNC);
            String fn = name();
            if (completed.contains(fn) || completed.size() >= 32) throw error("SYMBOL");
            need(LPAREN);
            if (word("byval")) position++;
            borrow();
            requireWord(root);
            String parameter = name();
            need(RPAREN);
            if (!take(COLON)) need(ARROW);
            requireWord("u64");
            need(LBRACE);
            need(RETURN);
            String expression = operand(parameter);
            if (take(PLUS)) expression = "checkedAdd(" + expression + "," + operand(parameter) + ")";
            need(SEMICOLON);
            need(RBRACE);
            completed.add(fn);
            out.append("    public static long atto_pair_").append(fn)
                    .append("(long x, long y) { return ").append(expression).append("; }\n");
        } while (token().type() != EOF);
        return out.append("}\n").toString();
    }

    private void borrow() {
        if (!word("borrow") || tokens.get(position + 1).type() != BANG) return;
        Token marker = token();
        position++;
        Token bang = token();
        position++;
        if (marker.line() != bang.line() || bang.column() != marker.column() + 6 ||
                (token().line() == bang.line() && token().column() <= bang.column() + 1))
            throw error("BORROW");
    }

    private String operand(String parameter) {
        String source = name();
        if (take(LPAREN)) {
            if (parameter.equals(source) || !completed.contains(source)) throw error("CALLEE");
            borrow();
            requireWord(parameter);
            need(RPAREN);
            return "atto_pair_" + source + "(x,y)";
        }
        if (!parameter.equals(source)) throw error("ORIGIN");
        need(DOT);
        String field = name();
        need(DOT);
        requireWord(leaf);
        if (field.equals(left)) return "x";
        if (field.equals(right)) return "y";
        throw error("FIELD");
    }
}

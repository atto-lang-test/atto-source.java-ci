package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.TypeChecker;
import java.util.*;
import static dev.oreslang.compiler.ScalarBlockMir.*;

/** Opt-in strict source admission and closed, checked i64 AOT lowering. */
public final class PureConditionalCompiler {
    private PureConditionalCompiler() {}

    public static Ast.Program check(String source) {
        var checked = TypeChecker.checkTypesWithDiagnostics(Parser.parsePureConditionals(source), true);
        OwnershipChecker.check(checked.program(), checked.shortInferredAliases());
        return checked.program();
    }

    public record Output(String c, String javaSource, int blocks) {}

    /** One exported main(int x): int. No guest fallback when lowering fails. */
    public static Output compile(String source) {
        var declarations = check(source).modules().getFirst().declarations();
        if (declarations.size() != 1 || !(declarations.getFirst() instanceof Ast.FunctionDecl f)
                || !f.name().equals("main") || f.visibility() != Ast.Visibility.PUBLIC
                || f.actorKind() != Ast.ActorKind.NONE || f.kind() != Ast.CallableKind.FNC || f.async() || f.suspends() || f.generator()
                || !f.annotations().isEmpty() || !f.effects().isEmpty() || f.parameters().size() != 1
                || !integer(f.returnType()) || !integer(f.parameters().getFirst().type())
                || f.body().isEmpty() || !(f.body().getLast() instanceof Ast.ReturnStmt ret))
            throw deny("expected one public scalar main with terminal return");
        var builder = new Builder();
        var names = new HashMap<String,Value>();
        names.put(f.parameters().getFirst().name(), new Ref(0));
        builder.prefix(f.body().subList(0, f.body().size()-1), names);
        Value result = builder.expr(ret.value(), names);
        builder.current.end = new Return(result);
        var blocks = builder.all.stream().map(Cursor::freeze).toList();
        verify(blocks, 1);
        return new Output(ScalarBlockC.emit(blocks, 1), ScalarBlockJava.emit(blocks), blocks.size());
    }

    private static boolean integer(Ast.TypeRef t) {
        return t != null && t.name().equals("int") && t.arguments().isEmpty() && !t.inferArguments();
    }

    private static IllegalArgumentException deny(String why) {
        return new IllegalArgumentException("E_IF_LOWER: " + why);
    }

    private static final class Cursor {
        final int id, arity;
        final List<Arithmetic> ops = new ArrayList<>();
        Term end;
        Cursor(int id, int arity) { this.id = id; this.arity = arity; }
        Block freeze() { return new Block(arity, ops, end); }
    }

    private record Arm(List<Ast.Stmt> prefix, Ast.Expr tail) {
        static Arm of(Ast.Expr e) {
            if (!(e instanceof Ast.MatchExpr m)) return new Arm(List.of(), e);
            if (!m.subject().equals(new Ast.LiteralExpr(true)) || m.arms().size() != 1
                    || !(m.arms().getFirst().pattern() instanceof Ast.WildcardPattern)
                    || m.arms().getFirst().guard() != null) throw deny("unsupported match");
            var a = m.arms().getFirst();
            return new Arm(a.prefixStatements(), a.value());
        }
    }

    private static final class Builder {
        final List<Cursor> all = new ArrayList<>();
        Cursor current = start(1);

        Cursor start(int arity) {
            if (all.size() >= 64 || arity > 8) throw deny("block or capture budget");
            var c = new Cursor(all.size(), arity);
            all.add(c);
            return c;
        }

        void prefix(List<Ast.Stmt> body, Map<String,Value> names) {
            for (var s : body) {
                if (s instanceof Ast.BindingStmt b && b.kind() == Ast.BindingKind.CONST
                        && !b.mutableReferent() && (b.declaredType() == null || integer(b.declaredType()))) {
                    Value v = expr(b.initializer(), names);
                    names.put(b.name(), v);
                } else if (s instanceof Ast.ExprStmt e) {
                    expr(e.expression(), names); // checked arithmetic still executes
                } else throw deny("unsupported statement");
            }
        }

        Value expr(Ast.Expr e, Map<String,Value> names) {
            if (e instanceof Ast.NameExpr n && names.containsKey(n.name())) return names.get(n.name());
            if (e instanceof Ast.LiteralExpr l && l.value() instanceof Long n) return new Literal(n);
            if (e instanceof Ast.ConditionalExpr c) return branch(c, names);
            if (e instanceof Ast.BinaryExpr b) {
                Op op = switch (b.operator()) {
                    case "+" -> Op.ADD;
                    case "-" -> Op.SUB;
                    case "*" -> Op.MUL;
                    default -> throw deny("arithmetic " + b.operator());
                };
                Value left = expr(b.left(), names);
                Value right = expr(b.right(), names);
                current.ops.add(new Arithmetic(op, left, right));
                return new Ref(current.arity + current.ops.size() - 1);
            }
            throw deny("unsupported scalar value");
        }

        Value arm(Ast.Expr value, Map<String,Value> outer) {
            var arm = Arm.of(value);
            var inner = new HashMap<>(outer);
            prefix(arm.prefix(), inner);
            return expr(arm.tail(), inner);
        }

        Value branch(Ast.ConditionalExpr c, Map<String,Value> names) {
            if (c.condition() instanceof Ast.UnaryExpr u && u.operator().equals("!")) {
                // Negate only the head, leaving any elif chain intact.
                return branch(new Ast.ConditionalExpr(u.operand(), c.whenFalse(), c.whenTrue()), names);
            }
            Compare cmp;
            Value left, right;
            if (c.condition() instanceof Ast.LiteralExpr l && l.value() instanceof Boolean flag) {
                cmp = Compare.EQ;
                left = new Literal(flag ? 1 : 0);
                right = new Literal(1);
            } else if (c.condition() instanceof Ast.BinaryExpr b) {
                cmp = switch (b.operator()) {
                    case "eq" -> Compare.EQ;
                    case "neq" -> Compare.NE;
                    case "<" -> Compare.LT;
                    case "<=" -> Compare.LE;
                    case ">" -> Compare.GT;
                    case ">=" -> Compare.GE;
                    default -> throw deny("predicate " + b.operator());
                };
                left = expr(b.left(), names);
                right = expr(b.right(), names);
            } else throw deny("unsupported predicate");
            // Preserve every pre-branch slot at its original index, including a
            // partially evaluated left operand. Only the selected result escapes.
            var from = current;
            int n = from.arity + from.ops.size();
            if (n >= 8) throw deny("join capture budget");
            List<Value> slots = new ArrayList<>();
            for (int i = 0; i < n; i++) slots.add(new Ref(i));
            var yes = current = start(n);
            var y = new ArrayList<>(slots);
            y.add(arm(c.whenTrue(), names));
            var yEnd = current;
            var no = current = start(n);
            var z = new ArrayList<>(slots);
            z.add(arm(c.whenFalse(), names));
            var zEnd = current;
            current = start(n + 1);
            from.end = new Branch(cmp, left, right, new Edge(yes.id, slots), new Edge(no.id, slots));
            yEnd.end = new Jump(new Edge(current.id, y));
            zEnd.end = new Jump(new Edge(current.id, z));
            return new Ref(n);
        }
    }
}

package dev.oreslang.nodes;

import com.oracle.truffle.api.bytecode.BytecodeConfig;
import com.oracle.truffle.api.bytecode.BytecodeLabel;
import com.oracle.truffle.api.bytecode.BytecodeLocal;
import dev.oreslang.OresLanguage;
import dev.oreslang.ast.Ast;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Translates a checked source function into {@link SourceCode}, or declines it.
 *
 * <p>Accepted: functions over scalars and arrays of scalars, with every kind of
 * loop except asynchronous ones, and calls to functions accepted the same way.
 * An expression outside that set becomes a {@link SourceCode.Hole}: the
 * evaluator computes it from the values of the locals it reads. A hole may not
 * wait, assign a local or create a closure. Awaits, defers, handlers, captured
 * variables and recursion are declined, and the evaluator keeps the function.</p>
 *
 * <p>Checking happens once, before any code is built. It produces {@link Emit}
 * steps, because Truffle may build the same function again later.</p>
 */
final class SourceCodeCompiler {
    interface Names extends ScalarLoopCompiler.Names {
        /** The plain function a call selects, which may loop but not wait; null otherwise. */
        Ast.FunctionDecl loopingCall(Ast.FunctionDecl caller, Ast.CallExpr call);
        /** A built-in Array or List whose elements are scalars or such collections. */
        boolean collection(Ast.TypeRef type);
        /** May evaluating this expression pause the task? */
        boolean mayWait(Ast.Expr expression);
    }

    @FunctionalInterface private interface Emit { void to(SourceCodeGen.Builder b); }

    @SuppressWarnings("serial")
    private static final class Declined extends RuntimeException {
        private static final Declined INSTANCE = new Declined();
        private Declined() { super("not a covered function", null, false, false); }
    }

    /** Reassigned each time the function is built. */
    private static final class Local {
        final String name;
        final Ast.BindingKind kind;
        /** Null when unknown, which only sends its uses to the evaluator. */
        final Ast.TypeRef type;
        BytecodeLocal slot;
        Local(String name, Ast.BindingKind kind, Ast.TypeRef type) {
            this.name = name;
            this.kind = kind;
            this.type = type;
        }
    }

    private static final class Loop { BytecodeLabel next; BytecodeLabel end; }

    private final OresLanguage language;
    private final SourceCode.Rules rules;
    private final Names names;
    private final boolean checkedArithmetic;
    private final Map<Ast.FunctionDecl, SourceCode.Callable> callables = new IdentityHashMap<>();
    /** Functions being translated: meeting one again means recursion. */
    private final Set<Ast.FunctionDecl> active =
            java.util.Collections.newSetFromMap(new IdentityHashMap<>());

    SourceCodeCompiler(OresLanguage language, SourceCode.Rules rules, Names names, boolean checkedArithmetic) {
        this.language = language;
        this.rules = rules;
        this.names = names;
        this.checkedArithmetic = checkedArithmetic;
    }

    /** Null when the evaluator must keep the function. */
    SourceCode.Callable compile(Ast.FunctionDecl function) {
        try {
            return callable(function);
        } catch (Declined outside) {
            return null;
        } finally {
            active.clear();
        }
    }

    private SourceCode.Callable callable(Ast.FunctionDecl function) {
        SourceCode.Callable known = callables.get(function);
        if (known != null) return known;
        if (function.async() || function.suspends() || function.generator() || function.trapped()
                || !function.genericParameters().isEmpty() || !active.add(function)) throw Declined.INSTANCE;
        boolean empty = function.returnType().name().equals("void");
        Class<?> returned = empty ? null : names.scalar(function.returnType());
        if (!empty && returned == null && !names.collection(function.returnType())) throw Declined.INSTANCE;
        var callable = new SourceCode.Callable(function, rules, returned == Object.class ? null : returned);
        Translation translation = new Translation(callable);
        Emit code = translation.function();
        callable.target = SourceCodeGen.create(language, BytecodeConfig.DEFAULT, code::to)
                .getNode(0).getCallTarget();
        callables.put(function, callable);
        active.remove(function);
        return callable;
    }

    private final class Translation {
        private final SourceCode.Callable callable;
        private final Ast.FunctionDecl function;
        private final ArrayList<Map<String, Local>> scopes = new ArrayList<>();
        private final ArrayList<Loop> loops = new ArrayList<>();
        private final Local turn = new Local(null, Ast.BindingKind.VAL, null);

        Translation(SourceCode.Callable callable) {
            this.callable = callable;
            this.function = callable.function;
        }

        Emit function() {
            scopes.add(new HashMap<>());
            List<Local> parameters = new ArrayList<>();
            for (Ast.Param parameter : function.parameters()) {
                Ast.TypeRef type = referent(parameter.type());
                if (parameter.structural() || !covered(type)) throw Declined.INSTANCE;
                parameters.add(define(parameter.name(),
                        parameter.mutable() ? Ast.BindingKind.LET : Ast.BindingKind.VAL, type));
            }
            Emit body = block(function.body());
            boolean empty = function.returnType().name().equals("void");
            return b -> {
                b.beginRoot();
                turn.slot = b.createLocal();
                b.beginStoreLocal(turn.slot);
                b.emitLoadArgument(0);
                b.endStoreLocal();
                for (int i = 0; i < parameters.size(); i++) {
                    Local parameter = parameters.get(i);
                    parameter.slot = b.createLocal(parameter.name, null);
                    b.beginStoreLocal(parameter.slot);
                    b.emitLoadArgument(i + 1);
                    b.endStoreLocal();
                }
                body.to(b);
                b.beginReturn();
                b.emitLoadNull();
                b.endReturn();
                b.endRoot().callable = callable;
            };
        }

        /** A loan is the borrowed value itself at run time. */
        private Ast.TypeRef referent(Ast.TypeRef type) {
            return type != null && type.isBorrow() ? type.borrowedTarget() : type;
        }

        private boolean covered(Ast.TypeRef type) {
            return names.scalar(type) != null || names.collection(type);
        }

        private Local define(String name, Ast.BindingKind kind, Ast.TypeRef type) {
            Local local = new Local(name, kind, type);
            if (scopes.getLast().put(name, local) != null) throw Declined.INSTANCE;
            return local;
        }

        private Local find(String name) {
            for (int i = scopes.size() - 1; i >= 0; i--) {
                Local local = scopes.get(i).get(name);
                if (local != null) return local;
            }
            return null;
        }

        private Emit block(List<Ast.Stmt> statements) {
            scopes.add(new HashMap<>());
            try {
                List<Emit> steps = new ArrayList<>();
                for (Ast.Stmt statement : statements) steps.add(statement(statement));
                return b -> {
                    b.beginBlock();
                    for (Emit step : steps) step.to(b);
                    b.endBlock();
                };
            } finally {
                scopes.removeLast();
            }
        }

        private Emit statement(Ast.Stmt statement) {
            switch (statement) {
                case Ast.BindingStmt binding -> {
                    Ast.TypeRef type = binding.declaredType();
                    boolean inferred = type == null || type.name().equals("$infer$");
                    type = referent(inferred ? typeOf(binding.initializer()) : type);
                    // An inferred class or structural binding carries checks of its own.
                    if (type == null || !covered(type)) throw Declined.INSTANCE;
                    Emit value = expression(binding.initializer());
                    Local local = define(binding.name(), binding.kind(), type);
                    return b -> {
                        local.slot = b.createLocal(local.name, null);
                        store(b, local, value);
                    };
                }
                case Ast.ExprStmt expression -> { return expression(expression.expression()); }
                case Ast.BlockStmt block -> { return block(block.body()); }
                case Ast.BreakStmt ignored -> {
                    Loop loop = innermost();
                    return b -> b.emitBranch(loop.end);
                }
                case Ast.ContinueStmt ignored -> {
                    Loop loop = innermost();
                    return b -> b.emitBranch(loop.next);
                }
                case Ast.ReturnStmt returned -> { return returning(returned.value()); }
                case Ast.IfStmt choice -> {
                    Emit chosen = block(choice.elseBody());
                    for (int i = choice.branches().size() - 1; i >= 0; i--) {
                        Emit condition = truth(choice.branches().get(i).condition());
                        Emit body = block(choice.branches().get(i).body());
                        Emit otherwise = chosen;
                        chosen = b -> {
                            b.beginIfThenElse();
                            condition.to(b);
                            body.to(b);
                            otherwise.to(b);
                            b.endIfThenElse();
                        };
                    }
                    return chosen;
                }
                case Ast.ForStmt loop -> {
                    scopes.add(new HashMap<>());
                    try {
                        Emit first = loop.initializer() == null ? null : statement(loop.initializer());
                        Emit test = loop.condition() == null ? null : truth(loop.condition());
                        Emit update = loop.update() == null ? null : expression(loop.update());
                        Emit repeated = loop(test, () -> block(loop.body()), update);
                        return b -> {
                            b.beginBlock();
                            if (first != null) first.to(b);
                            repeated.to(b);
                            b.endBlock();
                        };
                    } finally {
                        scopes.removeLast();
                    }
                }
                case Ast.LoopStmt loop -> { return loop(null, () -> block(loop.body()), null); }
                case Ast.DoWhileStmt loop -> {
                    Emit test = truth(loop.condition());
                    return loop(null, () -> block(loop.body()), test, true);
                }
                case Ast.ForOfStmt loop -> {
                    Ast.TypeRef type = typeOf(loop.iterable());
                    if (loop.asyncIteration() || type == null || !names.collection(type)) throw Declined.INSTANCE;
                    Emit values = expression(loop.iterable());
                    Local items = new Local(null, Ast.BindingKind.VAL, null);
                    Emit test = b -> {
                        b.beginHasNext();
                        b.emitLoadLocal(items.slot);
                        b.endHasNext();
                    };
                    Emit repeated = loop(test, () -> {
                        scopes.add(new HashMap<>());
                        try {
                            Local item = define(loop.bindingName(), loop.bindingKind(), type.arguments().getFirst());
                            Emit body = block(loop.body());
                            return b -> {
                                b.beginBlock();
                                item.slot = b.createLocal(item.name, null);
                                b.beginStoreLocal(item.slot);
                                b.beginNext();
                                b.emitLoadLocal(items.slot);
                                b.endNext();
                                b.endStoreLocal();
                                body.to(b);
                                b.endBlock();
                            };
                        } finally {
                            scopes.removeLast();
                        }
                    }, null);
                    return b -> {
                        b.beginBlock();
                        items.slot = b.createLocal();
                        b.beginStoreLocal(items.slot);
                        b.beginIterate();
                        values.to(b);
                        b.endIterate();
                        b.endStoreLocal();
                        repeated.to(b);
                        b.endBlock();
                    };
                }
                default -> throw Declined.INSTANCE;
            }
        }

        private Loop innermost() {
            if (loops.isEmpty()) throw Declined.INSTANCE;
            return loops.getLast();
        }

        private Emit loop(Emit test, java.util.function.Supplier<Emit> translated, Emit update) {
            return loop(test, translated, update, false);
        }

        /** {@code after} makes {@code update} a condition that ends the loop when false. */
        private Emit loop(Emit test, java.util.function.Supplier<Emit> translated, Emit update, boolean after) {
            callable.pauses = true;
            Loop loop = new Loop();
            loops.add(loop);
            Emit body;
            try {
                body = translated.get();
            } finally {
                loops.removeLast();
            }
            return b -> {
                b.beginBlock();
                loop.end = b.createLabel();
                b.beginWhile();
                if (test == null) b.emitLoadConstant(true);
                else test.to(b);
                b.beginBlock();
                loop.next = b.createLabel();
                body.to(b);
                b.emitLabel(loop.next);
                if (after) {
                    b.beginIfThenElse();
                    update.to(b);
                    b.beginBlock();
                    b.endBlock();
                    b.emitBranch(loop.end);
                    b.endIfThenElse();
                } else if (update != null) {
                    update.to(b);
                }
                // The iteration is complete, so nothing is repeated after a pause.
                b.beginIfThen();
                b.beginBackEdge();
                b.emitLoadLocal(turn.slot);
                b.endBackEdge();
                b.beginYield();
                b.emitLoadNull();
                b.endYield();
                b.endIfThen();
                b.endBlock();
                b.endWhile();
                b.emitLabel(loop.end);
                b.endBlock();
            };
        }

        private Emit returning(Ast.Expr value) {
            if (value instanceof Ast.ConditionalExpr choice) {
                // The interpreter looks for a tail call in each branch.
                Emit condition = truth(choice.condition());
                Emit whenTrue = returning(choice.whenTrue());
                Emit whenFalse = returning(choice.whenFalse());
                return b -> {
                    b.beginIfThenElse();
                    condition.to(b);
                    whenTrue.to(b);
                    whenFalse.to(b);
                    b.endIfThenElse();
                };
            }
            if (value == null) {
                if (!function.returnType().name().equals("void")) throw Declined.INSTANCE;
                return b -> {
                    b.beginReturn();
                    b.emitLoadNull();
                    b.endReturn();
                };
            }
            Emit result = expression(value);
            // A tail call replaces its caller's frame, so only the callee's
            // declared type is applied to the value.
            boolean tail = value instanceof Ast.CallExpr;
            return b -> {
                b.beginReturn();
                if (!tail) b.beginCheckReturn();
                result.to(b);
                if (!tail) b.endCheckReturn();
                b.endReturn();
            };
        }

        private void store(SourceCodeGen.Builder b, Local local, Emit value) {
            b.beginStoreLocal(local.slot);
            value.to(b);
            b.endStoreLocal();
        }

        private Emit truth(Ast.Expr condition) {
            Emit value = expression(condition);
            return b -> {
                b.beginIsTrue();
                value.to(b);
                b.endIsTrue();
            };
        }

        /** The static type of the few expressions whose type decides how they run. */
        private Ast.TypeRef typeOf(Ast.Expr expression) {
            return switch (expression) {
                case Ast.NameExpr name -> {
                    Local local = find(name.name());
                    yield local == null ? null : local.type;
                }
                case Ast.NewExpr created -> created.type();
                case Ast.RuntimeCallExpr moved when transparent(moved) -> typeOf(moved.arguments().getFirst());
                case Ast.LiteralExpr literal -> switch (literal.value()) {
                    case Long ignored -> Ast.TypeRef.simple("int");
                    case Double ignored -> Ast.TypeRef.simple("float");
                    case Boolean ignored -> Ast.TypeRef.simple("bool");
                    case String ignored -> Ast.TypeRef.simple("string");
                    case null, default -> null;
                };
                case Ast.UnaryExpr unary -> typeOf(unary.operand());
                case Ast.BinaryExpr binary -> switch (binary.operator()) {
                    case "<", "<=", ">", ">=", "eq", "==", "neq", "!=", "&&", "||" -> Ast.TypeRef.simple("bool");
                    default -> typeOf(binary.left());
                };
                case Ast.CallExpr call -> {
                    if (call.callee() instanceof Ast.MemberExpr member) {
                        Ast.TypeRef receiver = typeOf(member.receiver());
                        yield receiver != null && names.collection(receiver) && member.member().equals("get")
                                ? receiver.arguments().getFirst()
                                : integer(call) ? Ast.TypeRef.simple("int") : null;
                    }
                    Ast.FunctionDecl target = target(call);
                    yield target == null ? null : target.returnType();
                }
                case Ast.MemberExpr member -> {
                    Ast.TypeRef receiver = typeOf(member.receiver());
                    yield receiver != null && names.collection(receiver)
                            && (member.member().equals("size") || member.member().equals("length"))
                            ? Ast.TypeRef.simple("int") : null;
                }
                default -> null;
            };
        }

        /** Loans, moves and scalar copies change what the checker allows, not the value. */
        private boolean transparent(Ast.RuntimeCallExpr call) {
            if (call.arguments().size() != 1) return false;
            return switch (call.operation()) {
                case "borrow", "take" -> true;
                // The evaluator admits exactly these types here.
                case "$binding_transfer" -> {
                    Class<?> type = names.scalar(typeOf(call.arguments().getFirst()));
                    yield type == Long.class || type == Boolean.class || type == String.class;
                }
                default -> false;
            };
        }

        private boolean integer(Ast.CallExpr call) {
            return find("Integer") == null && call.origin() == Ast.CallOrigin.DIRECT
                    && !call.typeArgumentsPresent() && call.arguments().size() == 2
                    && names.integerOperation(function, call) != null;
        }

        private Ast.FunctionDecl target(Ast.CallExpr call) {
            return call.callee() instanceof Ast.NameExpr callee && find(callee.name()) == null
                    && call.origin() == Ast.CallOrigin.DIRECT && !call.typeArgumentsPresent()
                    ? names.loopingCall(function, call) : null;
        }

        private Emit expression(Ast.Expr expression) {
            switch (expression) {
                case Ast.LiteralExpr literal -> {
                    Object value = literal.value();
                    if (!ScalarLoopCompiler.isScalar(value)) return hole(expression);
                    return b -> b.emitLoadConstant(value);
                }
                case Ast.NameExpr name -> {
                    Local local = find(name.name());
                    if (local == null) return hole(expression);
                    return b -> b.emitLoadLocal(local.slot);
                }
                case Ast.AssignExpr assignment -> {
                    if (!(assignment.target() instanceof Ast.NameExpr target)) throw Declined.INSTANCE;
                    Local local = find(target.name());
                    if (local == null || local.kind != Ast.BindingKind.LET) throw Declined.INSTANCE;
                    Emit value = expression(assignment.value());
                    return b -> {
                        b.beginBlock();
                        store(b, local, value);
                        b.emitLoadLocal(local.slot);
                        b.endBlock();
                    };
                }
                case Ast.ConditionalExpr choice -> {
                    return choose(truth(choice.condition()),
                            expression(choice.whenTrue()), expression(choice.whenFalse()));
                }
                case Ast.UnaryExpr unary -> {
                    switch (unary.operator()) {
                        case "-", "!", "~", "+" -> { }
                        default -> throw Declined.INSTANCE;
                    }
                    Emit operand = expression(unary.operand());
                    return b -> {
                        b.beginUnary(unary.operator());
                        operand.to(b);
                        b.endUnary();
                    };
                }
                case Ast.BinaryExpr binary -> { return binary(binary); }
                case Ast.RuntimeCallExpr moved when transparent(moved) -> {
                    return expression(moved.arguments().getFirst());
                }
                case Ast.MemberExpr member -> {
                    Ast.TypeRef type = typeOf(member.receiver());
                    if (type == null || !names.collection(type)
                            || !(member.member().equals("size") || member.member().equals("length"))) {
                        return hole(expression);
                    }
                    Emit receiver = expression(member.receiver());
                    return b -> {
                        b.beginSize();
                        receiver.to(b);
                        b.endSize();
                    };
                }
                case Ast.CallExpr call -> { return call(call); }
                default -> { return hole(expression); }
            }
        }

        private Emit choose(Emit condition, Emit whenTrue, Emit whenFalse) {
            return b -> {
                b.beginConditional();
                condition.to(b);
                whenTrue.to(b);
                whenFalse.to(b);
                b.endConditional();
            };
        }

        private Emit binary(Ast.BinaryExpr binary) {
            String operator = binary.operator();
            switch (operator) {
                case "&&": return choose(truth(binary.left()), truth(binary.right()), b -> b.emitLoadConstant(false));
                case "||": return choose(truth(binary.left()), b -> b.emitLoadConstant(true), truth(binary.right()));
                case "<", "<=", ">", ">=", "eq", "==", "neq", "!=": {
                    Emit left = expression(binary.left());
                    Emit right = expression(binary.right());
                    return b -> {
                        b.beginCompare(operator);
                        left.to(b);
                        right.to(b);
                        b.endCompare();
                    };
                }
                case "+", "-", "*", "/", "%", "&", "|", "^^", "<<<", ">>>", "ashr":
                    return arithmetic(operator, binary.left(), binary.right());
                default: throw Declined.INSTANCE;
            }
        }

        private Emit arithmetic(String name, Ast.Expr first, Ast.Expr second) {
            var operator = new SourceCode.Arithmetic(name, checkedArithmetic);
            Emit left = expression(first);
            Emit right = expression(second);
            return b -> {
                b.beginCalculate(operator);
                left.to(b);
                right.to(b);
                b.endCalculate();
            };
        }

        private Emit call(Ast.CallExpr call) {
            if (call.callee() instanceof Ast.MemberExpr member) {
                if (integer(call)) {
                    callable.callDepth = Math.max(callable.callDepth, 1);
                    return arithmetic(names.integerOperation(function, call),
                            call.arguments().get(0), call.arguments().get(1));
                }
                Ast.TypeRef type = typeOf(member.receiver());
                int arity = switch (member.member()) {
                    case "get", "add" -> 1;
                    case "set" -> 2;
                    default -> -1;
                };
                if (type == null || !names.collection(type) || arity != call.arguments().size()
                        || call.origin() != Ast.CallOrigin.DIRECT || call.typeArgumentsPresent()) return hole(call);
                Emit receiver = expression(member.receiver());
                List<Emit> arguments = expressions(call.arguments());
                if (member.member().equals("get")) {
                    return b -> {
                        b.beginGet();
                        receiver.to(b);
                        arguments.getFirst().to(b);
                        b.endGet();
                    };
                }
                return b -> {
                    b.beginMember(member.member());
                    receiver.to(b);
                    for (Emit argument : arguments) argument.to(b);
                    b.endMember();
                };
            }
            Ast.FunctionDecl target = target(call);
            if (target == null) return hole(call);
            SourceCode.Callable callee = callable(target);
            callable.callDepth = Math.max(callable.callDepth, callee.callDepth + 1);
            callable.pauses |= callee.pauses;
            List<Emit> arguments = expressions(call.arguments());
            Emit direct = b -> {
                b.beginCall(callee);
                b.emitLoadLocal(turn.slot);
                for (Emit argument : arguments) argument.to(b);
                b.endCall();
            };
            if (!callee.pauses) return direct;
            return b -> {
                // While the callee is paused this function is too; both saved
                // frames then resume, innermost first.
                b.beginBlock();
                BytecodeLocal result = b.createLocal();
                b.beginStoreLocal(result);
                direct.to(b);
                b.endStoreLocal();
                b.beginWhile();
                b.beginIsPaused();
                b.emitLoadLocal(result);
                b.endIsPaused();
                b.beginBlock();
                b.beginYield();
                b.emitLoadNull();
                b.endYield();
                b.beginStoreLocal(result);
                b.beginResume();
                b.emitLoadLocal(result);
                b.endResume();
                b.endStoreLocal();
                b.endBlock();
                b.endWhile();
                b.emitLoadLocal(result);
                b.endBlock();
            };
        }

        private List<Emit> expressions(List<Ast.Expr> expressions) {
            List<Emit> result = new ArrayList<>();
            for (Ast.Expr expression : expressions) result.add(expression(expression));
            return result;
        }

        private Emit hole(Ast.Expr expression) {
            Set<String> read = new LinkedHashSet<>();
            if (names.mayWait(expression) || !closed(expression, read)) throw Declined.INSTANCE;
            List<Local> locals = new ArrayList<>();
            for (String name : read) {
                Local local = find(name);
                if (local != null) locals.add(local);
            }
            // An evaluated call takes at least one logical frame of its own.
            callable.callDepth = Math.max(callable.callDepth, 1);
            var hole = new SourceCode.Hole(function, expression,
                    locals.stream().map(local -> local.name).toArray(String[]::new),
                    locals.stream().map(local -> local.kind).toArray(Ast.BindingKind[]::new));
            return b -> {
                b.beginEvaluate(hole);
                for (Local local : locals) b.emitLoadLocal(local.slot);
                b.endEvaluate();
            };
        }

        /** Can this run apart from the function, given only the values it reads? */
        private boolean closed(Ast.Expr expression, Set<String> read) {
            return switch (expression) {
                case Ast.LiteralExpr ignored -> true;
                case Ast.NameExpr name -> {
                    read.add(name.name());
                    yield !name.name().equals("self") && !name.name().equals("process");
                }
                case Ast.MemberExpr member -> closed(member.receiver(), read);
                case Ast.IndexExpr index -> closed(index.receiver(), read) && closed(index.index(), read);
                case Ast.UnaryExpr unary -> switch (unary.operator()) {
                    case "-", "!", "~", "+" -> closed(unary.operand(), read);
                    default -> false;
                };
                case Ast.BinaryExpr binary -> closed(binary.left(), read) && closed(binary.right(), read);
                case Ast.ConditionalExpr choice -> closed(choice.condition(), read)
                        && closed(choice.whenTrue(), read) && closed(choice.whenFalse(), read);
                case Ast.CallExpr call -> closed(call.callee(), read) && closed(call.arguments(), read);
                case Ast.NewExpr created -> closed(created.arguments(), read);
                case Ast.RuntimeCallExpr call -> switch (call.operation()) {
                    case "borrow", "take", "throw", "panic", "fail" -> closed(call.arguments(), read);
                    default -> false;
                };
                default -> false;
            };
        }

        private boolean closed(List<Ast.Expr> expressions, Set<String> read) {
            for (Ast.Expr expression : expressions) if (!closed(expression, read)) return false;
            return true;
        }
    }
}

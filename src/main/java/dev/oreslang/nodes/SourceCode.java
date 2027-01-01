package dev.oreslang.nodes;

import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.RootCallTarget;
import com.oracle.truffle.api.bytecode.BytecodeNode;
import com.oracle.truffle.api.bytecode.BytecodeRootNode;
import com.oracle.truffle.api.bytecode.ConstantOperand;
import com.oracle.truffle.api.bytecode.ContinuationResult;
import com.oracle.truffle.api.bytecode.GenerateBytecode;
import com.oracle.truffle.api.bytecode.Operation;
import com.oracle.truffle.api.bytecode.Variadic;
import com.oracle.truffle.api.dsl.Bind;
import com.oracle.truffle.api.dsl.Cached;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.frame.FrameDescriptor;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.ControlFlowException;
import com.oracle.truffle.api.nodes.DirectCallNode;
import com.oracle.truffle.api.nodes.IndirectCallNode;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.nodes.RootNode;
import dev.oreslang.OresLanguage;
import dev.oreslang.ast.Ast;
import java.util.Iterator;
import java.util.List;

/**
 * One source function as Truffle bytecode.
 *
 * <p>Graal can compile this code, and it can pause at any loop back-edge, also
 * inside a function it called. A pause saves the frame and returns to the source
 * task, which hands the carrier back exactly as an interpreted loop does. The
 * uncommon case of every operation, and every expression this code does not
 * cover, runs in the evaluator, so each rule keeps one definition.
 * {@link SourceCodeCompiler} decides which functions may use it.</p>
 */
@GenerateBytecode(languageClass = OresLanguage.class, enableYield = true,
        boxingEliminationTypes = {long.class, double.class, boolean.class})
abstract class SourceCode extends RootNode implements BytecodeRootNode {
    Callable callable;

    protected SourceCode(OresLanguage language, FrameDescriptor frame) { super(language, frame); }

    @Override public String getName() { return callable == null ? "source" : callable.function.name(); }
    @Override public String toString() { return getName(); }

    /**
     * A source failure crossing calls. Truffle would add its own trace to a host
     * exception by filling in the exception's cause, which the evaluator reads to
     * classify failures; it leaves a control flow exception alone.
     */
    @SuppressWarnings("serial")
    static final class Failed extends ControlFlowException {
        final RuntimeException failure;
        private Failed(RuntimeException failure) { this.failure = failure; }
    }

    @Override public Throwable interceptInternalException(
            Throwable failure, VirtualFrame frame, BytecodeNode bytecode, int index) {
        return failure instanceof RuntimeException ordinary
                ? new Failed(callable.rules.failedIn(callable.function, ordinary)) : failure;
    }

    @Override public Object interceptControlFlowException(
            ControlFlowException thrown, VirtualFrame frame, BytecodeNode bytecode, int index) {
        if (thrown instanceof Failed failed) callable.rules.failedIn(callable.function, failed.failure);
        throw thrown;
    }

    /** The evaluator's collection operations and whole expressions, beside its scalar rules. */
    interface Rules extends ScalarNodes.Semantics {
        Iterator<?> iterator(Object value);
        Object member(Object receiver, String name, Object[] arguments);
        Object evaluate(Hole hole, Object[] values);
    }

    /** A function and, once translated, its code. */
    static final class Callable {
        final Ast.FunctionDecl function;
        final Rules rules;
        final Class<?> returned;
        boolean pauses;
        int callDepth;
        RootCallTarget target;

        Callable(Ast.FunctionDecl function, Rules rules, Class<?> returned) {
            this.function = function;
            this.rules = rules;
            this.returned = returned;
        }
    }

    /** An expression left to the evaluator, with the locals it reads. */
    record Hole(Ast.FunctionDecl function, Ast.Expr expression, String[] names, Ast.BindingKind[] kinds) { }

    /** One source task's link to the scheduler, shared by every function it runs here. */
    abstract static class Turn {
        /** Back-edges left before the scheduler next looks at this task. */
        int quiet;
        /** Take the checked back-edge; true when the task must hand its carrier back. */
        abstract boolean handOffAtCheck();
    }

    @Operation
    static final class IsTrue {
        @Specialization static boolean bool(boolean value) { return value; }
        @Specialization(replaces = "bool")
        static boolean any(Object value, @Bind SourceCode code) {
            return value instanceof Boolean known ? known : code.callable.rules.truth(value);
        }
    }

    @Operation
    @ConstantOperand(type = Arithmetic.class, name = "operator")
    static final class Calculate {
        @Specialization(guards = "operator.divides")
        static double quotients(Arithmetic operator, long left, long right) {
            return ScalarNodes.quotient(left, right);
        }
        @Specialization(guards = "!operator.divides", rewriteOn = ScalarNodes.SlowPath.class)
        static long longs(Arithmetic operator, long left, long right) throws ScalarNodes.SlowPath {
            return operator.integer(left, right);
        }
        @Specialization(guards = "operator.floats")
        static double doubles(Arithmetic operator, double left, double right) {
            return operator.floating(left, right);
        }
        @Specialization(replaces = {"quotients", "longs", "doubles"})
        static Object any(Arithmetic operator, Object left, Object right, @Bind SourceCode code) {
            if (left instanceof Long a && right instanceof Long b) {
                if (operator.divides) return ScalarNodes.quotient(a, b);
                try {
                    return operator.integer(a, b);
                } catch (ScalarNodes.SlowPath evaluatorRule) {
                    // The evaluator defines overflow, division by zero and the rest.
                }
            } else if (operator.floats && left instanceof Double a && right instanceof Double b) {
                return operator.floating(a, b);
            }
            return code.callable.rules.binary(operator.name, left, right);
        }
    }

    @Operation
    @ConstantOperand(type = String.class, name = "operator")
    static final class Compare {
        @Specialization static boolean longs(String operator, long left, long right) {
            return ScalarNodes.compare(operator, left, right);
        }
        @Specialization static boolean doubles(String operator, double left, double right) {
            return ScalarNodes.compare(operator, left, right);
        }
        @Specialization(replaces = {"longs", "doubles"})
        static Object any(String operator, Object left, Object right, @Bind SourceCode code) {
            if (left instanceof Long a && right instanceof Long b) return ScalarNodes.compare(operator, a, b);
            if (left instanceof Double a && right instanceof Double b) return ScalarNodes.compare(operator, a, b);
            return code.callable.rules.binary(operator, left, right);
        }
    }

    @Operation
    @ConstantOperand(type = String.class, name = "operator")
    static final class Unary {
        @Specialization(guards = {"operator.equals(NEGATE)", "value != MIN"})
        static long negate(String operator, long value) { return -value; }
        @Specialization(guards = "operator.equals(NOT)")
        static boolean invert(String operator, boolean value) { return !value; }
        @Specialization(replaces = {"negate", "invert"})
        static Object any(String operator, Object value, @Bind SourceCode code) {
            return code.callable.rules.unary(operator, value);
        }
        static final String NEGATE = "-";
        static final String NOT = "!";
        static final long MIN = Long.MIN_VALUE;
    }

    // Collections go through List, so an array's own loan checks still apply.
    @Operation
    static final class Size {
        @Specialization @TruffleBoundary static long list(List<?> receiver) { return receiver.size(); }
    }

    @Operation
    static final class Get {
        @Specialization @TruffleBoundary(allowInlining = true)
        static Object list(List<?> receiver, long index, @Bind SourceCode code) {
            return index >= 0 && index < receiver.size() ? receiver.get((int) index)
                    : code.callable.rules.member(receiver, "get", new Object[] {index});
        }
        @Specialization(replaces = "list")
        static Object any(Object receiver, Object index, @Bind SourceCode code) {
            return code.callable.rules.member(receiver, "get", new Object[] {index});
        }
    }

    @Operation
    @ConstantOperand(type = String.class, name = "name")
    static final class Member {
        @Specialization static Object any(
                String name, Object receiver, @Variadic Object[] arguments, @Bind SourceCode code) {
            return code.callable.rules.member(receiver, name, arguments);
        }
    }

    @Operation
    static final class Iterate {
        @Specialization static Object any(Object value, @Bind SourceCode code) {
            return code.callable.rules.iterator(value);
        }
    }

    @Operation
    static final class HasNext {
        @Specialization @TruffleBoundary static boolean next(Iterator<?> items) { return items.hasNext(); }
    }

    @Operation
    static final class Next {
        @Specialization @TruffleBoundary static Object next(Iterator<?> items) { return items.next(); }
    }

    @Operation
    @ConstantOperand(type = Hole.class, name = "hole")
    static final class Evaluate {
        @Specialization static Object any(Hole hole, @Variadic Object[] values, @Bind SourceCode code) {
            return code.callable.rules.evaluate(hole, values);
        }
    }

    /** Apply the declared return type exactly as an interpreted call does. */
    @Operation
    static final class CheckReturn {
        @Specialization static Object any(Object value, @Bind SourceCode code) {
            Callable callable = code.callable;
            return callable.returned != null && CompilerDirectives.isExact(value, callable.returned)
                    ? value : callable.rules.checkReturn(callable.function, value);
        }
    }

    /** Count a completed loop iteration; true when this function must pause. */
    @Operation
    static final class BackEdge {
        @Specialization static boolean count(Turn turn) {
            if (turn.quiet > 0) {
                turn.quiet--;
                return false;
            }
            return turn.handOffAtCheck();
        }
    }

    /** The turn is passed as argument 0. */
    @Operation
    @ConstantOperand(type = Callable.class, name = "callee")
    static final class Call {
        @Specialization static Object direct(Callable callee, @Variadic Object[] arguments,
                @Cached(value = "create(callee.target)", neverDefault = true) DirectCallNode node) {
            return node.call(arguments);
        }
        static DirectCallNode create(RootCallTarget target) { return DirectCallNode.create(target); }
    }

    @Operation
    static final class IsPaused {
        @Specialization static boolean any(Object value) { return value instanceof ContinuationResult; }
    }

    @Operation
    static final class Resume {
        @Specialization static Object any(ContinuationResult paused, @Cached IndirectCallNode node) {
            return node.call(paused.getContinuationCallTarget(), paused.getFrame(), null);
        }
    }

    /** An integer or float operator, chosen once at translation. */
    static final class Arithmetic {
        final String name;
        final boolean checked;
        final boolean floats;
        final boolean divides;

        Arithmetic(String name, boolean checked) {
            this.name = name;
            this.checked = checked;
            this.divides = name.equals("/");
            this.floats = switch (name) {
                case "+", "-", "*", "/", "%" -> true;
                default -> false;
            };
        }

        long integer(long left, long right) throws ScalarNodes.SlowPath {
            return ScalarNodes.integer(name, checked, left, right);
        }
        double floating(double left, double right) { return ScalarNodes.floating(name, left, right); }
    }
}

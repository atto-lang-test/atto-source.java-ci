package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.imports.ImportRules;
import dev.oreslang.runtime.LinkedProgramRunner;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Offline lowering of a checked, bounded HTTP source root to a resumable
 * scheduler task. The generated root decides when to accept, dispatch,
 * respond, print, stop and return. It does not evaluate source at runtime.
 */
public final class HttpRootAotCompiler {
    private static final String PACKAGE = "dev.oreslang.generated";
    private static final int MAX_LABELS = 512;
    private static final int MAX_LOCALS = 256;
    private static final int MAX_DEPTH = 64;

    public record Generated(String binaryName, Map<String, String> javaSources,
                            Map<String, String> sourceDigests, int labels, int actorTypes) {
        public Generated {
            javaSources = Map.copyOf(javaSources);
            sourceDigests = Map.copyOf(sourceDigests);
        }
    }

    public static Generated compile(Path entry, Map<String, String> environment, Path output) throws IOException {
        var graph = LinkedProgramRunner.validateStaticSourceGraph(entry, environment);
        String unit = entry.toAbsolutePath().normalize().toString().replace('\\', '/');
        Generated generated = new HttpRootAotCompiler(graph, unit).generate();
        StaticJavaAotSupport.compile(generated.javaSources(), output);
        return generated;
    }

    private enum Kind {
        INT("long", false), BOOL("boolean", false), TEXT("String", false), VOID("void", false),
        SERVER("NativeHttp.Server", true), HANDLER("NativeHttp.Handler", true),
        EXCHANGE("NativeHttp.Exchange", true), FUTURE("OresFuture<Object>", true);
        final String javaType;
        final boolean affine;
        Kind(String javaType, boolean affine) { this.javaType = javaType; this.affine = affine; }
    }

    private record Type(Kind kind, Kind payload) {
        String javaType() { return kind.javaType; }
    }
    private static final Type INT = new Type(Kind.INT, null);
    private static final Type BOOL = new Type(Kind.BOOL, null);
    private static final Type TEXT = new Type(Kind.TEXT, null);
    private static final Type VOID = new Type(Kind.VOID, null);
    private static final Type SERVER = new Type(Kind.SERVER, null);
    private static final Type HANDLER = new Type(Kind.HANDLER, null);
    private static final Type EXCHANGE = new Type(Kind.EXCHANGE, null);
    private static Type future(Kind payload) { return new Type(Kind.FUTURE, payload); }
    private record Value(Type type, String code) { }
    private record Local(String name, Type type, boolean rebind) {
        String read() { return type.kind.affine ? name + ".get()" : name; }
        String assign(String expression) {
            return name + " = " + (type.kind.affine ? "new Slot<>(" + expression + ")" : expression) + ";";
        }
    }
    private record Loop(int head, int leave) { }
    private record Actor(String sourceName, String typeName, Ast.ActorKind kind,
                         HttpReceiveAotCompiler.Generated generated) { }

    private final LinkedProgramRunner.StaticSourceGraph graph;
    private final String unit;
    private final Map<String, Actor> actors = new LinkedHashMap<>();
    private final Map<Integer, String> labels = new LinkedHashMap<>();
    private final List<Local> fields = new ArrayList<>();
    private int nextLabel;

    private HttpRootAotCompiler(LinkedProgramRunner.StaticSourceGraph graph, String unit) {
        this.graph = graph; this.unit = unit;
    }

    private Generated generate() {
        var checked = graph.build().units().get(unit);
        if (checked == null) throw unsupported("missing checked root unit");
        rejectBuiltinShadowing(checked.program());
        List<Ast.FunctionDecl> roots = checked.program().modules().stream()
                .flatMap(module -> module.declarations().stream())
                .filter(declaration -> declaration instanceof Ast.FunctionDecl fn
                        && fn.name().equals("main") && fn.visibility() == Ast.Visibility.PUBLIC)
                .map(declaration -> (Ast.FunctionDecl)declaration).toList();
        if (roots.size() != 1) throw unsupported("expected one public main");
        Ast.FunctionDecl main = roots.getFirst();
        if (main.kind() != Ast.CallableKind.FNC || !main.suspends() || main.async() || main.generator()
                || main.structural() || main.nonLexical() || main.trapped()
                || main.actorKind() != Ast.ActorKind.NONE || main.namedLifetimes() != null
                || !main.parameters().isEmpty() || !main.genericParameters().isEmpty()
                || !main.annotations().isEmpty() || !main.effects().isEmpty())
            throw unsupported("expected an ordinary checked susp fnc main without arguments");
        Type result = sourceType(main.returnType());
        if (result != VOID && result != INT) throw unsupported("main returns void or int");

        int missingReturn = label("throw new IllegalStateException(\"compiled root fell through\");");
        int entry = block(main.body(), 0, new LinkedHashMap<>(), missingReturn, null, result, 0);
        StringBuilder declarations = new StringBuilder(), cleanup = new StringBuilder();
        for (Local local : fields) {
            declarations.append("        private ").append(local.type.kind.affine
                            ? "Slot<" + local.type.javaType() + ">" : local.type.javaType())
                    .append(' ').append(local.name).append(";\n");
            if (local.type.kind.affine || local.type == TEXT)
                cleanup.append("            ").append(local.name).append(" = null;\n");
        }
        StringBuilder cases = new StringBuilder();
        new java.util.TreeMap<>(labels).forEach((id, code) ->
                cases.append("                case ").append(id).append(" -> {\n                    ")
                        .append(code).append("\n                }\n"));
        List<String> descriptors = new ArrayList<>();
        Map<String, String> sources = new LinkedHashMap<>();
        for (Actor actor : actors.values()) {
            var generated = actor.generated;
            descriptors.add("new CompiledHttpGuest.ActorDescriptor(" + quote(actor.sourceName) + ", "
                    + quote(actor.typeName) + ", ActorRuntime.ActorKind." + actor.kind.name()
                    + ", " + generated.binaryName() + "::install)");
            generated.linkedJavaSources().forEach((name, content) -> addSource(sources, name, content));
            addSource(sources, generated.binaryName(), generated.javaSource());
        }
        String template = """
                package %s;
                import java.util.List;
                import java.util.Objects;
                import dev.oreslang.runtime.*;
                public final class %s {
                    private %s() { }
                    public static void main(String[] args) throws Exception {
                        System.exit(CompiledHttpGuest.run(args, List.of(%s), Root::new));
                    }
                    private static final class Slot<T> {
                        private T value;
                        Slot(T value) { this.value = Objects.requireNonNull(value); }
                        T get() { if (value == null) throw new IllegalStateException("moved root owner"); return value; }
                        T take() { T moved = get(); value = null; return moved; }
                    }
                    private static final class Root implements OresScheduler.CleanupAwareTask<Integer> {
                        private final CompiledHttpGuest host;
                        private int pc = %d;
                        private boolean started, waiting;
                        Root(CompiledHttpGuest host) { this.host = host; }
                %s        private void retireLocals() {
                %s        }
                        @Override public OresScheduler.Step<Integer> resume(OresScheduler.Resume resume) throws Exception {
                            if (OresScheduler.cancellationCleanupTurn()) {
                                retireLocals(); pc = -1; return OresScheduler.done(0);
                            }
                            if (!started) {
                                if (!resume.initial()) throw new IllegalStateException("non-initial compiled root resume");
                                started = true;
                            } else {
                                if (!waiting || resume.initial()) throw new IllegalStateException("stale compiled root resume");
                                waiting = false;
                                if (resume.failure() != null) {
                                    Throwable cause = OresFuture.unwrap(resume.failure());
                                    if (cause instanceof Exception checked) throw checked;
                                    if (cause instanceof Error error) throw error;
                                    throw new IllegalStateException("compiled root await failed", cause);
                                }
                            }
                            while (true) {
                                switch (pc) {
                %s                    default -> throw new IllegalStateException("compiled root already retired");
                                }
                            }
                        }
                    }
                }
                """;
        Map<String, String> digests = new LinkedHashMap<>();
        graph.build().units().forEach((id, compiled) -> digests.put(id, compiled.sourceDigest()));
        String digest = NamespaceArtifactIdentity.sourceDigest(template + new java.util.TreeMap<>(digests)
                + declarations + cleanup + cases + descriptors);
        String name = "HttpRoot_" + digest;
        String binaryName = PACKAGE + "." + name;
        addSource(sources, binaryName, template.formatted(PACKAGE, name, name,
                String.join(", ", descriptors), entry, declarations, cleanup, cases));
        return new Generated(binaryName, sources, digests, labels.size(), actors.size());
    }

    private static void rejectBuiltinShadowing(Ast.Program program) {
        java.util.Set<String> names = java.util.Set.of("http", "stdio");
        boolean imports = program.imports().stream().anyMatch(imported -> imported.wildcard()
                || imported.names().stream().anyMatch(name -> names.contains(ImportRules.localName(imported, name)))
                || imported.namespace() != null && names.contains(imported.namespace()));
        boolean declarations = program.modules().stream().anyMatch(module -> names.contains(module.name())
                || module.declarations().stream().anyMatch(declaration ->
                        declaration instanceof Ast.FunctionDecl fn && names.contains(fn.name())
                        || declaration instanceof Ast.ClassDecl c && names.contains(c.name())
                        || declaration instanceof Ast.FieldDecl field && names.contains(field.name())));
        if (imports || declarations || program.namespace() != null && names.contains(program.namespace()))
            throw unsupported("ambiguous compiled root builtin binding");
    }

    private int allocate() {
        if (nextLabel == MAX_LABELS) throw unsupported("root label budget exceeded");
        return nextLabel++;
    }
    private int label(String code) { int id = allocate(); labels.put(id, code); return id; }
    private static String jump(int id) { return "pc = " + id + "; continue;"; }

    private int block(List<Ast.Stmt> body, int offset, Map<String, Local> scope, int after,
                      Loop loop, Type result, int depth) {
        if (depth > MAX_DEPTH || body.size() > MAX_LOCALS)
            throw unsupported("root block nesting or statement budget exceeded");
        if (offset == body.size()) return after;
        Ast.Stmt stmt = body.get(offset);
        int id = allocate();
        if (stmt instanceof Ast.BindingStmt binding) {
            if (binding.initializer() == null || binding.inferredTypeName() != null || scope.containsKey(binding.name()))
                throw unsupported("unsupported root binding " + binding.name());
            Ast.Expr init = binding.initializer();
            boolean awaits = init instanceof Ast.AwaitExpr;
            if (init instanceof Ast.AwaitExpr awaited && awaited.coreAdapter())
                throw unsupported("unsupported core await adapter");
            Value initializer = awaits ? awaitValue(((Ast.AwaitExpr)init).expression(), scope)
                    : expression(init, scope, 0);
            Type type = awaits ? awaitedType(initializer) : initializer.type;
            if (!awaits && type.kind.affine && (init instanceof Ast.NameExpr
                    || init instanceof Ast.RuntimeCallExpr op && !op.operation().equals("take")))
                throw unsupported("root affine binding requires an actual owner transfer");
            if (type == VOID || binding.declaredType() != null && !sourceType(binding.declaredType()).equals(type))
                throw unsupported("root binding type mismatch " + binding.name());
            if (fields.size() == MAX_LOCALS) throw unsupported("root local budget exceeded");
            Local local = new Local("v" + fields.size(), type, binding.kind() == Ast.BindingKind.LET);
            fields.add(local);
            Map<String, Local> nextScope = new LinkedHashMap<>(scope);
            nextScope.put(binding.name(), local);
            int next = block(body, offset + 1, nextScope, after, loop, result, depth);
            if (awaits) {
                int resumed = label(local.assign(resumedValue(type)) + " " + jump(next));
                labels.put(id, park(resumed, initializer.code));
            } else labels.put(id, local.assign(initializer.code) + " " + jump(next));
            return id;
        }
        if (stmt instanceof Ast.ReturnStmt ret) {
            Value value = ret.value() == null ? new Value(VOID, "") : expression(ret.value(), scope, 0);
            require(result, value.type);
            String exit = result == VOID ? "0" : "Math.toIntExact(" + value.code + ")";
            labels.put(id, "int exit = " + exit + "; retireLocals(); pc = -1; return OresScheduler.done(exit);");
            return id;
        }
        if (stmt instanceof Ast.BreakStmt || stmt instanceof Ast.ContinueStmt) {
            if (loop == null) throw unsupported("root control exit outside loop");
            labels.put(id, jump(stmt instanceof Ast.BreakStmt ? loop.leave : loop.head));
            return id;
        }
        if (stmt instanceof Ast.IfStmt conditional) {
            int next = block(body, offset + 1, scope, after, loop, result, depth);
            StringBuilder select = new StringBuilder();
            for (Ast.IfBranch branch : conditional.branches()) {
                Value test = expression(branch.condition(), scope, 0); require(BOOL, test.type);
                int branchHead = block(branch.body(), 0, new LinkedHashMap<>(scope), next, loop, result, depth + 1);
                select.append("if (").append(test.code).append(") { ").append(jump(branchHead)).append(" } ");
            }
            int otherwise = block(conditional.elseBody(), 0, new LinkedHashMap<>(scope), next, loop, result, depth + 1);
            labels.put(id, select + jump(otherwise));
            return id;
        }
        if (stmt instanceof Ast.LoopStmt repeated) {
            if (repeated.body().isEmpty() || !parksAtHead(repeated.body().getFirst()))
                throw unsupported("root loop must begin with an explicit await or cooperate");
            int next = block(body, offset + 1, scope, after, loop, result, depth);
            int leave = allocate();
            int fieldStart = fields.size();
            int bodyHead = block(repeated.body(), 0, new LinkedHashMap<>(scope), id,
                    new Loop(id, leave), result, depth + 1);
            StringBuilder clear = new StringBuilder();
            for (Local local : fields.subList(fieldStart, fields.size())) {
                if (local.type.kind.affine || local.type == TEXT) clear.append(local.name).append(" = null; ");
            }
            labels.put(id, clear + jump(bodyHead));
            labels.put(leave, clear + jump(next));
            return id;
        }
        if (stmt instanceof Ast.BlockStmt nested && !nested.localStreamTerminal()) {
            int next = block(body, offset + 1, scope, after, loop, result, depth);
            int head = block(nested.body(), 0, new LinkedHashMap<>(scope), next, loop, result, depth + 1);
            labels.put(id, jump(head)); return id;
        }
        if (!(stmt instanceof Ast.ExprStmt statement))
            throw unsupported("unsupported root statement " + stmt.getClass().getSimpleName());
        Ast.Expr expr = statement.expression();
        int next = block(body, offset + 1, scope, after, loop, result, depth);
        if (isCooperate(expr)) {
            labels.put(id, "pc = " + next + "; waiting = true; return OresScheduler.cooperate();");
        } else if (expr instanceof Ast.AwaitExpr await && !await.coreAdapter()) {
            Value wait = awaitValue(await.expression(), scope);
            require(VOID, awaitedType(wait));
            labels.put(id, park(next, wait.code));
        } else if (expr instanceof Ast.AssignExpr assignment && assignment.target() instanceof Ast.NameExpr name) {
            Local local = local(scope, name.name());
            if (!local.rebind || local.type.kind.affine) throw unsupported("unsupported root rebinding");
            Ast.Expr value = assignment.value();
            if (value instanceof Ast.RuntimeCallExpr transfer && transfer.operation().equals("$binding_transfer")
                    && transfer.arguments().size() == 1) value = transfer.arguments().getFirst();
            Value replacement = expression(value, scope, 0); require(local.type, replacement.type);
            labels.put(id, local.assign(replacement.code) + " " + jump(next));
        } else {
            Value value = expression(expr, scope, 0);
            if (isPrint(expr)) {
                require(VOID, awaitedType(value));
                labels.put(id, park(next, value.code));
            } else {
                require(VOID, value.type);
                labels.put(id, value.code + "; " + jump(next));
            }
        }
        return id;
    }

    private static boolean parksAtHead(Ast.Stmt statement) {
        return statement instanceof Ast.BindingStmt binding && binding.initializer() instanceof Ast.AwaitExpr
                || statement instanceof Ast.ExprStmt e && (e.expression() instanceof Ast.AwaitExpr || isCooperate(e.expression()));
    }
    private static boolean isCooperate(Ast.Expr expr) {
        return expr instanceof Ast.RuntimeCallExpr op && op.operation().equals("cooperate") && op.arguments().isEmpty();
    }
    private static boolean isPrint(Ast.Expr expr) {
        return expr instanceof Ast.CallExpr call && call.callee() instanceof Ast.MemberExpr method
                && method.receiver() instanceof Ast.NameExpr owner && owner.name().equals("stdio")
                && method.member().equals("println");
    }
    private static String park(int next, String expression) {
        return "pc = " + next + "; waiting = true; return OresScheduler.await(" + expression + ");";
    }
    private Value awaitValue(Ast.Expr expr, Map<String, Local> scope) {
        if (expr instanceof Ast.NameExpr name) {
            Local local = local(scope, name.name());
            if (local.type.kind != Kind.FUTURE) throw unsupported("await requires a typed root future");
            return new Value(local.type, local.name + ".take()");
        }
        return expression(expr, scope, 0);
    }

    private static Type awaitedType(Value value) {
        if (value.type.kind != Kind.FUTURE) throw unsupported("await requires a typed root future");
        return switch (value.type.payload) {
            case EXCHANGE -> EXCHANGE;
            case VOID -> VOID;
            default -> throw unsupported("unsupported root await payload");
        };
    }
    private static String resumedValue(Type type) {
        if (type != EXCHANGE) throw unsupported("unsupported resumed binding");
        return "(NativeHttp.Exchange) Objects.requireNonNull(resume.value())";
    }
    private static Local local(Map<String, Local> scope, String name) {
        Local local = scope.get(name);
        if (local == null) throw unsupported("unresolved root local " + name);
        return local;
    }

    private Value expression(Ast.Expr expr, Map<String, Local> scope, int depth) {
        if (depth > MAX_DEPTH) throw unsupported("root expression nesting budget exceeded");
        if (expr instanceof Ast.NameExpr name) {
            Local local = local(scope, name.name());
            return new Value(local.type, local.read());
        }
        if (expr instanceof Ast.LiteralExpr literal) {
            if (literal.value() instanceof Long n) return new Value(INT, n + "L");
            if (literal.value() instanceof Boolean b) return new Value(BOOL, b.toString());
            if (literal.value() instanceof String s) return new Value(TEXT, quote(s));
        }
        if (expr instanceof Ast.RuntimeCallExpr op && op.arguments().size() == 1) {
            if (op.operation().equals("borrow")) return expression(op.arguments().getFirst(), scope, depth + 1);
            if (op.operation().equals("take") && op.arguments().getFirst() instanceof Ast.NameExpr name) {
                Local local = local(scope, name.name());
                if (!local.type.kind.affine) throw unsupported("root take requires an affine owner");
                return new Value(local.type, local.name + ".take()");
            }
        }
        if (expr instanceof Ast.UnaryExpr unary) {
            Value value = expression(unary.operand(), scope, depth + 1);
            return switch (unary.operator()) {
                case "!" -> { require(BOOL, value.type); yield new Value(BOOL, "!(" + value.code + ")"); }
                case "-" -> { require(INT, value.type); yield new Value(INT, "Math.negateExact(" + value.code + ")"); }
                default -> throw unsupported("root unary operator");
            };
        }
        if (expr instanceof Ast.BinaryExpr binary) {
            Value left = expression(binary.left(), scope, depth + 1), right = expression(binary.right(), scope, depth + 1);
            require(left.type, right.type); String l = left.code, r = right.code;
            return switch (binary.operator()) {
                case "eq", "neq" -> {
                    if (left.type != TEXT && left.type != INT && left.type != BOOL) throw unsupported("root equality domain");
                    String eq = left.type == TEXT ? "Objects.equals(" + l + ", " + r + ")" : "(" + l + " == " + r + ")";
                    yield new Value(BOOL, binary.operator().equals("neq") ? "!(" + eq + ")" : eq);
                }
                case "+" -> {
                    if (left.type == TEXT) yield new Value(TEXT, "(" + l + " + " + r + ")");
                    require(INT, left.type); yield new Value(INT, "Math.addExact(" + l + ", " + r + ")");
                }
                case "-", "*", "/" -> {
                    require(INT, left.type);
                    String operator = switch (binary.operator()) {
                        case "-" -> "subtractExact"; case "*" -> "multiplyExact"; default -> "divideExact";
                    };
                    yield new Value(INT, "Math." + operator + "(" + l + ", " + r + ")");
                }
                case "<", "<=", ">", ">=" -> { require(INT, left.type); yield new Value(BOOL, "(" + l + " " + binary.operator() + " " + r + ")"); }
                case "&&", "||" -> { require(BOOL, left.type); yield new Value(BOOL, "(" + l + " " + binary.operator() + " " + r + ")"); }
                default -> throw unsupported("unsupported root binary operator");
            };
        }
        if (expr instanceof Ast.MemberExpr member) {
            Value receiver = expression(member.receiver(), scope, depth + 1);
            return property(receiver, member.member());
        }
        if (expr instanceof Ast.CallExpr call && !call.typeArgumentsPresent()
                && call.origin() == Ast.CallOrigin.DIRECT && call.callee() instanceof Ast.MemberExpr member) {
            if (member.receiver() instanceof Ast.NameExpr owner && !scope.containsKey(owner.name())) {
                if (owner.name().equals("http")) {
                    if (member.member().equals("handler") && call.arguments().size() == 1
                            && call.arguments().getFirst() instanceof Ast.LiteralExpr literal
                            && literal.value() instanceof String name) {
                        demandActor(name);
                        return new Value(HANDLER, "host.handler(" + quote(name) + ")");
                    }
                    if (member.member().equals("listen")) {
                        List<Value> args = arguments(call, scope, depth, TEXT, INT, INT, INT, INT);
                        return new Value(SERVER, "host.listen(" + join(args) + ")");
                    }
                    throw unsupported("unsupported root http operation");
                }
                if (owner.name().equals("stdio") && member.member().equals("println")
                        && call.arguments().size() == 1) {
                    Value value = expression(call.arguments().getFirst(), scope, depth + 1);
                    if (value.type != TEXT && value.type != INT && value.type != BOOL)
                        throw unsupported("root stdout accepts a scalar");
                    return new Value(future(Kind.VOID), "host.line(String.valueOf(" + value.code + "))");
                }
            }
            Value receiver = expression(member.receiver(), scope, depth + 1);
            return method(receiver, member.member(), call, scope, depth);
        }
        throw unsupported("unsupported root expression " + expr.getClass().getSimpleName());
    }

    private Value property(Value receiver, String name) {
        String code = "(" + receiver.code + ").";
        if (receiver.type == SERVER) return switch (name) {
            case "port", "accepted", "completed", "rejected", "active" -> new Value(INT, "(long)" + code + name + "()");
            default -> throw unsupported("unsupported server property " + name);
        };
        if (receiver.type == HANDLER) return switch (name) {
            case "created", "reused" -> new Value(INT, code + name + "()");
            case "isolated" -> new Value(BOOL, code + "isolated()");
            default -> throw unsupported("unsupported handler property " + name);
        };
        if (receiver.type == EXCHANGE) return switch (name) {
            case "method", "target" -> new Value(TEXT, code + name + "()");
            case "path_size" -> new Value(INT, "(long)" + code + "pathSize()");
            case "can_respond" -> new Value(BOOL, code + "canRespond()");
            default -> throw unsupported("unsupported exchange property " + name);
        };
        throw unsupported("unsupported root receiver property");
    }

    private Value method(Value receiver, String name, Ast.CallExpr call, Map<String, Local> scope, int depth) {
        String code = "(" + receiver.code + ").";
        if (receiver.type == SERVER) return switch (name) {
            case "accept" -> {
                arguments(call, scope, depth);
                yield new Value(future(Kind.EXCHANGE), code + "accept()");
            }
            case "shutdown" -> {
                List<Value> args = arguments(call, scope, depth, INT);
                yield new Value(future(Kind.VOID), code + "shutdown(" + integer(args.getFirst()) + ")");
            }
            default -> throw unsupported("unsupported server method " + name);
        };
        if (receiver.type == HANDLER) return switch (name) {
            case "pooled" -> {
                List<Value> args = arguments(call, scope, depth, INT);
                yield new Value(HANDLER, code + "pooled(" + integer(args.getFirst()) + ")");
            }
            case "dispatch" -> {
                List<Value> args = arguments(call, scope, depth, EXCHANGE);
                yield new Value(VOID, code + "dispatch(" + join(args) + ")");
            }
            default -> throw unsupported("unsupported handler method " + name);
        };
        if (receiver.type == EXCHANGE) return switch (name) {
            case "respond" -> {
                List<Value> args = arguments(call, scope, depth, INT, TEXT, TEXT);
                yield new Value(future(Kind.VOID), code + "respond(" + integer(args.get(0))
                        + ", " + args.get(1).code + ", " + args.get(2).code + ")");
            }
            case "header" -> {
                List<Value> args = arguments(call, scope, depth, TEXT);
                yield new Value(TEXT, code + "header(" + join(args) + ")");
            }
            case "set_header" -> {
                List<Value> args = arguments(call, scope, depth, TEXT, TEXT);
                yield new Value(VOID, code + "setHeader(" + join(args) + ")");
            }
            default -> throw unsupported("unsupported exchange method " + name);
        };
        throw unsupported("unsupported root receiver method");
    }

    private List<Value> arguments(Ast.CallExpr call, Map<String, Local> scope, int depth, Type... expected) {
        if (call.arguments().size() != expected.length) throw unsupported("root call arity mismatch");
        List<Value> values = new ArrayList<>();
        for (int index = 0; index < expected.length; index++) {
            Value value = expression(call.arguments().get(index), scope, depth + 1);
            require(expected[index], value.type); values.add(value);
        }
        return values;
    }

    private void demandActor(String name) {
        if (actors.containsKey(name)) return;
        var program = graph.build().units().get(unit).program();
        List<Ast.ClassDecl> candidates = program.modules().stream()
                .flatMap(module -> module.declarations().stream())
                .filter(declaration -> declaration instanceof Ast.ClassDecl c && c.name().equals(name)
                        && c.actorKind() != Ast.ActorKind.NONE)
                .map(declaration -> (Ast.ClassDecl)declaration).toList();
        if (candidates.size() != 1) throw unsupported("unknown or ambiguous source actor " + name);
        Ast.ClassDecl actor = candidates.getFirst();
        var generated = HttpReceiveAotCompiler.generateLinked(graph, unit, actor.name());
        actors.put(name, new Actor(name, actor.name(), actor.actorKind(), generated));
    }

    private static Type sourceType(Ast.TypeRef ref) {
        if (ref == null || ref.isBorrow() || ref.inferArguments()) throw unsupported("unresolved root source type");
        if (ref.name().equals("Future") && ref.arguments().size() == 1)
            return future(sourceType(ref.arguments().getFirst()).kind);
        if (!ref.arguments().isEmpty()) throw unsupported("unsupported root generic type");
        return switch (ref.name()) {
            case "int" -> INT; case "bool" -> BOOL; case "String", "string" -> TEXT;
            case "void" -> VOID; case "HttpServer" -> SERVER; case "HttpHandler" -> HANDLER; case "HttpExchange" -> EXCHANGE;
            default -> throw unsupported("unsupported root type " + ref.name());
        };
    }
    private static String integer(Value value) { require(INT, value.type); return "Math.toIntExact(" + value.code + ")"; }
    private static String join(List<Value> values) { return String.join(", ", values.stream().map(Value::code).toList()); }
    private static String quote(String text) { return StaticJavaAotSupport.quote(text); }
    private static void require(Type expected, Type actual) {
        if (!expected.equals(actual)) throw unsupported("expected " + expected + ", got " + actual);
    }
    private static void addSource(Map<String, String> sources, String name, String content) {
        String previous = sources.putIfAbsent(name, content);
        if (previous != null && !previous.equals(content)) throw unsupported("conflicting generated class identity");
    }
    private static IllegalArgumentException unsupported(String reason) {
        return new IllegalArgumentException("ATTO_HTTP_ROOT_AOT: " + reason);
    }
}

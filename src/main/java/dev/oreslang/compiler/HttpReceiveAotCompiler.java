package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.imports.ImportRules;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.SharedCodeImageStore;
import dev.oreslang.runtime.SealedScalarState;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Closed, statically dispatched HTTP receive classfile lowering.
 * The production source graph is checked first. Only stateless ordinary
 * actors, straight-line HTTP operations, scalar header branches, bounded
 * cooperative member calls and typed terminal response helpers are admitted. The generated receive is an actual scheduler Task with
 * explicit resume labels. No guest parser, AST evaluator, or runtime
 * compiler is needed by the generated class. Whole-program AOT linking and
 * native-image execution are separate from this classfile stage.
 */
public final class HttpReceiveAotCompiler {
    private static final String GENERATED_PACKAGE = "dev.oreslang.generated";
    private static final String PREFIX = "ATTO_HTTP_RECEIVE_AOT: ";
    private static final int MAX_STATEMENTS = 64;
    private static final int MAX_HELPERS = 32;

    private enum Kind {
        TEXT("String"), INT("long"), BOOL("boolean"), EXCHANGE("NativeHttp.Exchange"),
        BODY("OresFuture<Object>"), RESPONSE("OresFuture<Object>"), NOMINAL(null), VOID("void");
        final String javaType;
        Kind(String javaType) { this.javaType = javaType; }
        boolean affine() { return this == EXCHANGE || this == BODY || this == RESPONSE; }
    }
    private record Local(Kind kind, String javaName, StaticNominalAotCompiler.NominalAbi nominal) {
        String javaType() { return nominal == null ? kind.javaType : nominal.javaType(); }
    }
    private record Expr(Kind kind, String java, List<String> after, StaticNominalAotCompiler.NominalAbi nominal) {
        Expr(Kind kind, String java, List<String> after) { this(kind, java, after, null); }
    }
    private record UnitModule(String unit, Ast.ModuleDecl module) { }
    private record Helper(UnitModule owner, Ast.FunctionDecl fn) { }
    private record Terminal(Helper helper, StaticNominalAotCompiler.NominalAbi nominal) { }

    public record Generated(String javaSource, String binaryName, String actorName,
                            String entrySourceDigest, Map<String, String> sourceDigests,
                            int suspensionCount, int helperCount,
                            Ast.Program checkedEntry, Map<String, String> linkedJavaSources) {
        public Generated {
            sourceDigests = Map.copyOf(sourceDigests);
            linkedJavaSources = Map.copyOf(linkedJavaSources);
        }
        /** Host build/link metadata only. Does not publish or evaluate guest code. */
        public SharedCodeImageStore.CodeImage publishImage(SharedCodeImageStore store, String id) {
            return store.publish(id, checkedEntry);
        }
    }

    public static Generated generate(Path entry, String actorName,
                                     Map<String, String> environment) throws IOException {
        var graph = LinkedProgramRunner.validateStaticSourceGraph(entry, environment);
        String id = entry.toAbsolutePath().normalize().toString().replace('\\', '/');
        var unit = graph.build().units().get(id);
        if (unit == null) throw unsupported("missing checked entry unit");
        return new HttpReceiveAotCompiler(graph).generate(id, actorName);
    }

    static Generated generateLinked(LinkedProgramRunner.StaticSourceGraph graph, String unit, String actorName) {
        return new HttpReceiveAotCompiler(graph).generate(unit, actorName);
    }

    /** Emit verified Java source and classfiles using build-time javac only. */
    public static Generated compile(Path entry, String actorName, Map<String, String> environment,
                                    Path output) throws IOException {
        Generated generated = generate(entry, actorName, environment);
        Map<String, String> sources = new LinkedHashMap<>(generated.linkedJavaSources());
        sources.put(generated.binaryName(), generated.javaSource());
        StaticJavaAotSupport.compile(sources, output);
        return generated;
    }

    private final LinkedProgramRunner.StaticSourceGraph graph;
    private final Map<Terminal, String> helperNames = new LinkedHashMap<>();
    private final Set<Terminal> activeHelpers = new HashSet<>();
    private final Map<Helper, StaticNominalAotCompiler.Generated> pureHelpers = new LinkedHashMap<>();
    private final StringBuilder helperCode = new StringBuilder();
    private final Map<String, String> digests = new LinkedHashMap<>();

    private HttpReceiveAotCompiler(LinkedProgramRunner.StaticSourceGraph graph) { this.graph = graph; }

    private Generated generate(String unit, String actorName) {
        var checked = graph.build().units().get(unit);
        List<UnitModule> owners = checked.program().modules().stream()
                .filter(m -> m.declarations().stream().anyMatch(d -> d instanceof Ast.ClassDecl c
                        && c.name().equals(actorName))).map(m -> new UnitModule(unit, m)).toList();
        if (owners.size() != 1) throw unsupported("actor identity is missing or ambiguous");
        UnitModule owner = owners.getFirst();
        var matching = owner.module().declarations().stream().filter(d -> d instanceof Ast.ClassDecl c
                && c.name().equals(actorName)).map(d -> (Ast.ClassDecl) d).toList();
        if (matching.size() != 1) throw unsupported("ambiguous actor declaration");
        Ast.ClassDecl actor = matching.getFirst();
        if (actor.actorConcurrency().unaryHttp()) {
            if (shadowsHttp(owner)) throw unsupported("ambiguous builtin HTTP binding");
            return HttpUnaryAotCompiler.generate(graph, unit, actor);
        }
        boolean sealed = !actor.sealedStateFields().isEmpty();
        if (sealed) SealedScalarState.validateActor(actor);
        if (!(actor.actorKind() == Ast.ActorKind.SHARED || actor.actorKind() == Ast.ActorKind.PRIVATE)
                || actor.isAbstract() || actor.constructor() != null || !actor.fields().isEmpty()
                || !actor.parents().isEmpty()
                || !actor.interfaces().isEmpty() || !actor.genericParameters().isEmpty()
                || !actor.annotations().isEmpty() || actor.actorMessageContract().declared()
                || actor.actorConcurrency().transport() != Ast.ActorTransport.GENERIC
                || actor.actorConcurrency().messageConcurrency() != 1
                || actor.actorConcurrency().requestConcurrency() != 1
                || actor.methods().size() > MAX_HELPERS) throw unsupported("unsupported actor declaration");
        var receives = actor.methods().stream().filter(m -> m.name().equals("receive")).toList();
        if (receives.size() != 1) throw unsupported("missing or ambiguous receive");
        Ast.MethodDecl method = receives.getFirst();
        if (!method.name().equals("receive") || method.isStatic() || method.isAbstract()
                || method.async() || !method.suspends() || method.critical() || method.structural()
                || method.explicitReceiverType() != null || !method.genericParameters().isEmpty()
                || !stateAnnotations(method, sealed) || !method.effects().equals(Ast.EffectSpec.none())
                || !type(method.returnType(), "void") || method.parameters().size() != 1
                || method.parameters().stream().anyMatch(p -> p.structural() || p.mutable() || p.consuming())
                || !type(method.parameters().getFirst().type(), "ActorMail", "String"))
            throw unsupported("expected susp receive(ActorMail<String>) returning void");
        if (shadowsHttp(owner) || method.parameters().getFirst().name().equals("http")
                || method.parameters().getFirst().name().equals("self"))
            throw unsupported("ambiguous builtin HTTP binding");
        addDigest(unit);
        Frame frame = new Frame(owner, method.parameters().getFirst().name(), true);
        if (sealed) frame.sealedActor = actor;
        String startup = "";
        boolean hasStartup = false;
        for (Ast.MethodDecl member : actor.methods()) {
            if (member == method) continue;
            if (sealed && member.name().equals("on_start") && !hasStartup) {
                Frame init = new Frame(owner, "", false);
                init.sealedActor = actor;
                init.startup(member);
                startup = init.code.toString();
                hasStartup = true;
            } else frame.addCooperativeMember(member);
        }
        int pc = frame.receive(method.body());
        String actorKind = actor.actorKind().name();
        String actorLiteral = quote(actorName);
        boolean serial = actor.actorConcurrency().serialReceive();
        // The class name covers the generated semantics and all exact checked
        // units, so different actors can be linked in one static application.
        Map<String, String> checkedDigests = new java.util.TreeMap<>();
        graph.build().units().forEach((id, checkedUnit) -> checkedDigests.put(id, checkedUnit.sourceDigest()));
        String template = """
                package %s;
                import dev.oreslang.runtime.*;
                public final class %s implements ActorRuntime.ActorCodeExecutor {
                    private final SharedCodeImageStore.CodeImage image;
                    private final NativeHttp http;
                    public %s(SharedCodeImageStore.CodeImage image, NativeHttp http) {
                        this.image = java.util.Objects.requireNonNull(image);
                        this.http = java.util.Objects.requireNonNull(http);
                    }
                    /** Trusted static launcher entry; no source program or AST is installed. */
                    public static ActorRuntime.ActorCodeExecutor install(SharedCodeImageStore store, NativeHttp http) {
                        return new %s(store.publishCompiled(%s.class.getName(), "%s"), http);
                    }
                    @Override public SharedCodeImageStore.CodeImage codeImage() { return image; }
                    private record State(ActorRuntime.ActorId ownerActorId%s)
                            implements ActorRuntime.ActorOwnedGuestState {
                        @Override public boolean serialReceive() { return %s; }
                        @Override public boolean reentrantSourceReceive() { return %s; }%s
                    }
                    @Override public ActorRuntime.ActorOwnedGuestState initializeActor(String type,
                            ActorRuntime.ActorContext<Object> context) {
                        if (!type.equals(%s) || context.kind() != ActorRuntime.ActorKind.%s
                                || context.codeImage().orElse(null) != image)
                            throw new SecurityException("compiled HTTP actor identity mismatch");
                        %s
                    }
                    @Override public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState raw,
                            ActorRuntime.ActorInboxMail<Object> mail, ActorRuntime.ActorContext<Object> context) {
                        if (!type.equals(%s) || !(raw instanceof State state)
                                || !state.ownerActorId().equals(context.self().id())
                                || !mail.recipient().equals(context.self().id())
                                || !(mail.value() instanceof String token))
                            throw new SecurityException("compiled HTTP actor receive authority mismatch");
                        ActorRuntime runtime = context.runtime();
                        var result = runtime.startActorReceiveTask(new Receive(http, runtime, token%s));
                        runtime.ownCurrentActorFuture(result);
                        runtime.suspendCurrentUserMailboxUntil(result);
                    }
                    private static final class Receive implements OresScheduler.CleanupAwareTask<Object> {
                        private final NativeHttp http;
                        private final ActorRuntime runtime;
                        private String token;%s
                        private int pc;
                        private final int logicalQuota = LogicalStackQuota.heapCallQuota();
                        private final int logicalDepth = LogicalStackQuota.chargeHeapCall();
                        private final TaskContext taskContext = TaskContext.current();
                        Receive(NativeHttp http, ActorRuntime runtime, String token%s) {%s
                            this.http = http; this.runtime = runtime; this.token = token;
                        }
                %s
                        @Override public OresScheduler.Step<Object> resume(OresScheduler.Resume resume) throws Exception {
                            var previous = TaskContext.install(taskContext);
                            var quota = LogicalStackQuota.enterHeapTurn(logicalDepth, logicalQuota);
                            try {
                                return resumeTurn(resume);
                            } finally {
                                LogicalStackQuota.exitHeapTurn(quota);
                                TaskContext.install(previous);
                            }
                        }
                        private OresScheduler.Step<Object> resumeTurn(OresScheduler.Resume resume) throws Exception {
                            if (OresScheduler.cancellationCleanupTurn()) {
                                token = null;
                %s
                                pc = -1;
                                return OresScheduler.done(null);
                            }
                            if (resume.failure() != null) {
                                Throwable failure = OresFuture.unwrap(resume.failure());
                                if (failure instanceof Exception exception) throw exception;
                                if (failure instanceof Error error) throw error;
                                throw new IllegalStateException("compiled HTTP receive failed", failure);
                            }
                            if (resume.initial() != (pc == 0))
                                throw new IllegalStateException("compiled HTTP continuation phase mismatch");
                            switch (pc) {
                %s
                                default: throw new IllegalStateException("compiled HTTP continuation already retired");
                            }
                        }
                    }
                %s
                }
                """;
        String stateComponent = sealed ? ", CompiledScalarState state" : "";
        String stateMethods = sealed ? "\n        @Override public CompiledScalarState compiledScalarState() { return state; }\n"
                + "        @Override public void releaseState() { state.close(); }" : "";
        String initialize = sealed ? stateInitialization(actor, serial) + "\n        try {\n" + startup
                + "\n            return new State(context.self().id(), state);\n"
                + "        } catch (RuntimeException | Error failure) { state.close(); throw failure; }"
                : "return new State(context.self().id());";
        String identity = NamespaceArtifactIdentity.sourceDigest(actorName + template + initialize
                + checkedDigests.values().stream().sorted().toList() + frame.code.toString() + helperCode);
        String className = "HttpReceive_" + identity;
        String code = template.formatted(GENERATED_PACKAGE, className, className, className, className, identity,
                stateComponent, serial, !serial, stateMethods, actorLiteral, actorKind, initialize, actorLiteral,
                sealed ? ", state.state()" : "", sealed ? "\n        private final CompiledScalarState state;" : "",
                stateComponent, sealed ? "\n            this.state = state;" : "", frame.fields, frame.cleanup,
                frame.code, helperCode);
        Map<String, String> linked = new LinkedHashMap<>();
        pureHelpers.values().forEach(p -> linked.put(p.binaryName(), p.javaSource()));
        return new Generated(code, GENERATED_PACKAGE + "." + className, actorName, checked.sourceDigest(), digests, pc,
                helperNames.size() + pureHelpers.size(), checked.program(), linked);
    }

    private static boolean stateAnnotations(Ast.MethodDecl method, boolean sealed) {
        return method.annotations().stream().allMatch(a -> sealed && a.arguments().isEmpty()
                && Set.of(SealedScalarState.READ_AUTHORITY, SealedScalarState.WRITE_AUTHORITY).contains(a.name()));
    }

    private static String stateInitialization(Ast.ClassDecl actor, boolean serial) {
        List<String> entries = new ArrayList<>(), immutable = new ArrayList<>();
        for (Ast.ProtectedStateField field : actor.sealedStateFields()) {
            if (!(field.initializer() instanceof Ast.LiteralExpr literal)) throw unsupported("sealed scalar initializer");
            String java;
            if (type(field.type(), "int") && literal.value() instanceof Long number) java = number + "L";
            else if (type(field.type(), "bool") && literal.value() instanceof Boolean flag) java = flag.toString();
            else if ((type(field.type(), "String") || type(field.type(), "string")) && literal.value() instanceof String text)
                java = quote(text);
            else throw unsupported("only compiler-verified scalar state is admitted");
            entries.add("java.util.Map.entry(" + quote(field.name()) + ", " + java + ")");
            if (!field.rebindable()) immutable.add(quote(field.name()));
        }
        return "CompiledScalarState state = CompiledScalarState.allocate(image, type, java.util.Map.ofEntries("
                + String.join(", ", entries) + "), java.util.Set.of(" + String.join(", ", immutable) + "), " + serial + ");";
    }

    private boolean shadowsHttp(UnitModule owner) { return shadowsBuiltin(owner, "http"); }

    private boolean shadowsBuiltin(UnitModule owner, String builtin) {
        Ast.Program program = graph.build().units().get(owner.unit).program();
        boolean imported = program.imports().stream().anyMatch(i -> i.wildcard()
                || builtin.equals(i.namespace())
                || i.names().stream().anyMatch(n -> builtin.equals(ImportRules.localName(i, n))));
        return imported || builtin.equals(program.namespace()) || program.modules().stream().anyMatch(m -> m.name().equals(builtin)
                || m.declarations().stream().anyMatch(d -> d instanceof Ast.FieldDecl f && f.name().equals(builtin)
                        || d instanceof Ast.FunctionDecl fn && fn.name().equals(builtin)
                        || d instanceof Ast.ClassDecl c && c.name().equals(builtin)));
    }

    private void addDigest(String unit) {
        digests.put(unit, graph.build().units().get(unit).sourceDigest());
    }

    private final class Frame {
        final UnitModule owner;
        final String mail;
        final boolean receiving;
        Ast.ClassDecl sealedActor;
        final Map<String, Local> locals = new LinkedHashMap<>();
        final Set<String> moved = new HashSet<>();
        final Map<String, Expr> cooperativeMembers = new LinkedHashMap<>();
        final StringBuilder fields = new StringBuilder(), cleanup = new StringBuilder(), code = new StringBuilder();
        int nextLocal;
        int nextPc;
        boolean claimed;
        boolean ended;
        boolean responseAwaited;

        Frame(UnitModule owner, String mail, boolean receiving) {
            this.owner = owner; this.mail = mail; this.receiving = receiving;
        }
        void startup(Ast.MethodDecl method) {
            if (method.isStatic() || method.isAbstract() || method.async() || method.suspends()
                    || method.critical() || method.structural() || method.explicitReceiverType() != null
                    || !method.genericParameters().isEmpty() || !method.parameters().isEmpty()
                    || !stateAnnotations(method, true) || !method.effects().equals(Ast.EffectSpec.none())
                    || !type(method.returnType(), "void") || method.body().size() > MAX_STATEMENTS)
                throw unsupported("unsupported sealed lifecycle method");
            for (Ast.Stmt stmt : method.body()) {
                if (stmt instanceof Ast.BindingStmt binding && binding.kind() != Ast.BindingKind.LET
                        && binding.initializer() != null && binding.inferredTypeName() == null) {
                    Expr value = expression(binding.initializer(), 0);
                    if (value.kind != Kind.TEXT && value.kind != Kind.INT && value.kind != Kind.BOOL || !value.after.isEmpty())
                        throw unsupported("sealed lifecycle scalar initializer");
                    Local local = bind(binding.name(), value.kind);
                    statement("var " + local.javaName + " = " + value.java + ";");
                } else if (stmt instanceof Ast.ExprStmt expression
                        && expression.expression() instanceof Ast.RuntimeCallExpr guard && SealedScalarState.isGuard(guard.operation())) {
                    Expr value = expression(guard, 0);
                    require(value, Kind.VOID);
                    statement(value.java + ";");
                } else if (!(stmt instanceof Ast.ReturnStmt ret && ret.value() == null && stmt == method.body().getLast())) {
                    throw unsupported("unsupported sealed lifecycle statement");
                }
            }
        }
        void addCooperativeMember(Ast.MethodDecl member) {
            if (member.visibility() != Ast.Visibility.PRIVATE || member.isStatic() || member.isAbstract()
                    || member.async() || !member.suspends()
                    || member.critical() || member.structural() || member.explicitReceiverType() != null
                    || !member.genericParameters().isEmpty() || !member.parameters().isEmpty()
                    || !member.annotations().isEmpty() || !member.effects().equals(Ast.EffectSpec.none())
                    || member.name().equals("tear_down") || member.name().equals("init")
                    || member.body().size() != 2 || !(member.body().getFirst() instanceof Ast.ExprStmt stmt)
                    || !cooperate(stmt.expression()) || !(member.body().getLast() instanceof Ast.ReturnStmt ret)
                    || !(ret.value() instanceof Ast.LiteralExpr))
                throw unsupported("only a cooperative scalar member with a literal return is admitted");
            Expr value = expression(ret.value(), 0);
            if (!type(member.returnType(), switch (value.kind) {
                case INT -> "int";
                case TEXT -> "String";
                case BOOL -> "bool";
                default -> throw unsupported("non-scalar cooperative member return");
            }) || cooperativeMembers.putIfAbsent(member.name(), value) != null)
                throw unsupported("ambiguous cooperative member or return type");
        }
        Local local(String name) {
            Local local = locals.get(name);
            if (local == null || moved.contains(name)) throw unsupported("unknown or moved local: " + name);
            return local;
        }
        Local bind(String name, Kind kind) { return bind(name, kind, null); }
        Local bind(String name, Kind kind, StaticNominalAotCompiler.NominalAbi nominal) {
            if (locals.containsKey(name) || name.equals(mail) || name.equals("http") || name.equals("self")
                    || kind == Kind.VOID)
                throw unsupported("unsupported local binding");
            if ((kind == Kind.NOMINAL) != (nominal != null)) throw unsupported("unresolved nominal local");
            Local local = new Local(kind, "v" + nextLocal++, nominal);
            locals.put(name, local);
            if (receiving) {
                fields.append("        private ").append(local.javaType()).append(' ').append(local.javaName).append(";\n");
                if (kind.affine() || kind == Kind.TEXT || kind == Kind.NOMINAL)
                    cleanup.append("                ").append(local.javaName).append(" = null;\n");
            }
            return local;
        }
        void statement(String java) { code.append("                    ").append(java).append('\n'); }
        void after(Expr value) { value.after.forEach(this::statement); }
        void require(Expr value, Kind expected) {
            if (value.kind != expected) throw unsupported("expected " + expected + " value");
        }
        int receive(List<Ast.Stmt> body) {
            if (body.isEmpty() || body.size() > MAX_STATEMENTS) throw unsupported("receive statement budget");
            statement("case 0:");
            for (int i = 0; i < body.size(); i++) {
                Ast.Stmt stmt = body.get(i);
                if (ended && !(stmt instanceof Ast.ReturnStmt)) throw unsupported("work after self.end()");
                if (stmt instanceof Ast.BindingStmt b) {
                    if (b.kind() == Ast.BindingKind.LET || b.initializer() == null || b.inferredTypeName() != null)
                        throw unsupported("mutable or inferred-type binding");
                    if (b.initializer() instanceof Ast.AwaitExpr await) {
                        Kind result = suspend(await);
                        if (result != Kind.TEXT) throw unsupported("only body_text has a binding result");
                        Local l = bind(b.name(), result);
                        statement(l.javaName + " = (String) resume.value();");
                    } else if (b.initializer() instanceof Ast.CallExpr call
                            && call.callee() instanceof Ast.MemberExpr member
                            && member.receiver() instanceof Ast.NameExpr name && name.name().equals("self")
                            && cooperativeMembers.containsKey(member.member())) {
                        if (!call.arguments().isEmpty() || call.typeArgumentsPresent() || call.origin() != Ast.CallOrigin.DIRECT)
                            throw unsupported("invalid cooperative member call");
                        // The callee is statically bounded and has no live state
                        // or locals. Inline its resume label, charging the same
                        // logical source call before the scheduler handoff.
                        statement("LogicalStackQuota.chargeHeapCall();");
                        yieldTurn();
                        Expr result = cooperativeMembers.get(member.member());
                        Local l = bind(b.name(), result.kind);
                        statement(l.javaName + " = " + result.java + ";");
                    } else {
                        Expr value = expression(b.initializer(), 0);
                        if ((value.kind.affine() || value.kind == Kind.NOMINAL) && !(b.initializer() instanceof Ast.CallExpr))
                            throw unsupported("affine binding requires a fresh operation result");
                        Local l = bind(b.name(), value.kind, value.nominal);
                        statement(l.javaName + " = " + value.java + ";");
                        after(value);
                    }
                } else if (stmt instanceof Ast.ExprStmt e) {
                    if (e.expression() instanceof Ast.AwaitExpr await) {
                        if (suspend(await) != Kind.VOID) throw unsupported("discarded body result");
                    } else if (cooperate(e.expression())) {
                        yieldTurn();
                    } else {
                        Expr value = expression(e.expression(), 0);
                        require(value, Kind.VOID);
                        statement(value.java + ";");
                        after(value);
                    }
                } else if (stmt instanceof Ast.IfStmt condition) {
                    emitHeaderBranch(condition);
                } else if (stmt instanceof Ast.ReturnStmt r && r.value() == null && i == body.size() - 1) {
                    if (!claimed || !responseAwaited || locals.entrySet().stream()
                            .anyMatch(l -> l.getValue().kind.affine() && !moved.contains(l.getKey())))
                        throw unsupported("receive must await and retire its claimed response");
                    statement("pc = -1; token = null;");
                    code.append(cleanup);
                    statement("return OresScheduler.done(null);");
                } else throw unsupported("unsupported receive statement: " + stmt.getClass().getSimpleName());
            }
            if (!(body.getLast() instanceof Ast.ReturnStmt)) throw unsupported("explicit receive return required");
            return nextPc;
        }
        void yieldTurn() {
            statement("pc = " + (++nextPc) + "; return OresScheduler.cooperate();");
            statement("case " + nextPc + ":");
        }
        void emitHeaderBranch(Ast.IfStmt condition) {
            if (condition.branches().isEmpty() || condition.branches().size() > MAX_STATEMENTS)
                throw unsupported("conditional statement budget");
            boolean first = true;
            for (Ast.IfBranch branch : condition.branches()) {
                String test = scalar(branch.condition(), Kind.BOOL, 0);
                statement((first ? "if (" : "else if (") + test + ") {");
                headerBlock(branch.body());
                statement("}");
                first = false;
            }
            if (!condition.elseBody().isEmpty()) {
                statement("else {");
                headerBlock(condition.elseBody());
                statement("}");
            }
        }
        void headerBlock(List<Ast.Stmt> body) {
            if (body.size() > MAX_STATEMENTS) throw unsupported("header branch statement budget");
            for (Ast.Stmt stmt : body) {
                if (!(stmt instanceof Ast.ExprStmt expression) || !(expression.expression() instanceof Ast.CallExpr call)
                        || !(call.callee() instanceof Ast.MemberExpr member) || !member.member().equals("set_header")
                        || !(member.receiver() instanceof Ast.NameExpr name) || local(name.name()).kind != Kind.EXCHANGE)
                    throw unsupported("conditional branches may only set headers on the live exchange");
                Expr value = expression(call, 0);
                require(value, Kind.VOID);
                if (!value.after.isEmpty()) throw unsupported("conditional header transfer");
                statement(value.java + ";");
            }
        }

        Kind suspend(Ast.AwaitExpr await) {
            if (await.coreAdapter()) throw unsupported("only direct source await");
            if (receiving && await.expression() instanceof Ast.CallExpr call && !call.typeArgumentsPresent()
                    && call.origin() == Ast.CallOrigin.DIRECT && call.callee() instanceof Ast.NameExpr name
                    && name.name().equals("sleep") && !locals.containsKey(name.name()) && !mail.equals(name.name())
                    && !shadowsBuiltin(owner, name.name()) && call.arguments().size() == 1) {
                String millis = scalar(call.arguments().getFirst(), Kind.INT, 0);
                statement("pc = " + (++nextPc) + "; return http.actorSleep(" + millis + ");");
                statement("case " + nextPc + ":");
                return Kind.VOID;
            }
            Expr value = expression(await.expression(), 0);
            if (!(value.kind == Kind.BODY || value.kind == Kind.RESPONSE)) throw unsupported("unsupported await value");
            statement("{ var future = " + value.java + ";");
            after(value);
            if (await.expression() instanceof Ast.NameExpr n) {
                moved.add(n.name());
                statement(locals.get(n.name()).javaName + " = null;");
            }
            statement("pc = " + (++nextPc) + "; return OresScheduler.await(future); }");
            statement("case " + nextPc + ":");
            if (value.kind == Kind.RESPONSE) responseAwaited = true;
            return value.kind == Kind.BODY ? Kind.TEXT : Kind.VOID;
        }

        Expr expression(Ast.Expr e, int depth) {
            if (depth > MAX_STATEMENTS) throw unsupported("expression nesting budget");
            if (sealedActor != null && e instanceof Ast.RuntimeCallExpr guard && SealedScalarState.isGuard(guard.operation())) {
                var value = HttpScalarGuardAotCompiler.lower(sealedActor, guard, name -> {
                    Local local = locals.get(name);
                    if (local == null || moved.contains(name)) return null;
                    return switch (local.kind) {
                        case TEXT -> new HttpScalarGuardAotCompiler.Scalar("String", local.javaName);
                        case INT -> new HttpScalarGuardAotCompiler.Scalar("int", local.javaName);
                        case BOOL -> new HttpScalarGuardAotCompiler.Scalar("bool", local.javaName);
                        default -> null;
                    };
                });
                Kind kind = switch (value.type()) {
                    case "String" -> Kind.TEXT;
                    case "int" -> Kind.INT;
                    case "bool" -> Kind.BOOL;
                    case "void" -> Kind.VOID;
                    default -> throw unsupported("unverified critical result type");
                };
                return expr(kind, value.java());
            }
            if (e instanceof Ast.CallExpr clock && !clock.typeArgumentsPresent()
                    && clock.origin() == Ast.CallOrigin.DIRECT && clock.arguments().isEmpty()
                    && clock.callee() instanceof Ast.MemberExpr member && member.receiver() instanceof Ast.NameExpr root
                    && root.name().equals("process") && !locals.containsKey(root.name()) && !mail.equals(root.name())
                    && !shadowsBuiltin(owner, root.name())) {
                if (member.member().equals("monotonic_ns")) return expr(Kind.INT, "System.nanoTime()");
                if (member.member().equals("unix_ms")) return expr(Kind.INT, "System.currentTimeMillis()");
            }
            if (sealedActor != null && e instanceof Ast.CallExpr call && !call.typeArgumentsPresent()
                    && call.origin() == Ast.CallOrigin.DIRECT) {
                if (call.callee() instanceof Ast.NameExpr name && name.name().equals("to_string")
                        && !locals.containsKey(name.name()) && !name.name().equals(mail) && !shadowsBuiltin(owner, name.name())
                        && call.arguments().size() == 1) {
                    Expr operand = expression(call.arguments().getFirst(), depth + 1);
                    if ((operand.kind != Kind.INT && operand.kind != Kind.BOOL && operand.kind != Kind.TEXT) || !operand.after.isEmpty())
                        throw unsupported("unsupported scalar conversion");
                    return expr(Kind.TEXT, "String.valueOf(" + operand.java + ")");
                }
                if (!receiving && call.callee() instanceof Ast.MemberExpr member
                        && member.receiver() instanceof Ast.NameExpr receiver && receiver.name().equals("process")
                        && !locals.containsKey(receiver.name()) && !shadowsBuiltin(owner, receiver.name())
                        && member.member().equals("unique_id") && call.arguments().isEmpty())
                    return expr(Kind.TEXT, "java.util.UUID.randomUUID().toString()");
            }
            if (e instanceof Ast.NameExpr n) {
                Local l = local(n.name());
                return new Expr(l.kind, l.javaName, List.of(), l.nominal);
            }
            if (e instanceof Ast.LiteralExpr l) {
                if (l.value() instanceof String s) return expr(Kind.TEXT, quote(s));
                if (l.value() instanceof Long n) return expr(Kind.INT, n + "L");
                if (l.value() instanceof Boolean b) return expr(Kind.BOOL, b.toString());
            }
            if (e instanceof Ast.MemberExpr m && m.receiver() instanceof Ast.NameExpr n) {
                if (receiving && n.name().equals(mail) && m.member().equals("value"))
                    return expr(Kind.TEXT, "token");
                Local receiver = local(n.name());
                if (receiver.kind == Kind.EXCHANGE) {
                    var property = HttpExchangeAotProperties.resolve(m.member());
                    if (property != null) {
                        Kind kind = switch (property.scalar()) {
                            case TEXT -> Kind.TEXT;
                            case INT -> Kind.INT;
                            case BOOL -> Kind.BOOL;
                        };
                        return expr(kind, property.read(receiver.javaName));
                    }
                }
            }
            if (e instanceof Ast.BinaryExpr b && Set.of("eq", "neq").contains(b.operator())) {
                Expr lhs = expression(b.left(), depth + 1), rhs = expression(b.right(), depth + 1);
                if (lhs.kind != rhs.kind || lhs.kind.affine() || lhs.kind == Kind.NOMINAL || lhs.kind == Kind.VOID
                        || !lhs.after.isEmpty() || !rhs.after.isEmpty()) throw unsupported("unsupported equality operands");
                String eq = lhs.kind == Kind.TEXT ? lhs.java + ".equals(" + rhs.java + ")"
                        : "(" + lhs.java + " == " + rhs.java + ")";
                return expr(Kind.BOOL, b.operator().equals("eq") ? eq : "!" + eq);
            }
            if (e instanceof Ast.ConditionalExpr c) {
                Expr condition = expression(c.condition(), depth + 1);
                Expr yes = expression(c.whenTrue(), depth + 1), no = expression(c.whenFalse(), depth + 1);
                require(condition, Kind.BOOL);
                if (yes.kind != no.kind || yes.kind.affine() || yes.kind == Kind.NOMINAL || yes.kind == Kind.VOID
                        || !condition.after.isEmpty() || !yes.after.isEmpty() || !no.after.isEmpty())
                    throw unsupported("unsupported conditional operands");
                return expr(yes.kind, "(" + condition.java + " ? " + yes.java + " : " + no.java + ")");
            }
            if (e instanceof Ast.CallExpr c && !c.typeArgumentsPresent() && c.origin() == Ast.CallOrigin.DIRECT
                    && c.callee() instanceof Ast.MemberExpr m && m.receiver() instanceof Ast.NameExpr n) {
                List<Ast.Expr> args = c.arguments();
                String receiver = n.name();
                if (receiver.equals("http") && m.member().equals("claim") && receiving && args.size() == 1
                        && !claimed && args.getFirst() instanceof Ast.MemberExpr tokenMember
                        && tokenMember.receiver() instanceof Ast.NameExpr tokenOwner && tokenOwner.name().equals(mail)
                        && tokenMember.member().equals("value")) {
                    claimed = true;
                    return expr(Kind.EXCHANGE, "http.claim(token)");
                }
                if (receiver.equals("self") && m.member().equals("end") && receiving && args.isEmpty()
                        && responseAwaited && !ended) {
                    ended = true;
                    return expr(Kind.VOID, "runtime.endCurrentActor()");
                }
                if (locals.containsKey(receiver)) {
                    Local exchange = local(receiver);
                    if (exchange.kind == Kind.NOMINAL) {
                        var accessor = exchange.nominal.accessors().get(m.member());
                        if (accessor == null || !args.isEmpty()) throw unsupported("unsupported compiled nominal member");
                        return expr(scalarKind(accessor.kind()), exchange.javaName + "." + accessor.javaName() + "()");
                    }
                    if (exchange.kind != Kind.EXCHANGE) throw unsupported("unsupported method receiver");
                    if (Set.of("header", "query").contains(m.member()) && args.size() == 1)
                        return expr(Kind.TEXT, exchange.javaName + "." + m.member() + "(" + scalar(args.getFirst(), Kind.TEXT, depth) + ")");
                    if (m.member().equals("body_text") && args.isEmpty() && receiving)
                        return expr(Kind.BODY, exchange.javaName + ".bodyText()");
                    if (m.member().equals("set_header") && args.size() == 2)
                        return expr(Kind.VOID, exchange.javaName + ".setHeader(" + scalar(args.get(0), Kind.TEXT, depth)
                                + ", " + scalar(args.get(1), Kind.TEXT, depth) + ")");
                    if (m.member().equals("respond") && args.size() == 3) {
                        String arguments = "Math.toIntExact(" + scalar(args.get(0), Kind.INT, depth) + "), "
                                + scalar(args.get(1), Kind.TEXT, depth) + ", " + scalar(args.get(2), Kind.TEXT, depth);
                        moved.add(receiver);
                        return new Expr(Kind.RESPONSE, exchange.javaName + ".respond(" + arguments + ")",
                                List.of(exchange.javaName + " = null;"));
                    }
                    throw unsupported("unsupported HTTP method " + m.member());
                }
                Helper helper = resolve(owner, receiver, m.member(), args.size());
                if (!type(helper.fn.returnType(), "Future", "void")) return pureHelper(helper, args, depth);
                if (args.size() != 3 || !(args.getFirst() instanceof Ast.RuntimeCallExpr move)
                        || !move.operation().equals("take") || move.arguments().size() != 1
                        || !(move.arguments().getFirst() instanceof Ast.NameExpr name))
                    throw unsupported("terminal helper needs explicit exchange transfer");
                Local exchange = local(name.name());
                if (exchange.kind != Kind.EXCHANGE) throw unsupported("terminal helper transfer type");
                moved.add(name.name());
                String status = scalar(args.get(1), Kind.INT, depth);
                Expr body = expression(args.get(2), depth + 1);
                if (!body.after.isEmpty() || body.kind != Kind.TEXT && body.kind != Kind.NOMINAL)
                    throw unsupported("unsupported terminal helper body operand");
                String java = lowerHelper(new Terminal(helper, body.nominal));
                return new Expr(Kind.RESPONSE, (receiving ? "invoke_" : "") + java + "(" + exchange.javaName + ", " + status + ", " + body.java + ")",
                        List.of(exchange.javaName + " = null;"));
            }
            throw unsupported("unsupported receive expression: " + e.getClass().getSimpleName());
        }
        Expr pureHelper(Helper helper, List<Ast.Expr> args, int depth) {
            var generated = pureHelpers.get(helper);
            if (generated == null) {
                if (pureHelpers.size() >= MAX_HELPERS) throw unsupported("pure helper graph budget");
                generated = StaticNominalAotCompiler.generateLinked(graph, helper.owner.unit,
                        helper.owner.module.name() + "." + helper.fn.name());
                pureHelpers.put(helper, generated);
                digests.putAll(generated.sourceDigests());
            }
            List<String> arguments = new ArrayList<>();
            if (generated.parameterKinds().size() != args.size()) throw unsupported("pure helper arity");
            for (int i = 0; i < args.size(); i++)
                arguments.add(scalar(args.get(i), scalarKind(generated.parameterKinds().get(i)), depth));
            String code = generated.binaryName() + ".run(" + String.join(", ", arguments) + ")";
            if (generated.nominalAbi() != null)
                return new Expr(Kind.NOMINAL, code, List.of(), generated.nominalAbi());
            return expr(scalarKind(generated.returnKind()), code);
        }
        String scalar(Ast.Expr e, Kind expected, int depth) {
            Expr value = expression(e, depth + 1);
            require(value, expected);
            if (!value.after.isEmpty()) throw unsupported("effectful scalar operand");
            return value.java;
        }
    }

    private Helper resolve(UnitModule owner, String alias, String name, int arity) {
        var target = StaticJavaAotSupport.importedModule(graph, owner.unit, owner.module, alias);
        if (target == null) throw unsupported("qualified helper target missing");
        UnitModule unit = new UnitModule(target.unit(), target.module());
        var functions = unit.module.declarations().stream()
                .filter(d -> d instanceof Ast.FunctionDecl f && f.name().equals(name) && f.parameters().size() == arity
                        && f.visibility() == Ast.Visibility.PUBLIC).map(d -> (Ast.FunctionDecl) d).toList();
        if (functions.size() != 1) throw unsupported("helper overload missing or ambiguous");
        return new Helper(unit, functions.getFirst());
    }

    private String lowerHelper(Terminal terminal) {
        Helper helper = terminal.helper;
        if (activeHelpers.contains(terminal)) throw unsupported("recursive terminal helper");
        String prior = helperNames.get(terminal);
        if (prior != null) return prior;
        if (helperNames.size() >= MAX_HELPERS) throw unsupported("terminal helper count budget");
        Ast.FunctionDecl fn = helper.fn;
        if (fn.kind() != Ast.CallableKind.FNC || fn.async() || fn.suspends() || fn.generator() || fn.structural()
                || fn.nonLexical() || fn.trapped() || fn.actorKind() != Ast.ActorKind.NONE
                || !fn.genericParameters().isEmpty() || !fn.annotations().isEmpty()
                || !fn.effects().equals(Ast.EffectSpec.none()) || !type(fn.returnType(), "Future", "void")
                || fn.parameters().size() != 3 || !type(fn.parameters().get(0).type(), "HttpExchange")
                || !fn.parameters().get(0).consuming() || !fn.parameters().get(0).mutable()
                || fn.parameters().stream().anyMatch(Ast.Param::structural)
                || fn.parameters().subList(1, 3).stream().anyMatch(p -> p.mutable() || p.consuming())
                || !type(fn.parameters().get(1).type(), "int")
                || fn.body().isEmpty() || fn.body().size() > MAX_STATEMENTS
                || !(fn.body().getLast() instanceof Ast.ReturnStmt ret) || ret.value() == null)
            throw unsupported("unsupported terminal helper signature/body");
        boolean nominalBody = terminal.nominal != null;
        if (nominalBody ? !StaticNominalAotCompiler.matchesNominal(graph, helper.owner.unit, helper.owner.module,
                fn.parameters().get(2).type(), terminal.nominal) : !type(fn.parameters().get(2).type(), "String"))
            throw unsupported("terminal helper body type mismatch");
        String javaName = "helper" + helperNames.size();
        helperNames.put(terminal, javaName);
        activeHelpers.add(terminal);
        addDigest(helper.owner.unit);
        Frame frame = new Frame(helper.owner, "", false);
        Local exchange = frame.bind(fn.parameters().get(0).name(), Kind.EXCHANGE);
        Local status = frame.bind(fn.parameters().get(1).name(), Kind.INT);
        Local body = frame.bind(fn.parameters().get(2).name(), nominalBody ? Kind.NOMINAL : Kind.TEXT, terminal.nominal);
        // Terminal helpers may configure headers synchronously before the
        // final transferred response. No hidden suspension or ownership hop.
        frame.headerBlock(fn.body().subList(0, fn.body().size() - 1));
        Expr returned = frame.expression(ret.value(), 0);
        frame.require(returned, Kind.RESPONSE);
        if (!frame.moved.contains(fn.parameters().get(0).name())) throw unsupported("terminal helper failed to transfer exchange");
        helperCode.append("    private static OresFuture<Object> ").append(javaName).append('(')
                .append(exchange.javaType()).append(' ').append(exchange.javaName).append(", long ")
                .append(status.javaName).append(", ").append(body.javaType()).append(' ').append(body.javaName).append(") {\n")
                .append(frame.code).append("        return ").append(returned.java).append(";\n    }\n");
        helperCode.append("    private static OresFuture<Object> invoke_").append(javaName)
                .append("(NativeHttp.Exchange exchange, long status, ").append(body.javaType()).append(" body) {\n")
                .append("        LogicalStackQuota.pushFrame();\n")
                .append("        try { return ").append(javaName).append("(exchange, status, body); }\n")
                .append("        finally { LogicalStackQuota.popFrame(); }\n    }\n");
        activeHelpers.remove(terminal);
        return javaName;
    }

    private static Kind scalarKind(String kind) {
        return switch (kind) {
            case "TEXT" -> Kind.TEXT;
            case "INT" -> Kind.INT;
            case "BOOL" -> Kind.BOOL;
            default -> throw unsupported("unsupported linked scalar type " + kind);
        };
    }

    private static boolean cooperate(Ast.Expr expr) {
        return expr instanceof Ast.RuntimeCallExpr runtime && runtime.operation().equals("cooperate")
                && runtime.arguments().isEmpty();
    }

    private static Expr expr(Kind kind, String java) { return new Expr(kind, java, List.of()); }
    private static boolean type(Ast.TypeRef type, String name, String... arguments) {
        if (type == null || !type.name().equals(name) || type.inferArguments() || type.arguments().size() != arguments.length) return false;
        for (int i = 0; i < arguments.length; i++) if (!type(type.arguments().get(i), arguments[i])) return false;
        return true;
    }
    private static IllegalArgumentException unsupported(String why) { return new IllegalArgumentException(PREFIX + why); }

    private static String quote(String value) { return StaticJavaAotSupport.quote(value); }
}

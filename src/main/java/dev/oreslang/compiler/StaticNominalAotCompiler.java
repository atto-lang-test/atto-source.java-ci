package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.runtime.LinkedProgramRunner;

import javax.lang.model.SourceVersion;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

/** Closed synchronous nominal/classfile lowering of production-checked source.
 * Fixed nominal layouts, direct call identities, move slots and lexical
 * array borrows become ordinary Java code at build time. Unsupported reachable
 * expressions or effects fail before classfile publication. The generated
 * class needs no Atto parser, expression dispatcher or runtime compiler.
 */
public final class StaticNominalAotCompiler {
    private static final String GENERATED_PACKAGE = "dev.oreslang.generated";
    private static final int MAX_CALLABLES = 128, MAX_CLASSES = 64, MAX_DEPTH = 64, MAX_STATEMENTS = 4096;

    public record ScalarAccessor(String javaName, String kind) { }
    public record NominalAbi(String unit, String module, String name, String javaType,
                             Map<String, ScalarAccessor> accessors) {
        public NominalAbi { accessors = Map.copyOf(accessors); }
    }
    public record Generated(String binaryName, String javaSource, String entrySourceDigest,
                            Map<String, String> sourceDigests, int callableCount, int nominalCount,
                            Map<String, String> returnMethods, String returnKind,
                            List<String> parameterKinds, NominalAbi nominalAbi) {
        public Generated {
            sourceDigests = Map.copyOf(sourceDigests);
            returnMethods = Map.copyOf(returnMethods);
            parameterKinds = List.copyOf(parameterKinds);
        }
    }

    public static Generated generate(Path entry, String callable, Map<String, String> environment) throws IOException {
        String id = entry.toAbsolutePath().normalize().toString().replace('\\', '/');
        var graph = LinkedProgramRunner.validateStaticSourceGraph(entry, environment);
        return new StaticNominalAotCompiler(graph).generate(id, callable);
    }

    static Generated generateLinked(LinkedProgramRunner.StaticSourceGraph graph, String unit, String callable) {
        return new StaticNominalAotCompiler(graph).generate(unit, callable);
    }

    static boolean matchesNominal(LinkedProgramRunner.StaticSourceGraph graph, String unit, Ast.ModuleDecl module,
                                  Ast.TypeRef sourceType, NominalAbi abi) {
        Type type = new StaticNominalAotCompiler(graph).type(new Module(unit, module), sourceType);
        return type.kind == Kind.NOMINAL && type.nominal.module.unit.equals(abi.unit)
                && type.nominal.module.ast.name().equals(abi.module) && type.nominal.ast.name().equals(abi.name);
    }

    public static Generated compile(Path entry, String callable, Map<String, String> environment, Path output) throws IOException {
        Generated generated = generate(entry, callable, environment);
        StaticJavaAotSupport.compile(generated.binaryName(), generated.javaSource(), output);
        return generated;
    }

    /** Build a guest entrypoint with no interpreter or source input at execution. */
    public static Generated compileExecutable(
            Path entry, Map<String, String> environment, Path output) throws IOException {
        Generated generated = generate(entry, "main", environment);
        if (!generated.returnKind().equals("INT") || !generated.parameterKinds().isEmpty()) {
            throw unsupported("executable entry must return int and accept no arguments");
        }
        StaticJavaAotSupport.compile(generated.binaryName(), generated.javaSource(), output);
        return generated;
    }

    private record Module(String unit, Ast.ModuleDecl ast) { }
    private record ClassId(Module module, Ast.ClassDecl ast) { }
    private record Callable(Module module, ClassId owner, Ast.FunctionDecl function,
                            Ast.MethodDecl method, Ast.ConstructorDecl constructor) {
        List<Ast.Param> parameters() {
            if (function != null) return function.parameters();
            if (method != null) return method.parameters();
            return constructor.parameters();
        }
        boolean instance() { return method != null && !method.isStatic(); }
        String name() {
            return function != null ? function.name() : method != null ? method.name() : "constructor";
        }
        List<Ast.Stmt> body() {
            if (function != null) return function.body();
            if (method != null) return method.body();
            return constructor.body();
        }
    }
    private enum Kind { TEXT, INT, BOOL, VOID, NOMINAL, ARRAY }
    private record Type(Kind kind, ClassId nominal, Type element) {
        boolean reference() { return kind == Kind.NOMINAL || kind == Kind.ARRAY; }
    }
    private static final Type TEXT = new Type(Kind.TEXT, null, null);
    private static final Type INT = new Type(Kind.INT, null, null);
    private static final Type BOOL = new Type(Kind.BOOL, null, null);
    private static final Type VOID = new Type(Kind.VOID, null, null);
    private static Type nominal(ClassId id) { return new Type(Kind.NOMINAL, id, null); }
    private static Type array(Type element) { return new Type(Kind.ARRAY, null, element); }
    private enum ValueMode { COPY, BORROW, OWNER }
    private record Value(Type type, String code, ValueMode mode) { }
    private record Local(Type type, String code, boolean slot, boolean writable, boolean rebind) {
        String read() { return slot ? code + ".get()" : code; }
    }
    private record Field(Ast.FieldDecl source, Type type, String name) { }

    private static final class Layout {
        final String name;
        final Map<String, Field> fields = new LinkedHashMap<>();
        final StringBuilder publicMethods = new StringBuilder();
        Layout(String name) { this.name = name; }
    }
    private record Code(String name, Type result, List<Type> params, ValueMode resultMode) { }

    private final LinkedProgramRunner.StaticSourceGraph graph;
    private final Map<ClassId, Layout> classes = new LinkedHashMap<>();
    private final Map<Callable, Code> callables = new LinkedHashMap<>();
    private final Set<Callable> active = new HashSet<>();
    private final StringBuilder methods = new StringBuilder();
    private final Map<String, String> digests = new LinkedHashMap<>();
    private int statements;

    private StaticNominalAotCompiler(LinkedProgramRunner.StaticSourceGraph graph) { this.graph = graph; }

    private Generated generate(String id, String entry) {
        var unit = graph.build().units().get(id);
        if (unit == null) throw unsupported("missing checked entry unit");
        String moduleName = entry.contains(".") ? entry.substring(0, entry.lastIndexOf('.')) : null;
        String functionName = entry.substring(entry.lastIndexOf('.') + 1);
        List<Callable> candidates = new ArrayList<>();
        for (Ast.ModuleDecl module : unit.program().modules()) {
            if (moduleName != null && !module.name().equals(moduleName)) continue;
            for (Ast.Decl declaration : module.declarations()) {
                if (declaration instanceof Ast.FunctionDecl f && f.name().equals(functionName)
                        && f.visibility() == Ast.Visibility.PUBLIC)
                    candidates.add(new Callable(new Module(id, module), null, f, null, null));
            }
        }
        if (candidates.size() != 1) throw unsupported("missing or ambiguous public entry");
        Callable target = candidates.getFirst();
        if (target.parameters().stream().anyMatch(p -> p.consuming() || p.mutable()))
            throw unsupported("entry requires an explicit host ownership bridge");
        Code code = lower(target);
        // This first public native link surface accepts scalar supplied inputs.
        // Nominal returns may expose source-defined read methods to static callers.
        if (code.params.stream().anyMatch(Type::reference)) throw unsupported("reference entry argument requires a linked owner");
        if (code.resultMode == ValueMode.BORROW) throw unsupported("borrowed entry result requires a linked lifetime");
        Map<String, ScalarAccessor> accessors = new LinkedHashMap<>();
        if (code.result.kind == Kind.NOMINAL) exportResultMethods(code.result.nominal, accessors);
        StringBuilder layouts = new StringBuilder();
        classes.forEach((klass, layout) -> {
            layouts.append("    public static final class ").append(layout.name).append(" {\n")
                    .append("        private ").append(layout.name).append("() { }\n");
            for (Field field : layout.fields.values()) {
                layouts.append("        private ").append(javaType(field.type)).append(' ')
                        .append(field.name);
                if (field.source.initializer() != null)
                    layouts.append(" = ").append(fieldLiteral(field));
                layouts.append(";\n");
            }
            if (klass.ast.constructor() == null) {
                List<Field> positional = layout.fields.values().stream()
                        .filter(field -> field.source.initializer() == null).toList();
                if (!positional.isEmpty()) {
                    StringJoiner formals = new StringJoiner(", ");
                    for (Field field : positional) formals.add(javaType(field.type) + " " + field.name);
                    layouts.append("        private ").append(layout.name).append('(').append(formals).append(") {\n");
                    for (Field field : positional) layouts.append("            this.").append(field.name)
                            .append(" = ").append(field.name).append(";\n");
                    layouts.append("        }\n");
                }
            }
            layouts.append(layout.publicMethods).append("    }\n");
        });
        StringJoiner parameters = new StringJoiner(", "), arguments = new StringJoiner(", ");
        for (int i = 0; i < code.params.size(); i++) {
            parameters.add(javaType(code.params.get(i)) + " argument" + i);
            arguments.add("argument" + i);
        }
        String call = callCode(code, true, arguments.toString());
        String wrapper = "    public static " + javaType(code.result) + " run(" + parameters + ") {\n"
                + "        " + (code.result == VOID ? "" : "return ") + call + ";\n    }\n";
        if (functionName.equals("main") && code.params.isEmpty() && code.result == INT) {
            wrapper += "    public static void main(String[] args) {\n"
                    + "        if (args.length != 0) throw new IllegalArgumentException(\"guest arguments unsupported\");\n"
                    + "        System.exit(Math.toIntExact(run()));\n    }\n";
        }
        String template = """
                package %s;
                import java.util.ArrayList;
                import java.util.List;
                import java.util.Objects;
                import dev.oreslang.runtime.LogicalStackQuota;
                public final class %s {
                    private %s() { }
                    // A checked source owner moves the reference exactly once.
                    private static final class Slot<T> {
                        private T value;
                        Slot(T value) { this.value = Objects.requireNonNull(value); }
                        T get() {
                            if (value == null) throw new IllegalStateException("moved source owner");
                            return value;
                        }
                        T take() { T result = get(); value = null; return result; }
                        void set(T replacement) { value = Objects.requireNonNull(replacement); }
                    }
                    private static String replaceLiteral(String text, String target, String replacement) {
                        if (target.isEmpty()) throw new IllegalArgumentException("string.replace_literal needle must not be empty");
                        return text.replace(target, replacement);
                    }
                %s%s%s
                }
                """;
        var checkedDigests = graph.build().units().values().stream().map(IncrementalCompiler.CompiledUnit::sourceDigest).sorted().toList();
        String identity = NamespaceArtifactIdentity.sourceDigest(entry + checkedDigests + template + layouts + methods + wrapper);
        String name = "Nominal_" + identity;
        String source = template.formatted(GENERATED_PACKAGE, name, name, layouts, methods, wrapper);
        String binaryName = GENERATED_PACKAGE + "." + name;
        Map<String, String> exports = new LinkedHashMap<>();
        accessors.forEach((key, accessor) -> exports.put(key, accessor.javaName));
        NominalAbi abi = null;
        if (code.result.kind == Kind.NOMINAL) {
            ClassId klass = code.result.nominal;
            abi = new NominalAbi(klass.module.unit, klass.module.ast.name(), klass.ast.name(),
                    binaryName + "." + layout(klass).name, accessors);
        }
        return new Generated(binaryName, source, unit.sourceDigest(), digests, callables.size(), classes.size(),
                exports, code.result.kind.name(), code.params.stream().map(t -> t.kind.name()).toList(), abi);
    }

    private void exportResultMethods(ClassId klass, Map<String, ScalarAccessor> exports) {
        Layout layout = layout(klass);
        for (Ast.MethodDecl method : klass.ast.methods()) {
            // Expose parameterless scalar read members of a returned owner.
            // All other calls remain statically bound inside the guest graph.
            if (method.visibility() != Ast.Visibility.PUBLIC || method.isStatic() || !method.parameters().isEmpty()) continue;
            Type result = type(klass.module, method.returnType());
            if (result.reference() || result == VOID) continue;
            Code code = lower(new Callable(klass.module, klass, null, method, null));
            String methodName = SourceVersion.isIdentifier(method.name()) && !SourceVersion.isKeyword(method.name())
                    ? "atto$" + method.name() : "access$" + code.name;
            if (exports.putIfAbsent(method.name(), new ScalarAccessor(methodName, result.kind.name())) != null) throw unsupported("ambiguous exported method");
            layout.publicMethods.append("        public ").append(javaType(result)).append(' ').append(methodName)
                    .append("() { return ").append(callCode(code, true, "this")).append("; }\n");
        }
    }

    private Layout layout(ClassId klass) {
        Layout existing = classes.get(klass);
        if (existing != null) return existing;
        Ast.ClassDecl c = klass.ast;
        if (classes.size() >= MAX_CLASSES || c.actorKind() != Ast.ActorKind.NONE || c.isAbstract()
                || !c.genericParameters().isEmpty() || !c.parents().isEmpty() || !c.interfaces().isEmpty()
                || !c.sealedStateFields().isEmpty() || !c.annotations().isEmpty())
            throw unsupported("unsupported nominal layout " + c.name());
        Layout layout = new Layout("N" + classes.size());
        classes.put(klass, layout);
        demandModule(klass.module);
        for (Ast.FieldDecl field : c.fields()) {
            if (!field.annotations().isEmpty()) throw unsupported("annotated nominal field");
            Type type = type(klass.module, field.type());
            Field lowered = new Field(field, type, "f" + layout.fields.size());
            if (type == VOID || layout.fields.putIfAbsent(field.name(), lowered) != null)
                throw unsupported("invalid nominal field");
            if (field.initializer() != null) {
                if (c.constructor() != null) throw unsupported("explicit constructor plus field initializer requires lowering");
                fieldLiteral(lowered);
            }
        }
        return layout;
    }

    private static String fieldLiteral(Field field) {
        if (field.source.initializer() instanceof Ast.LiteralExpr literal) {
            Object value = literal.value();
            if (field.type == INT && value instanceof Long n) return n + "L";
            if (field.type == BOOL && value instanceof Boolean b) return b.toString();
            if (field.type == TEXT && value instanceof String text) return StaticJavaAotSupport.quote(text);
        }
        throw unsupported("nonliteral field initializer requires lowering");
    }

    private void demandModule(Module module) {
        if (!module.ast.annotations().isEmpty() || !module.ast.contracts().isEmpty())
            throw unsupported("annotated or contractual module requires lowering");
        digests.put(module.unit, graph.build().units().get(module.unit).sourceDigest());
    }

    private Module importedModule(Module caller, String alias) {
        var target = StaticJavaAotSupport.importedModule(graph, caller.unit, caller.ast, alias);
        return target == null ? null : new Module(target.unit(), target.module());
    }

    private ClassId classByName(Module module, String name, boolean external) {
        List<ClassId> found = module.ast.declarations().stream()
                .filter(d -> d instanceof Ast.ClassDecl c && c.name().equals(name)
                        && (!external || c.visibility() == Ast.Visibility.PUBLIC))
                .map(d -> new ClassId(module, (Ast.ClassDecl)d)).toList();
        if (found.size() > 1) throw unsupported("ambiguous nominal " + name);
        return found.isEmpty() ? null : found.getFirst();
    }

    private ClassId namedType(Module module, String name) {
        if (name.contains(".")) {
            int dot = name.indexOf('.');
            Module imported = importedModule(module, name.substring(0, dot));
            return imported == null ? null : classByName(imported, name.substring(dot + 1), true);
        }
        return classByName(module, name, false);
    }

    private Type type(Module module, Ast.TypeRef ref) {
        if (ref == null || ref.inferArguments()) throw unsupported("unresolved type");
        if (ref.name().equals("Array") && ref.arguments().size() == 1) {
            if (classByName(module, "Array", false) != null) throw unsupported("shadowed Array prelude");
            Type element = type(module, ref.arguments().getFirst());
            if (element == VOID) throw unsupported("void array element");
            return array(element);
        }
        if (!ref.arguments().isEmpty()) throw unsupported("unsupported generic " + ref.name());
        return switch (ref.name()) {
            case "String", "string" -> TEXT;
            case "int" -> INT;
            case "bool" -> BOOL;
            case "void" -> VOID;
            default -> {
                ClassId klass = namedType(module, ref.name());
                if (klass == null) throw unsupported("unsupported type " + ref.name());
                layout(klass);
                yield nominal(klass);
            }
        };
    }

    private String javaType(Type type) {
        return switch (type.kind) {
            case INT -> "long";
            case TEXT -> "String";
            case BOOL -> "boolean";
            case VOID -> "void";
            case NOMINAL -> layout(type.nominal).name;
            case ARRAY -> "List<" + boxedType(type.element) + ">";
        };
    }
    private String boxedType(Type type) {
        return type == INT ? "Long" : type == BOOL ? "Boolean" : javaType(type);
    }

    private Code lower(Callable callable) {
        if (active.contains(callable)) throw unsupported("recursive callable requires general stack lowering");
        Code prior = callables.get(callable);
        if (prior != null) return prior;
        if (callables.size() >= MAX_CALLABLES || active.size() >= MAX_DEPTH) throw unsupported("call graph budget");
        demandModule(callable.module);
        if (callable.function != null) {
            var f = callable.function;
            if (f.async() || f.suspends() || f.generator() || f.structural() || f.nonLexical() || f.trapped()
                    || f.actorKind() != Ast.ActorKind.NONE || !f.genericParameters().isEmpty()
                    || f.kind() != Ast.CallableKind.FNC
                    || !f.annotations().isEmpty() || !f.effects().equals(Ast.EffectSpec.none()))
                throw unsupported("unsupported synchronous function " + f.name());
        } else if (callable.method != null) {
            var m = callable.method;
            if (m.async() || m.suspends() || m.isAbstract() || m.structural() || m.critical()
                    || m.explicitReceiverType() != null || !m.genericParameters().isEmpty()
                    || !m.annotations().isEmpty() || !m.effects().equals(Ast.EffectSpec.none()))
                throw unsupported("unsupported nominal method " + m.name());
        } else if (!callable.constructor.annotations().isEmpty()) throw unsupported("annotated constructor");
        List<Type> params = callable.parameters().stream().map(p -> parameterType(callable.module, p)).toList();
        if (callable.parameters().stream().anyMatch(Ast.Param::structural))
            throw unsupported("structural formal requires lowering");
        Ast.TypeRef resultRef = callable.constructor != null ? null
                : callable.function != null ? callable.function.returnType() : callable.method.returnType();
        boolean borrowedResult = resultRef != null && resultRef.isBorrow();
        boolean namedSelector = callable.function != null && callable.function.namedLifetimes() != null;
        if (borrowedResult && !(namedSelector ? checkedNamedSelector(callable) : checkedFieldProjection(callable)))
            throw unsupported("borrowed result requires a checked returning loan contract");
        if (namedSelector && !borrowedResult) throw unsupported("named lifetime selector must return a loan");
        Type result = callable.constructor != null ? nominal(callable.owner)
                : type(callable.module, borrowedResult ? resultRef.borrowedTarget() : resultRef);
        if (callable.owner != null) layout(callable.owner);
        Code code = new Code("call" + callables.size(), result, params,
                borrowedResult ? ValueMode.BORROW : result.reference() ? ValueMode.OWNER : ValueMode.COPY);
        callables.put(callable, code); active.add(callable);
        Frame frame = new Frame(callable, code);
        StringJoiner declarations = new StringJoiner(", ");
        declarations.add("boolean charge");
        if (callable.instance()) {
            declarations.add(javaType(nominal(callable.owner)) + " self");
            frame.locals.put("self", new Local(nominal(callable.owner), "self", false, false, false));
        } else if (callable.constructor != null) {
            frame.locals.put("self", new Local(nominal(callable.owner), "self", false, true, false));
            frame.line(javaType(nominal(callable.owner)) + " self = new " + layout(callable.owner).name + "();");
        }
        for (int i = 0; i < params.size(); i++) {
            Ast.Param param = callable.parameters().get(i);
            Type type = params.get(i);
            String name = "argument" + i;
            declarations.add(javaType(type) + " " + name);
            boolean slot = type.reference() && param.consuming();
            if (slot) frame.line("Slot<" + javaType(type) + "> owned" + i + " = new Slot<>(" + name + ");");
            if (frame.locals.putIfAbsent(param.name(), new Local(type, slot ? "owned" + i : name,
                    slot, slot && param.mutable() || param.type().isBorrow() && param.type().mutableBorrow()
                            || param.mutable() && !param.consuming(), false)) != null) throw unsupported("duplicate formal");
        }
        frame.block(callable.body(), 0);
        if (callable.constructor != null) {
            if (!frame.initializedFields.equals(layout(callable.owner).fields.keySet()))
                throw unsupported("constructor has uninitialized compiled fields");
            frame.line("return self;");
        }
        methods.append("    private static ").append(javaType(result)).append(' ').append(code.name)
                .append('(').append(declarations).append(") {\n")
                .append("        if (charge) LogicalStackQuota.pushFrame();\n        try {\n")
                .append(frame.java).append("        } finally { if (charge) LogicalStackQuota.popFrame(); }\n    }\n");
        active.remove(callable);
        return code;
    }

    private Type parameterType(Module module, Ast.Param parameter) {
        Ast.TypeRef ref = parameter.type();
        Type type = type(module, ref.isBorrow() ? ref.borrowedTarget() : ref);
        if (ref.isBorrow() && (!type.reference() || parameter.consuming()))
            throw unsupported("unsupported borrowed formal");
        return type;
    }

    /** Same single-origin field contract used by the checker. The generated
     * return is a borrowed reference, never a freshly constructed owner slot. */
    private boolean checkedFieldProjection(Callable callable) {
        Ast.FunctionDecl f = callable.function;
        if (f == null || f.namedLifetimes() != null || f.visibility() == Ast.Visibility.PUBLIC
                || f.returnType().mutableBorrow() || f.parameters().size() != 1
                || f.body().size() != 1 || !(f.body().getFirst() instanceof Ast.ReturnStmt ret)
                || !(ret.value() instanceof Ast.RuntimeCallExpr loan) || !loan.operation().equals("borrow")
                || loan.arguments().size() != 1 || !(loan.arguments().getFirst() instanceof Ast.MemberExpr member)
                || !(member.receiver() instanceof Ast.NameExpr origin)) return false;
        Ast.Param input = f.parameters().getFirst();
        if (!input.name().equals(origin.name()) || !input.type().isBorrow() || input.type().mutableBorrow()
                || input.consuming() || input.mutable()) return false;
        Type owner = parameterType(callable.module, input);
        if (owner.kind != Kind.NOMINAL) return false;
        Field projected = layout(owner.nominal).fields.get(member.member());
        return projected != null && projected.type.reference()
                && projected.type.equals(type(callable.module, f.returnType().borrowedTarget()));
    }

    /** The production NamedLifetimeSelectorProfile validates all declaration
     * and use sites. Lower only its direct readonly formal returns, keeping
     * the result in borrowed mode. Lifetime names have no runtime value. */
    private boolean checkedNamedSelector(Callable callable) {
        Ast.FunctionDecl fn = callable.function;
        Ast.NamedLifetimeContract contract = fn.namedLifetimes();
        if (contract == null || fn.visibility() != Ast.Visibility.PRIVATE || fn.returnType().mutableBorrow())
            return false;
        List<Ast.Stmt> body = fn.body();
        if (body.size() == 1) return namedReturn(body.getFirst(), contract);
        if (body.size() != 2 || !(body.getFirst() instanceof Ast.IfStmt selection)
                || selection.branches().size() != 1 || !selection.elseBody().isEmpty()) return false;
        Ast.IfBranch branch = selection.branches().getFirst();
        return branch.body().size() == 1
                && namedReturn(branch.body().getFirst(), contract)
                && namedReturn(body.getLast(), contract);
    }

    private static boolean namedReturn(Ast.Stmt statement, Ast.NamedLifetimeContract contract) {
        return statement instanceof Ast.ReturnStmt ret && ret.value() instanceof Ast.NameExpr origin
                && contract.resultLifetime().equals(contract.parameterLifetimes().get(origin.name()));
    }

    private static String callCode(Code code, boolean charge, String arguments) {
        return code.name + "(" + charge + (arguments.isEmpty() ? "" : ", " + arguments) + ")";
    }

    private final class Frame {
        final Callable callable;
        final Code function;
        final Map<String, Local> locals = new LinkedHashMap<>();
        final Set<String> initializedFields = new HashSet<>();
        final StringBuilder java = new StringBuilder();
        int nextLocal;
        Frame(Callable callable, Code function) { this.callable = callable; this.function = function; }
        void line(String text) { java.append("            ").append(text).append('\n'); }
        Local local(String name) {
            Local local = locals.get(name);
            if (local == null) throw unsupported("unresolved local " + name);
            return local;
        }
        void block(List<Ast.Stmt> body, int depth) {
            if (depth > MAX_DEPTH) throw unsupported("block nesting budget");
            for (Ast.Stmt stmt : body) {
                if (++statements > MAX_STATEMENTS) throw unsupported("statement budget");
                if (callable.constructor != null && (!(stmt instanceof Ast.ExprStmt expression)
                        || !(expression.expression() instanceof Ast.AssignExpr assign)
                        || !(assign.target() instanceof Ast.MemberExpr member)
                        || !(member.receiver() instanceof Ast.NameExpr receiver) || !receiver.name().equals("self")))
                    throw unsupported("constructor currently requires unconditional field assignments");
                if (stmt instanceof Ast.BindingStmt binding) {
                    if (binding.initializer() == null || binding.inferredTypeName() != null || locals.containsKey(binding.name()))
                        throw unsupported("unsupported binding");
                    Value value = expression(binding.initializer(), false, depth + 1);
                    Ast.TypeRef declared = binding.declaredType();
                    if (declared != null && declared.isBorrow()
                            && (declared.mutableBorrow() || value.mode != ValueMode.BORROW))
                        throw unsupported("unsupported explicit borrow binding");
                    Type type = declared == null ? value.type : type(callable.module,
                            declared.isBorrow() ? declared.borrowedTarget() : declared);
                    require(type, value.type);
                    if (type == VOID) throw unsupported("void binding");
                    String name = "v" + nextLocal++;
                    boolean slot = type.reference() && value.mode == ValueMode.OWNER;
                    if (type.reference() && binding.kind() == Ast.BindingKind.LET && !slot)
                        throw unsupported("mutable borrowed binding");
                    locals.put(binding.name(), new Local(type, name, slot,
                            slot && (binding.mutableReferent() || binding.kind() == Ast.BindingKind.VAL),
                            binding.kind() == Ast.BindingKind.LET));
                    line((slot ? "Slot<" + javaType(type) + ">" : javaType(type)) + " " + name
                            + " = " + (slot ? "new Slot<>(" + value.code + ")" : value.code) + ";");
                } else if (stmt instanceof Ast.ReturnStmt ret) {
                    if (callable.constructor != null) throw unsupported("constructor control exit");
                    if (ret.value() == null) { require(VOID, function.result); line("return;"); }
                    else {
                        Value value = expression(ret.value(), true, depth + 1);
                        require(function.result, value.type);
                        if (value.type.reference() && value.mode != function.resultMode)
                            throw unsupported("returned reference has the wrong ownership mode");
                        line("return " + value.code + ";");
                    }
                } else if (stmt instanceof Ast.ExprStmt expr && expr.expression() instanceof Ast.AssignExpr assign) {
                    assignment(assign, depth + 1);
                } else if (stmt instanceof Ast.ExprStmt expr) {
                    Value value = expression(expr.expression(), false, depth + 1);
                    if (value.type != VOID) throw unsupported("discarded value requires drop lowering");
                    line(value.code + ";");
                } else if (stmt instanceof Ast.IfStmt conditional) {
                    boolean first = true;
                    for (Ast.IfBranch branch : conditional.branches()) {
                        Value test = expression(branch.condition(), false, depth + 1); require(BOOL, test.type);
                        line((first ? "if (" : "else if (") + test.code + ") {");
                        scoped(branch.body(), depth + 1); line("}"); first = false;
                    }
                    if (!conditional.elseBody().isEmpty()) { line("else {"); scoped(conditional.elseBody(), depth + 1); line("}"); }
                } else if (stmt instanceof Ast.ForOfStmt loop) {
                    if (loop.asyncIteration() || loop.bindingKind() != Ast.BindingKind.CONST || loop.mutableReferent()
                            || locals.containsKey(loop.bindingName())) throw unsupported("only readonly array iteration");
                    Value collection = expression(loop.iterable(), false, depth + 1);
                    if (collection.type.kind != Kind.ARRAY) throw unsupported("only array iteration");
                    Type element = collection.type.element;
                    String variable = "v" + nextLocal++;
                    line("for (" + javaType(element) + " " + variable + " : " + collection.code + ") {");
                    locals.put(loop.bindingName(), new Local(element, variable, false, false, false));
                    scoped(loop.body(), depth + 1);
                    locals.remove(loop.bindingName()); line("}");
                } else throw unsupported("unsupported statement " + stmt.getClass().getSimpleName());
            }
        }
        private void scoped(List<Ast.Stmt> body, int depth) {
            Set<String> prior = Set.copyOf(locals.keySet());
            block(body, depth);
            locals.keySet().retainAll(prior);
        }
        private void assignment(Ast.AssignExpr assign, int depth) {
            Ast.Expr rhs = assign.value();
            boolean transfer = rhs instanceof Ast.RuntimeCallExpr op && op.operation().equals("$binding_transfer") && op.arguments().size() == 1;
            if (transfer) rhs = ((Ast.RuntimeCallExpr)rhs).arguments().getFirst();
            Value value = expression(rhs, false, depth);
            if (assign.target() instanceof Ast.NameExpr name) {
                Local local = local(name.name()); require(local.type, value.type);
                if (!local.rebind) throw unsupported("assignment to fixed binding");
                if (local.slot) {
                    if (value.mode != ValueMode.OWNER) throw unsupported("assignment needs an owned replacement");
                    line(local.code + ".set(" + value.code + ");");
                } else {
                    if (local.type.reference()) throw unsupported("assignment through borrowed local");
                    line(local.code + " = " + value.code + ";");
                }
            } else if (assign.target() instanceof Ast.MemberExpr access) {
                Value owner = writablePlace(access.receiver());
                if (owner.type.kind != Kind.NOMINAL) throw unsupported("field assignment requires writable nominal owner");
                Field field = field(owner.type.nominal, access.member()); require(field.type, value.type);
                boolean init = callable.constructor != null && access.receiver() instanceof Ast.NameExpr name
                        && name.name().equals("self");
                if (init && !initializedFields.add(access.member()) && field.source.bindingKind() != Ast.BindingKind.LET)
                    throw unsupported("duplicate fixed field initialization");
                if (!init && field.source.bindingKind() != Ast.BindingKind.LET) throw unsupported("assignment to fixed field");
                if (field.type.reference() && value.mode != ValueMode.OWNER) throw unsupported("field assignment needs an owned replacement");
                line("(" + owner.code + ")." + field.name + " = " + value.code + ";");
            } else throw unsupported("unsupported assignment target");
        }
        private Value writablePlace(Ast.Expr expr) {
            if (expr instanceof Ast.RuntimeCallExpr borrow && borrow.operation().equals("borrow")
                    && borrow.arguments().size() == 1) return writablePlace(borrow.arguments().getFirst());
            if (expr instanceof Ast.NameExpr name) {
                Local local = local(name.name());
                if (!local.writable) throw unsupported("field assignment requires writable owner");
                return new Value(local.type, local.read(), ValueMode.BORROW);
            }
            if (expr instanceof Ast.MemberExpr member) {
                Value receiver = writablePlace(member.receiver());
                if (receiver.type.kind != Kind.NOMINAL) throw unsupported("writable projection needs a nominal owner");
                Field field = field(receiver.type.nominal, member.member());
                if (!field.source.mutableReferent() || !field.type.reference())
                    throw unsupported("readonly field projection");
                return new Value(field.type, "(" + receiver.code + ")." + field.name, ValueMode.BORROW);
            }
            throw unsupported("unsupported writable place");
        }

        private Field field(ClassId klass, String name) {
            Field field = layout(klass).fields.get(name);
            if (field == null || field.source.visibility() != Ast.Visibility.PUBLIC && !klass.equals(callable.owner))
                throw unsupported("unavailable nominal field " + name);
            return field;
        }

        private Value expression(Ast.Expr expr, boolean tail, int depth) {
            if (depth > MAX_DEPTH) throw unsupported("expression nesting budget");
            if (expr instanceof Ast.NameExpr n) {
                if (callable.constructor != null && n.name().equals("self")
                        && !initializedFields.equals(layout(callable.owner).fields.keySet()))
                    throw unsupported("use of incomplete constructor self");
                Local local = local(n.name());
                return new Value(local.type, local.read(), local.type.reference() ? ValueMode.BORROW : ValueMode.COPY);
            }
            if (expr instanceof Ast.LiteralExpr literal) {
                Object value = literal.value();
                if (value instanceof String s) return copy(TEXT, StaticJavaAotSupport.quote(s));
                if (value instanceof Long l) return copy(INT, l + "L");
                if (value instanceof Boolean b) return copy(BOOL, b.toString());
            }
            if (expr instanceof Ast.RuntimeCallExpr op && op.arguments().size() == 1) {
                if (op.operation().equals("take") && op.arguments().getFirst() instanceof Ast.NameExpr n) {
                    Local local = local(n.name());
                    if (!local.slot) throw unsupported("take requires an owning local slot");
                    return new Value(local.type, local.code + ".take()", ValueMode.OWNER);
                }
                if (op.operation().equals("borrow")) {
                    Value value = expression(op.arguments().getFirst(), false, depth + 1);
                    if (!value.type.reference() || value.mode != ValueMode.BORROW) throw unsupported("borrow requires a live reference");
                    return value;
                }
            }
            if (expr instanceof Ast.BinaryExpr binary) return binary(binary, depth);
            if (expr instanceof Ast.UnaryExpr unary) {
                Value value = expression(unary.operand(), false, depth + 1);
                return switch (unary.operator()) {
                    case "!" -> { require(BOOL, value.type); yield copy(BOOL, "!(" + value.code + ")"); }
                    case "-" -> { require(INT, value.type); yield copy(INT, "Math.negateExact(" + value.code + ")"); }
                    default -> throw unsupported("unsupported unary operator");
                };
            }
            if (expr instanceof Ast.MemberExpr member) {
                Value receiver = expression(member.receiver(), false, depth + 1);
                if (receiver.type.kind == Kind.NOMINAL) {
                    if (callable.constructor != null && member.receiver() instanceof Ast.NameExpr n && n.name().equals("self")
                            && !initializedFields.contains(member.member())) throw unsupported("read of uninitialized field");
                    Field field = field(receiver.type.nominal, member.member());
                    if (receiver.mode == ValueMode.OWNER && field.type.reference())
                        throw unsupported("borrow from temporary owning receiver");
                    return new Value(field.type, "(" + receiver.code + ")." + field.name,
                            field.type.reference() ? ValueMode.BORROW : ValueMode.COPY);
                }
                if (receiver.type.kind == Kind.ARRAY && member.member().equals("size")) return copy(INT, "(long)" + receiver.code + ".size()");
                throw unsupported("unsupported member " + member.member());
            }
            if (expr instanceof Ast.ListExpr list && list.explicitArrayConstructor()) {
                List<Value> values = list.elements().stream().map(item -> expression(item, false, depth + 1)).toList();
                if (values.isEmpty()) throw unsupported("empty array requires explicit element type");
                Type element = values.getFirst().type;
                for (Value value : values) {
                    require(element, value.type);
                    if (element.reference() && value.mode != ValueMode.OWNER) throw unsupported("array insertion needs an owned element");
                }
                return new Value(array(element), "new ArrayList<>(List.of(" + join(values) + "))", ValueMode.OWNER);
            }
            if (expr instanceof Ast.IndexExpr index) {
                return element(expression(index.receiver(), false, depth + 1),
                        expression(index.index(), false, depth + 1));
            }
            if (expr instanceof Ast.NewExpr fresh) {
                Type type = type(callable.module, fresh.type());
                if (type.kind == Kind.ARRAY && fresh.arguments().isEmpty())
                    return new Value(type, "new ArrayList<>()", ValueMode.OWNER);
                if (type.kind != Kind.NOMINAL) throw unsupported("unsupported constructor");
                ClassId klass = type.nominal;
                var constructor = klass.ast.constructor();
                if (constructor == null) {
                    List<Field> fields = layout(klass).fields.values().stream()
                            .filter(field -> field.source.initializer() == null).toList();
                    if (fields.size() != fresh.arguments().size()) throw unsupported("positional constructor arity");
                    List<Value> values = new ArrayList<>();
                    for (int i = 0; i < fields.size(); i++) {
                        Value value = expression(fresh.arguments().get(i), false, depth + 1);
                        require(fields.get(i).type, value.type);
                        if (value.type.reference() && value.mode != ValueMode.OWNER)
                            throw unsupported("positional constructor requires owned field");
                        values.add(value);
                    }
                    return new Value(type, "new " + layout(klass).name + "(" + join(values) + ")", ValueMode.OWNER);
                }
                if (constructor.visibility() != Ast.Visibility.PUBLIC && !klass.equals(callable.owner))
                    throw unsupported("unavailable constructor");
                return invoke(new Callable(klass.module, klass, null, null, constructor), null, fresh.arguments(), false, depth);
            }
            if (expr instanceof Ast.CallExpr call && !call.typeArgumentsPresent() && call.origin() == Ast.CallOrigin.DIRECT)
                return call(call, tail, depth);
            throw unsupported("unsupported expression " + expr.getClass().getSimpleName());
        }
        private Value element(Value collection, Value index) {
            if (collection.type.kind != Kind.ARRAY) throw unsupported("only checked array indexing");
            require(INT, index.type);
            Type element = collection.type.element;
            if (element.reference() && collection.mode == ValueMode.OWNER)
                throw unsupported("borrow from temporary array");
            return new Value(element, "(" + collection.code + ").get(Math.toIntExact(" + index.code + "))",
                    element.reference() ? ValueMode.BORROW : ValueMode.COPY);
        }

        private Value binary(Ast.BinaryExpr b, int depth) {
            Value left = expression(b.left(), false, depth + 1), right = expression(b.right(), false, depth + 1);
            require(left.type, right.type);
            String l = left.code, r = right.code;
            return switch (b.operator()) {
                case "eq", "neq" -> {
                    if (left.type.reference() || left.type == VOID) throw unsupported("unsupported equality domain");
                    String equality = left.type == TEXT ? "(" + l + ").equals(" + r + ")" : "(" + l + " == " + r + ")";
                    yield copy(BOOL, b.operator().equals("neq") ? "!(" + equality + ")" : equality);
                }
                case "+" -> {
                    if (left.type == TEXT) yield copy(TEXT, "(" + l + " + " + r + ")");
                    require(INT, left.type); yield copy(INT, "Math.addExact(" + l + ", " + r + ")");
                }
                case "-", "*", "/" -> {
                    require(INT, left.type);
                    String operation = switch (b.operator()) {
                        case "-" -> "subtractExact";
                        case "*" -> "multiplyExact";
                        default -> "divideExact";
                    };
                    yield copy(INT, "Math." + operation + "(" + l + ", " + r + ")");
                }
                case "<", "<=", ">", ">=" -> { require(INT, left.type); yield copy(BOOL, "(" + l + " " + b.operator() + " " + r + ")"); }
                case "&&", "||" -> { require(BOOL, left.type); yield copy(BOOL, "(" + l + " " + b.operator() + " " + r + ")"); }
                default -> throw unsupported("unsupported binary operator " + b.operator());
            };
        }
        private Value call(Ast.CallExpr call, boolean tail, int depth) {
            if (call.callee() instanceof Ast.NameExpr name) {
                if (locals.containsKey(name.name())) throw unsupported("dynamic callable");
                return invoke(function(callable.module, name.name(), call.arguments().size(), false), null, call.arguments(), tail, depth);
            }
            if (!(call.callee() instanceof Ast.MemberExpr member)) throw unsupported("dynamic call target");
            Ast.Expr receiver = member.receiver();
            if (receiver instanceof Ast.NameExpr name && !locals.containsKey(name.name())) {
                Module imported = importedModule(callable.module, name.name());
                if (imported != null) return invoke(function(imported, member.member(), call.arguments().size(), true), null, call.arguments(), tail, depth);
                ClassId klass = classByName(callable.module, name.name(), false);
                if (klass != null) return invoke(method(klass, member.member(), call.arguments().size(), true), null, call.arguments(), tail, depth);
            }
            if (receiver instanceof Ast.MemberExpr qualified && qualified.receiver() instanceof Ast.NameExpr alias && !locals.containsKey(alias.name())) {
                Module imported = importedModule(callable.module, alias.name());
                if (imported != null) {
                    ClassId klass = classByName(imported, qualified.member(), true);
                    if (klass == null) throw unsupported("unavailable imported nominal");
                    return invoke(method(klass, member.member(), call.arguments().size(), true), null, call.arguments(), tail, depth);
                }
            }
            Value value = expression(receiver, false, depth + 1);
            if (value.type.kind == Kind.NOMINAL)
                return invoke(method(value.type.nominal, member.member(), call.arguments().size(), false), value, call.arguments(), tail, depth);
            if (value.type.kind == Kind.ARRAY && member.member().equals("get") && call.arguments().size() == 1)
                return element(value, expression(call.arguments().getFirst(), false, depth + 1));
            if (value.type == TEXT && member.member().equals("replace_literal") && call.arguments().size() == 2) {
                Value target = expression(call.arguments().get(0), false, depth + 1), replacement = expression(call.arguments().get(1), false, depth + 1);
                require(TEXT, target.type); require(TEXT, replacement.type);
                return copy(TEXT, "replaceLiteral(" + value.code + ", " + target.code + ", " + replacement.code + ")");
            }
            throw unsupported("unsupported method " + member.member());
        }
        private Callable function(Module owner, String name, int arity, boolean external) {
            List<Callable> found = owner.ast.declarations().stream()
                    .filter(d -> d instanceof Ast.FunctionDecl f && f.name().equals(name) && f.parameters().size() == arity
                            && (!external || f.visibility() == Ast.Visibility.PUBLIC))
                    .map(d -> new Callable(owner, null, (Ast.FunctionDecl)d, null, null)).toList();
            if (found.size() != 1) throw unsupported("missing or ambiguous function " + name);
            return found.getFirst();
        }
        private Callable method(ClassId klass, String name, int arity, boolean isStatic) {
            List<Callable> found = klass.ast.methods().stream().filter(m -> m.name().equals(name) && m.isStatic() == isStatic
                        && m.parameters().size() == arity && (klass.equals(callable.owner) || m.visibility() == Ast.Visibility.PUBLIC))
                    .map(m -> new Callable(klass.module, klass, null, m, null)).toList();
            if (found.size() != 1) throw unsupported("missing or ambiguous method " + name);
            return found.getFirst();
        }
        private Value invoke(Callable target, Value receiver, List<Ast.Expr> args, boolean tail, int depth) {
            Code code = lower(target);
            if (args.size() != code.params.size()) throw unsupported("call arity mismatch");
            List<Value> arguments = new ArrayList<>();
            if (target.instance()) {
                if (receiver == null) throw unsupported("missing receiver");
                require(nominal(target.owner), receiver.type);
                arguments.add(receiver);
            } else if (receiver != null) throw unsupported("unexpected static receiver");
            for (int i = 0; i < args.size(); i++) {
                Ast.Param formal = target.parameters().get(i);
                Value value = expression(args.get(i), false, depth + 1);
                require(code.params.get(i), value.type);
                if (!formal.consuming() && (formal.mutable() || formal.type().isBorrow() && formal.type().mutableBorrow())) {
                    Value writable = writablePlace(args.get(i));
                    require(value.type, writable.type);
                }
                if (formal.consuming() && value.type.reference() && value.mode != ValueMode.OWNER)
                    throw unsupported("consuming formal requires explicit owner transfer");
                arguments.add(value);
            }
            return new Value(code.result, callCode(code, !tail, join(arguments)), code.resultMode);
        }
    }

    private static Value copy(Type type, String java) { return new Value(type, java, ValueMode.COPY); }
    private static String join(List<Value> values) { return String.join(", ", values.stream().map(Value::code).toList()); }
    private static void require(Type expected, Type actual) { if (!expected.equals(actual)) throw unsupported("static type mismatch " + expected.kind + "/" + actual.kind); }
    private static IllegalArgumentException unsupported(String reason) { return new IllegalArgumentException("ATTO_STATIC_NOMINAL_AOT: " + reason); }
}

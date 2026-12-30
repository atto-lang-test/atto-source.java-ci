# Bounded list guest compiler

This explicit compiler entry point uses the strict Java parser. The general
launcher still rejects comprehensions. The compiler emits straight-line
Java and LLVM IR with ordinary loops and conditionals. It does not embed
Atto source, a parser, or a guest interpreter in the generated program.
There is no implicit change to NativeBuildMode or release qualification.

Run `bash ci/list-aot/test.sh` from the repository with a GraalVM 25 JDK,
Native Image and clang installed. A JVM run alone is insufficient. The
test builds separate executables for each fixture and checks a deliberately
reversed result as a control. LC01–07 and LC11–14 are copies from
atto-lang/atto-platform-conformance@7aa8ef12ba301dc0cea49e6b370b1ff385ac61f6.

With compiled parser classes in CLASSES, compile one guest into a fresh directory.

```sh
java -cp "$CLASSES" dev.oreslang.parser.ListAot input.atto out
clang -O2 -x ir out/guest.ll -o out/llvm
javac -d out out/Guest.java
native-image --no-fallback -cp out -o out/native Guest
```

The profile requires a single public int main, explicit val integer or
List<int> or List<bool> locals, and a literal exit or conditional choice of exit codes.
Sources are homogeneous integer or Boolean lists or dependent list literals. Integer operands must
stay in a conservatively proven signed 32-bit interval. No effectful calls,
borrowed elements, arbitrary iterators, captures, escaping lists, or actor
execution are accepted. Bound the profile to 32 qualifiers per comprehension,
128 statements, 8192 aggregate element slots and 65536 generator visits.
The element-slot bound counts static sites. The Java target may allocate
temporary arrays repeatedly. These limits are compiler profile restrictions,
not language guarantees. The LLVM target assumes a 64-bit host with libc.

The list profile retains an Ast.ComprehensionExpr with head location and
ordered clause operands. Qualified calls can supply a dependent generator
source. The bound on visits includes activations of inner comprehensions.
Ordinary parser modes still refuse to hand these nodes to unprepared visitors.

Run `z3 ci/list-aot/bounds.smt2` and expect five unsat results. These are
local mathematical obligations for initialized prefixes, filtered append,
nested cardinality and integer bounds. They do not prove that emitted
instructions refine the model, or establish general ownership safety.

Boolean projections store canonical 0 or 1 in the existing 64-bit element
slots. Loads recover a Boolean before evaluating guards. A declared
List<bool> gives an empty literal its element type. Mixed elements,
implicit integer truthiness, and arithmetic on Booleans are rejected.

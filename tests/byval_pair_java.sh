#!/bin/sh
# From repository root with a JDK supporting the project's Java 22 sources.
set -eu
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cat > "$tmp/Build.java" <<'JAVA'
import dev.oreslang.parser.ByvalPairSource;
import java.nio.file.*;
public class Build {
    public static void main(String[] args) throws Exception {
        String s = Files.readString(Path.of(args[0]));
        String code = ByvalPairSource.compile(s);
        for (String variant : new String[]{s.replace("byval Point", "Point"),
                s.replace("byval Point", "byval borrow! Point"),
                s.replace("): u64", ") -> u64"), s.replace("read_y(p)", "read_y(borrow! p)")}) {
            if (variant.equals(s) || !code.equals(ByvalPairSource.compile(variant)))
                throw new AssertionError("loan equivalence");
        }
        for (String bad : new String[]{s.replace("u64 n;", "Point n;"),
                s.replace("Cell y;", "Cell x;"), s.replace("p.x.n", "p.x"),
                s.replace("p.y.n", "p.y.z"), s.replace("byval Point", "mut byval Point"),
                s.replace("byval Point", "byval mut Point"),
                s.replace("read_y(p)", "read_y(take! p)"),
                s.replace("read_y(p)", "read_y(share! p)"),
                s.replace("read_y(p)", "read_y(borrow ! p)"),
                s.replace("read_y(p)", "read_y(borrow!p)"),
                s.replace("read_y(p)", "sum(p)"), s.replace("p.x.n", "p"),
                s.replace("return p.x.n;", "set p.x.n = 1; return p.x.n;"),
                s + "fnc late(byval Point p): u64 { return p; }"}) {
            try {
                ByvalPairSource.compile(bad);
                throw new AssertionError("accepted invalid input: " + bad);
            } catch (IllegalArgumentException expected) {
                String diagnostic = bad.contains("borrow!p") ?
                        "E_BANG_KEYWORD_WHITESPACE" : "E_BYVAL_";
                if (!expected.getMessage().contains(diagnostic)) throw expected;
            }
        }
        Files.writeString(Path.of(args[1]), code);
    }
}
JAVA
cat > "$tmp/Peer.java" <<'JAVA'
public class Peer {
    public static void main(String[] args) {
        if (AttoPair.atto_pair_sum(17,23) != 40 ||
            AttoPair.atto_pair_sum(-10,9) != -1 ||
            AttoPair.atto_pair_sum(Long.MAX_VALUE,1) != Long.MIN_VALUE ||
            AttoPair.atto_pair_read_x(4,9) != 4 || AttoPair.atto_pair_read_y(4,9) != 9)
            throw new AssertionError();
        try {
            AttoPair.atto_pair_sum(-1,1);
            throw new AssertionError("overflow wrapped");
        } catch (ArithmeticException expected) {
            if (!"u64 overflow".equals(expected.getMessage())) throw expected;
        }
        System.out.println("PASS nested byval JVM primitive calls and u64 overflow");
    }
}
JAVA
# Compile the lexer dependency closure on the class path. The full runtime
# module descriptor requires Graal and database dependencies unrelated to it.
mkdir "$tmp/src"
ln -s "$PWD/src/main/java/dev" "$tmp/src/dev"
javac -proc:none -sourcepath "$tmp/src" -d "$tmp" "$tmp/Build.java"
java -cp "$tmp" Build tests/byval_pair_java.atto "$tmp/AttoPair.java"
javac -proc:none -d "$tmp" "$tmp/AttoPair.java" "$tmp/Peer.java"
javap -classpath "$tmp" -public -s AttoPair > "$tmp/descriptor"
test "$(grep -Fc 'descriptor: (JJ)J' "$tmp/descriptor")" = 3
java -Xint -cp "$tmp" Peer
java -cp "$tmp" Peer

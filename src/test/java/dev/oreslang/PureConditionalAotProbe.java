package dev.oreslang;

import dev.oreslang.compiler.PureConditionalCompiler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public final class PureConditionalAotProbe {
    private static String source(String value) {
        return "pub fnc main(int x): int { const int y = " + value + "; return y; }";
    }

    private static void reject(String src, String reason) {
        try {
            PureConditionalCompiler.check(src);
            throw new AssertionError("accepted " + src);
        } catch (IllegalArgumentException expected) {
            if (!expected.getMessage().contains(reason)) throw new AssertionError(src, expected);
        }
    }

    public static void main(String[] args) throws Exception {
        var programs = List.of(
            "if x > 10 then const int a = x * 2; a + 1; elif x > 0 then x else 0 fi",
            "if x eq 0 then 42 elif x * x > 99 then 7 else 3 fi",
            "if x > 0 then if x > 2 then 8 else 7 fi else 6 fi",
            "(x + 1) * (if x > 0 then x + 2 else x - 2 fi) + 3",
            "if x eq 0 then 42 else x + 9223372036854775807; 7 fi",
            "if x eq 1 then 42 elif (x + 9223372036854775807) > 0 then 1 else 2 fi",
            "if x > 0 then const int a = x + 1; a else const int a = x - 1; a fi",
            "if true then 42 else x + 9223372036854775807 fi",
            "x > 0 ? 1 : 2",
            "if x > 0 then 2, 3 else 4; 5; fi",
            "unless x > 0 then 8 elif x > 2 then 9 else 7 fi",
            "ifnot x eq 1 then 10 else 11 fi"
        );
        int id = 0;
        for (String p : programs) {
            var output = PureConditionalCompiler.compile(source(p));
            if (output.blocks() < 4) throw new AssertionError(p);
            Path dir = Files.createDirectories(Path.of(args[0], Integer.toString(id++)));
            Files.writeString(dir.resolve("AttoGuest.java"), output.javaSource());
            Files.writeString(dir.resolve("guest.c"), output.c());
        }
        reject(source("if x then 1 else 2 fi"), "BOOL");
        reject(source("if true then 1 elif x then 2 else 0 fi"), "BOOL");
        reject(source("if true then 1 else false fi"), "expected INT");
        reject(source("if true then 1 else io() fi"), "E_IF_EFFECT");
        reject(source("if true then 1 elif io() then 2 else 3 fi"), "E_IF_EFFECT");
        reject(source("if true then 1 else const int a = io(); a fi"), "E_IF_EFFECT");
        reject(source("if true then 1 else x = 4; 3 fi"), "E_IF_EFFECT");
        reject("pure fnc bad(int n): int { return io(); } pure fnc wrapper(int n): int { return bad(n); } "
                + source("if true then 1 else wrapper(x) fi"), "E_PURE_EFFECT");
        PureConditionalCompiler.check("pure fnc twice(int n): int { return n * 2; } "
                + source("if true then twice(x) else 3 fi"));
        System.out.println(id + " programs emitted, 9 typed checks passed");
    }
}

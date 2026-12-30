package dev.oreslang.parser;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

public final class ListAotTest {
    private static void reject(String source, String code) {
        try {
            Parser.lowerListProgram(source);
            throw new AssertionError("admitted " + source);
        } catch (IllegalArgumentException e) {
            if (!e.getMessage().contains(code)) throw new AssertionError(source, e);
        }
    }

    public static void main(String[] args) throws Exception {
        Path cases = Path.of(args[0]);
        for (var entry : Map.of("LC11", "E_LIST_GUARD", "LC12", "E_LIST_ITERABLE",
                "LC13", "E_LIST_PROJECTION", "LC14", "E_LIST_COMPREHENSION_MIXED").entrySet()) {
            Path src = cases.resolve(entry.getKey() + ".atto");
            Path out = Path.of(args[1], entry.getKey());
            try {
                ListAot.main(new String[]{src.toString(), out.toString()});
                throw new AssertionError(entry.getKey());
            } catch (IllegalArgumentException e) {
                if (!e.getMessage().contains(entry.getValue()) || Files.exists(out)) throw new AssertionError(e);
            }
        }
        String prefix = "pub fnc main(): int { val List<int> xs = [1, 2]; val List<int> r = list! ";
        String suffix = "; return 42; }";
        reject(prefix + "for x in [], -> x > 0" + suffix, "E_LIST_PROJECTION");
        reject(prefix + "for x in xs, when false, -> missing" + suffix, "E_LIST_SCOPE");
        reject(prefix + "for x in [x], -> x" + suffix, "E_LIST_SCOPE");
        reject(prefix + "for x in xs, -> x * 2147483647" + suffix, "E_LIST_RANGE");
        reject(prefix + "for x in xs, ".repeat(14) + "-> x" + suffix, "E_LIST_STORAGE");
        reject(prefix + "for x in xs, ".repeat(17) + "-> x" + suffix, "E_LIST_WORK");
        reject(prefix + "for x in xs, -> x; val int leak = x" + suffix, "E_LIST_SCOPE");
        reject(prefix + "for x in xs, -> x; val List<int> alias = r" + suffix, "E_LIST_DESTINATION");
        try (var paths = Files.list(cases)) {
            for (Path path : paths.sorted().toList()) {
                String file = path.getFileName().toString();
                if (!file.endsWith(".atto") || file.matches("LC1[1-4]\\.atto")) continue;
                ListAot.main(new String[]{path.toString(), Path.of(args[1], file.replace(".atto", "")).toString()});
            }
        }
    }
}

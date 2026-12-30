package dev.oreslang.compiler;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

final class StaticNominalAotCompilerTest {
    @TempDir Path root;

    private static final String PROGRAM = """
            define class Child as
              pub let int value = 21;
            end
            define class Parent as
              pub let mut Child child;
            end
            fnc child(Parent p): Borrow<Child> { return p.child; }
            fnc update(mut Parent p): void {
              set p.child.value <- p.child.value + 1;
              return;
            }
            pub fnc main(): int {
              val Parent p = new Parent(new Child());
              val view = child(p);
              val old = view.value;
              update(borrow! p);
              return old + p.child.value - 1;
            }
            """;

    @Test
    void inferredReturnedFieldLoanEndsAtLastUse() throws Exception {
        Path entry = Files.writeString(root.resolve("main.atto"), PROGRAM);
        Path output = root.resolve("classes");
        var generated = StaticNominalAotCompiler.compileExecutable(entry, Map.of(), output);
        assertEquals(3, generated.callableCount());
        assertEquals(2, generated.nominalCount());
        assertFalse(generated.javaSource().contains("OresEvalRootNode"));
        assertFalse(generated.javaSource().contains("Ast."));
        try (var loader = new URLClassLoader(new URL[]{output.toUri().toURL()}, getClass().getClassLoader())) {
            var main = loader.loadClass(generated.binaryName());
            assertEquals(42L, main.getMethod("run").invoke(null));
            assertEquals(42L, main.getMethod("run").invoke(null));
            assertNotNull(main.getMethod("main", String[].class));
        }
    }

    @Test
    void liveLoanAndReadonlyProjectionRejectBeforeClassPublication() throws Exception {
        Path entry = Files.writeString(root.resolve("conflict.atto"), PROGRAM.replace(
                "val old = view.value;\n  update(borrow! p);",
                "update(borrow! p);\n  val old = view.value;"));
        Path output = root.resolve("conflict-classes");
        var conflict = assertThrows(RuntimeException.class,
                () -> StaticNominalAotCompiler.compileExecutable(entry, Map.of(), output));
        assertTrue(conflict.getMessage().contains("E_BORROW"), conflict::toString);
        assertFalse(Files.exists(output));

        Path readonly = Files.writeString(root.resolve("readonly.atto"),
                PROGRAM.replace("let mut Child child", "let Child child"));
        Path readonlyOutput = root.resolve("readonly-classes");
        var error = assertThrows(RuntimeException.class,
                () -> StaticNominalAotCompiler.compileExecutable(readonly, Map.of(), readonlyOutput));
        assertTrue(error.getMessage().contains("E_MUTABILITY"), error::toString);
        assertFalse(Files.exists(readonlyOutput));
    }

    @Test
    void namedLifetimeSelectorUsesBothRealInputRecords() throws Exception {
        Path entry = Files.writeString(root.resolve("named.atto"), """
                define class Record as pub val int key; end
                fnc select_value<lt! a>(bool first, Borrow<Record, lt=a> left,
                        Borrow<Record, lt=a> right): Borrow<Record, lt=a> {
                    if first do return left; fi
                    return right;
                }
                pub fnc main(): int {
                    val left = new Record(84);
                    val right = new Record(2);
                    val n = select_value(true, left, right).key;
                    val d = select_value(false, left, right).key;
                    return n / d;
                }
                """);
        Path output = root.resolve("named-classes");
        var generated = StaticNominalAotCompiler.compileExecutable(entry, Map.of(), output);
        try (var loader = new URLClassLoader(new URL[]{output.toUri().toURL()}, getClass().getClassLoader())) {
            assertEquals(42L, loader.loadClass(generated.binaryName()).getMethod("run").invoke(null));
        }
        String escaping = Files.readString(entry).replace("val n = select_value(true, left, right).key;",
                "val view = select_value(true, left, right); val n = view.key;");
        Path invalid = Files.writeString(root.resolve("escaped.atto"), escaping);
        Path invalidOutput = root.resolve("escaped-classes");
        var error = assertThrows(RuntimeException.class, () ->
                StaticNominalAotCompiler.compileExecutable(invalid, Map.of(), invalidOutput));
        assertTrue(error.getMessage().contains("E_LIFETIME"), error::toString);
        assertFalse(Files.exists(invalidOutput));
    }

    @Test
    void rejectsUnsupportedReachableOperationWithoutArtifact() throws Exception {
        Path entry = Files.writeString(root.resolve("option.atto"), """
                fnc option(): Option<int> { return Some(1); }
                pub fnc main(): int { val result = option(); return result.unwrap(); }
                """);
        Path output = root.resolve("unsupported");
        assertThrows(RuntimeException.class, () ->
                StaticNominalAotCompiler.compileExecutable(entry, Map.of(), output));
        assertFalse(Files.exists(output));
    }
}

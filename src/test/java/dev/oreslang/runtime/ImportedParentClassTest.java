package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** A class may extend a class that another file declares. Inherited code keeps seeing its own file's names. */
final class ImportedParentClassTest {
    private static final String TAG = """
            pub define class Tag as
              pub let int n = 100;
              pub times(int k): int { return self.n * k; }
            end
            """;
    private static final String BASE = """
            import class Tag from "./tag.atto";
            fnc secret(int n): int { return n + 7; }
            define class Helper as
              pub let int v = 3;
            end
            pub define class Base as
              pub let int value = 8;
              pub let Helper held = new Helper();
              private let int hidden = 4;
              pub hook(): int { return 1; }
              pub via_hook(): int { return self.hook() + self.hook(); }
              pub bare_hook(): int { return hook() + 0; }
              pub via_file(): int { val Helper h = new Helper(); return secret(h.v) + self.hidden; }
              pub via_import(): int { val Tag t = new Tag(); return t.times(2) - 190; }
              pub held_value(): int { return self.held.v + 0; }
              pub static fnc make(): int { return secret(20); }
            end
            """;
    private static final String MID = """
            import class Base from "./base.atto";
            pub define class Mid extends Base as
              pub let int extra = 5;
              pub sum(): int { return self.value + self.extra; }
            end
            """;
    /** secret and Helper have the names of private declarations in base.atto. */
    private static final String DERIVED = """
            import class Base from "./base.atto";
            import class Mid from "./mid.atto";
            fnc secret(int n): int { return 999; }
            define class Helper as
              pub let int v = 500;
            end
            define class D extends Base as
              pub hook(): int { return 20; }
            end
            define class E extends Mid as
              pub hook(): int { return self.extra; }
            end
            define class F extends E as
            end
            """;

    @TempDir Path temp;

    private String run(String source) throws Exception {
        Files.writeString(temp.resolve("tag.atto"), TAG);
        Files.writeString(temp.resolve("base.atto"), BASE);
        Files.writeString(temp.resolve("mid.atto"), MID);
        Path main = temp.resolve("main.atto");
        Files.writeString(main, source);
        var out = new ByteArrayOutputStream();
        LinkedProgramRunner.run(main, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                out, new ByteArrayOutputStream());
        return out.toString(StandardCharsets.UTF_8).trim();
    }

    private String print(String declarations, String statements, String value) throws Exception {
        return run(declarations + "pub routine main() -> void { " + statements
                + " stdio.println(" + value + "); return; }\n");
    }

    @ParameterizedTest
    @CsvSource({
            "D, via_hook(), 40", "D, bare_hook(), 20", "Base, via_hook(), 2",
            "D, via_file(), 14", "D, via_import(), 10", "D, held_value(), 3",
            "E, via_hook(), 10", "E, sum(), 13", "E, via_file(), 14", "F, via_hook(), 10", "F, via_import(), 10",
    })
    void inheritedMethodsDispatchVirtuallyAndRunInTheirOwnFile(String type, String call, String expected)
            throws Exception {
        assertEquals(expected, print(DERIVED,
                "val " + type + " o = new " + type + "(); val int n = o." + call + ";", "n"));
    }

    @Test
    void staticFunctionsAreInherited() throws Exception {
        assertEquals("27", print(DERIVED, "val int n = D.make();", "n"));
    }

    @Test
    void aBaseTypedVariableRunsTheOverride() throws Exception {
        assertEquals("40", print(DERIVED, "val Base o = new D(); val int n = o.via_hook();", "n"));
    }

    @Test
    void anotherFileCallsTheOverrideWithoutImportingIt() throws Exception {
        Files.writeString(temp.resolve("reader.atto"), "import class Base from \"./base.atto\";\n"
                + "pub fnc ask(borrow Base b): int { return b.via_hook(); }\n");
        assertEquals("40", print("import fnc ask from \"./reader.atto\";\n" + DERIVED,
                "val Base o = new D(); val int n = ask(borrow! o);", "n"));
    }

    @ParameterizedTest
    @CsvSource({"D, Base, yes", "D, D, yes", "D, Mid, no", "E, Mid, yes", "E, Base, yes", "Base, Mid, no",
            "Base, Base, yes"})
    void typeTestsSeeImportedClasses(String created, String tested, String expected) throws Exception {
        assertEquals(expected, print(DERIVED, "val Base o = new " + created + "();",
                "(o is type " + tested + ") ? \"yes\" : \"no\""));
    }

    @Test
    void namespacedParentsAndTheirInterfacesResolve() throws Exception {
        String unit = """
                pub interface Named as
                  name(): int;
                end
                pub define class Base implements Named as
                  pub let int value = 8;
                  pub name(): int { return self.value + 1; }
                end
                pub define class Other as
                  pub let int value = 9;
                end
                """;
        Files.writeString(temp.resolve("lib.atto"), "define pub module lib as\n" + unit + "end\n");
        Files.writeString(temp.resolve("root.atto"), unit);
        for (String imports : new String[] {
                "import module lib from \"./lib.atto\";\n", "import * as lib from \"./root.atto\";\n"}) {
            String derived = imports + "define class D extends lib.Base as\nend\n";
            assertEquals("9", print(derived, "val D o = new D(); val int n = o.name();", "n"), imports);
            assertEquals("yes", print(derived, "val lib.Base o = new D();",
                    "(o is type lib.Base) ? \"yes\" : \"no\""), imports);
        }
        assertEquals("yes", print("import module lib from \"./lib.atto\";\ndefine class D extends lib.Base as\nend\n",
                "val lib.Base o = new D();", "(o is type lib.Named) ? \"yes\" : \"no\""));
    }

    @Test
    void privateMembersStayPrivateToTheirClass() {
        Exception failure = assertThrows(Exception.class, () -> print(DERIVED, "val D o = new D();", "o.hidden"));
        assertTrue(String.valueOf(failure.getMessage()).contains("private field 'Base.hidden'"), failure.toString());
    }

    /** Each file extends a class of the other. */
    @Test
    void importCyclesLink() throws Exception {
        Files.writeString(temp.resolve("left.atto"), """
                import class RightBase from "./right.atto";
                pub define class LeftBase as
                  pub n(): int { return 1; }
                end
                pub define class Left extends RightBase as
                  pub m(): int { return self.n() * 10; }
                end
                """);
        Files.writeString(temp.resolve("right.atto"), """
                import class LeftBase from "./left.atto";
                pub define class RightBase as
                  pub n(): int { return 2; }
                end
                pub define class Right extends LeftBase as
                  pub m(): int { return self.n() * 10; }
                end
                """);
        assertEquals("30", print("import class RightBase from \"./right.atto\";\nimport class LeftBase from \"./left.atto\";\n"
                + "import class Left from \"./left.atto\";\nimport class Right from \"./right.atto\";\n",
                "val Left l = new Left(); val Right r = new Right(); val int n = l.m() + r.m();", "n"));
    }
}

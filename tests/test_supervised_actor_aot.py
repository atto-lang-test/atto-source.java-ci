import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "tools"))
from supervised_actor_aot import generate, CompileError


class LifecycleTests(unittest.TestCase):
    def test_explicit_owner_and_bindings(self):
        source = (ROOT / "tools/supervised/ordinary.atto").read_text()
        for before, after in (
            (" under workers", ""),
            ("under workers", "under other"),
            ("under workers", "under workers under workers"),
            ("under workers", "with { supervisor = workers; supervisor = workers; }"),
            ("ActorMail<int>", "ActorMail<bool>"),
            ("val reply =", "val worker ="),
            ("41", "9223372036854775807"),
            ("self.end();", ""),
            ("worker.send", "other.send"),
            ("worker.get_done", "worker.get_ready"),
            ("mail.value", "other.value"),
        ):
            self.assertIn(before, source)
            with self.subTest(before=before, after=after), self.assertRaises(CompileError):
                generate(source.replace(before, after))
        self.assertIn("Math.addExact(mail, 1L)", generate(source))

    def test_terminal_bounds_and_forwarding(self):
        source = (ROOT / "tools/supervised/siblings.atto").read_text()
        self.assertIn("child1.send(reply0,", generate(source))
        with self.assertRaisesRegex(CompileError, "E_REPLY_BINDING"):
            generate(source.replace("intermediate.value", "result.value"))
        with self.assertRaisesRegex(CompileError, "E_OVERFLOW"):
            generate(source.replace("28", "9223372036854775800"))
        for name in ["cpu", "gpu", "quantum"]:
            with self.assertRaisesRegex(CompileError, "E_NAME"):
                generate(source.replace("intermediate", name))

    def test_eight_and_nine(self):
        source = (ROOT / "tools/supervised/ordinary.atto").read_text()
        for count in (8, 9):
            code = source.split("val worker")[0]
            for i in range(count):
                code += f"val w{i} = spawn A1() under workers; await w{i}.get_ready();"
            for i in range(count):
                arg = f"r{i-1}.value" if i else "0"
                code += f"w{i}.send({arg}); val r{i} = (await w{i}.outputs.next()).value.unwrap();"
            code += f"stdio.stdout.write(r{count-1}.value);"
            code += "".join(f"await w{i}.get_done();" for i in range(count)) + "return; }"
            if count == 8:
                self.assertEqual(generate(code).count("workers.spawn("), 8)
            else:
                with self.assertRaisesRegex(CompileError, "E_CHILD"):
                    generate(code)


if __name__ == "__main__":
    unittest.main()

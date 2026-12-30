"""Static Java backend for the bounded supervised integer lifecycle profile."""
from pathlib import Path
import re
import sys
from atto_static_actor_aot import Parser, CompileError, MAX_SOURCE, long_literal, source_tokens

RESERVED = frozenset("""
define serial actor receive main end return spawn val with under self await pub
async routine supervisor int void workers stdio cpu gpu quantum true false
if else mut const let task suspends raise throw panic ActorMail
""".split())


class Lifecycle(Parser):
    def expect(self, sequence):
        for word in sequence.split():
            self.take(word)

    def binding(self):
        word = self.identifier()
        if word in RESERVED or word[0] == "_":
            raise CompileError("E_NAME")
        return word

    def scalar(self):
        if not re.fullmatch(r"0|[1-9][0-9]{0,18}", self.peek() or ""):
            raise CompileError("E_LITERAL")
        return self.integer()

    def parse(self):
        self.take("define")
        serial = self.peek() == "serial"
        if serial:
            self.take("serial")
        self.take("actor")
        actor = self.binding()
        self.expect("as receive ( ActorMail < int >")
        mail = self.binding()
        self.expect(") : void { self . send ( " + mail + " . value +")
        delta = self.scalar()
        self.expect(") ; self . end ( ) ; return ; } end pub async routine main ( ) : void {")
        children = []
        while self.peek() == "val":
            self.take("val")
            name = self.binding()
            if name in children or len(children) >= 8:
                raise CompileError("E_CHILD")
            self.expect("= spawn " + actor + " ( )")
            if self.peek() == "under":
                self.expect("under workers")
            elif self.peek() == "with":
                self.expect("with { supervisor = workers ; }")
            else:
                raise CompileError("E_SUPERVISOR_REQUIRED")
            self.expect("; await " + name + " . get_ready ( ) ;")
            children.append(name)
        if not children:
            raise CompileError("E_SPAWN")
        replies = []
        for child in children:
            self.expect(child + " . send (")
            if not replies:
                initial = value = self.scalar()
            else:
                if self.take() != replies[-1]:
                    raise CompileError("E_REPLY_BINDING")
                self.expect(". value")
            value += delta
            if value >= 1 << 63:
                raise CompileError("E_OVERFLOW")
            self.expect(") ; val")
            reply = self.binding()
            if reply in children or reply in replies:
                raise CompileError("E_NAME")
            self.expect("= ( await " + child + " . outputs . next ( ) ) . value . unwrap ( ) ;")
            replies.append(reply)
        self.expect("stdio . stdout . write ( " + replies[-1] + " . value ) ;")
        for child in children:
            self.expect("await " + child + " . get_done ( ) ;")
        self.expect("return ; }")
        if self.peek() is not None:
            raise CompileError("E_TRAILING")
        return serial, delta, initial, len(children)


def generate(source):
    if not source.isascii() or len(source) > MAX_SOURCE or re.search(r"[^\t\r\n -~]", source):
        raise CompileError("E_SOURCE")
    # Angle brackets are admitted only in the checked ActorMail<int> header.
    tokens = source_tokens(source.replace("\r", "\n"), actor_mail=True)
    serial, delta, initial, count = Lifecycle(tokens).parse()
    statements = [
        "package dev.oreslang.runtime;",
        "public final class AttoGeneratedMain {",
        "    private static long receive(long mail) {",
        "        return Math.addExact(mail, " + long_literal(delta) + ");",
        "    }",
        "    public static void main(String[] args) {",
        f"        try (var workers = new StaticWorkers({count})) {{",
    ]
    for i in range(count):
        statements.append(f"            var child{i} = workers.spawn({str(serial).lower()});")
    for i in range(count):
        payload = long_literal(initial) if not i else f"reply{i-1}"
        statements.append(f"            long reply{i} = child{i}.send({payload}, AttoGeneratedMain::receive);")
    statements.append(f"            workers.write(reply{count-1});")
    for i in range(count):
        statements.append(f"            child{i}.done();")
    return "\n".join(statements + ["        }", "    }", "}", ""])


def main():
    if len(sys.argv) != 2:
        raise CompileError("expected one .atto source")
    path = Path(sys.argv[1])
    if path.suffix != ".atto" or path.is_symlink() or not path.is_file():
        raise CompileError("E_SOURCE")
    with path.open("rb") as stream:
        raw = stream.read(MAX_SOURCE + 1)
    sys.stdout.write(generate(raw.decode("ascii")))


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError) as error:
        print(error, file=sys.stderr)
        sys.exit(1)

#!/bin/sh
# Optional first argument is the external lifecycle check.sh from platform conformance.
set -eu
root=$(CDPATH='' cd "$(dirname "$0")/.." && pwd)
build=$(mktemp -d)
trap 'rm -rf "$build"' EXIT
export FORGE_LIFECYCLE_BUILD="$build"
: "${CXX:=c++}" "${CC:=cc}"
export CXX
compile() {
    "$CXX" -std=c++20 -pthread -Wall -Wextra -Werror -I"$root" "$@"
}
compile "$root/compiler/actor_source.cpp" "$root/compiler/supervised_scalar_main.cpp" -o "$build/compiler"
"$CC" -std=c11 -Wall -Wextra -Werror -c "$root/runtime/arena/ActorOwnedI64Heap.c" -o "$build/heap.o"
compile -c "$root/runtime/scalar_actor.cpp" -o "$build/actor.o"
compile -c "$root/runtime/supervised_scalar.cpp" -o "$build/host.o"
adapter="$root/verification/supervised_scalar.sh"
if [ "$#" = 1 ]; then sh "$1" "$adapter"; fi
cat > "$build/test.atto" <<'ATTO'
define serial actor Minus as
  receive(ActorMail<int> incoming): void {
    self.send(incoming.value + -5);
    self.end();
    return;
  }
end

pub async routine main(): void {
  val a = spawn Minus() under workers;
  await a.get_ready();
  val b = spawn Minus() with { supervisor = workers; };
  await b.get_ready();
  a.send(-8);
  val previous = (await a.outputs.next()).value.unwrap();
  b.send(previous.value);
  val answer = (await b.outputs.next()).value.unwrap();
  stdio.stdout.write(answer.value);
  await a.get_done();
  await b.get_done();
  return;
}
ATTO
"$adapter" "$build/test.atto" > "$build/out" 2> "$build/events" || { cat "$build/events" >&2; exit 1; }
printf '%s' -18 | cmp - "$build/out"
printf 'ready Serial\nready Serial\nsent\nsent\noutput\ndone\ndone\n' | cmp - "$build/events"
reject() {
    sed "$1" "$build/test.atto" > "$build/mutant.atto"
    code=0
    "$build/compiler" "$build/mutant.atto" > "$build/out" 2> "$build/events" || code=$?
    test "$code" = 1
    test ! -s "$build/out"
    grep -F "$2" "$build/events" >/dev/null
}
reject 's/ under workers//' E_SUPERVISOR_REQUIRED
reject 's/previous.value/answer.value/' E_REPLY_BINDING
reject 's/val answer/val a/' E_REPLY_BINDING
reject 's/await b.get_ready/await a.get_ready/' 'unexpected token'
reject 's/supervisor = workers/supervisor = bogus/' 'unexpected token'
reject 's/incoming.value/unknown.value/' 'unexpected token'
reject 's/-8/9223372036854775808/' 'scalar initializer overflow'
reject 's/return;/return; extra;/' 'unexpected token'
reject '$s/}/} extra/' 'trailing supervised source'
# Trusted host policy denies the second reservation. No partial trace may
# escape, and balanced() runs before reporting the quota error.
"$build/compiler" "$build/test.atto" > "$build/two.cpp"
if [ -c /dev/full ]; then
    compile "$build/two.cpp" "$build/heap.o" "$build/actor.o" "$build/host.o" -o "$build/full"
    code=0
    "$build/full" > /dev/full 2> "$build/events" || code=$?
    test "$code" = 1
    printf 'E_ACTOR_OUTPUT\n' | cmp - "$build/events"
fi
sed 's/, true, 2); }$/, true, 2, 1); }/' "$build/two.cpp" > "$build/denied.cpp"
compile "$build/denied.cpp" "$build/heap.o" "$build/actor.o" "$build/host.o" -o "$build/denied"
code=0
"$build/denied" > "$build/out" 2> "$build/events" || code=$?
test "$code" = 1
test ! -s "$build/out"
printf 'E_SPAWN_QUOTA\n' | cmp - "$build/events"
echo 'PASS supervised Forge checked signed chain, 9 parser denials, quota rollback'

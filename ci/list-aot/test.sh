#!/usr/bin/env bash
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
dir=$(mktemp -d)
trap 'rm -rf "$dir"' EXIT
base=src/main/java/dev/oreslang
testbase=src/test/java/dev/oreslang/parser
sed "s|^|$base/|" ci/list-aot/sources.txt >"$dir/sources"
javac -d "$dir/compiler" @"$dir/sources" "$testbase"/{ListAotTest,ListComprehensionParserV1Test}.java
java -cp "$dir/compiler" dev.oreslang.parser.ListComprehensionParserV1Test
java -cp "$dir/compiler" dev.oreslang.parser.ListAotTest ci/list-aot/cases "$dir"
check_exit() {
    local actual=0
    "$1" || actual=$?
    echo "$case_id $1 returned $actual, expected $expected"
    test "$actual" -eq "$expected"
}
for case_id in LC01 LC02 LC03 LC04 LC05 LC06 LC07 flags filter empty_flags pairs shadow nested reversed; do
    expected=42
    if [[ $case_id == reversed ]]; then expected=1; fi
    guest="$dir/$case_id"
    clang -O2 -x ir "$guest/guest.ll" -o "$guest/llvm"
    javac -d "$guest" "$guest/Guest.java"
    native-image --no-fallback -Ob -cp "$guest" -o "$guest/native" Guest
    mkdir "$guest/run"
    mv "$guest/llvm" "$guest/native" "$guest/run/"
    (cd "$guest/run"; check_exit ./llvm; check_exit ./native)
done

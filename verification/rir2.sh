#!/bin/sh
# Compare raw text with independent GNU assembly at each operand width.
set -eu
cd "$(dirname "$0")/.."
test "$(uname -sm)" = 'Linux x86_64' || exit 77
d=$(mktemp -d)
trap 'rm -rf "$d"' EXIT
g++ -std=c++20 -O2 -Wall -Wextra -Werror -fsanitize=undefined -fno-sanitize-recover=all experiments/rir2.cpp -o "$d/emit"
for width in 08 16 32 64; do
  case "$width" in
    08) suffix=b; acc=al; tmp=cl; stride=1 ;;
    16) suffix=w; acc=ax; tmp=cx; stride=2 ;;
    32) suffix=l; acc=eax; tmp=ecx; stride=4 ;;
    64) suffix=q; acc=rax; tmp=rcx; stride=8 ;;
  esac
  top=$((15*stride))
  printf 'RIR2 %s 16\na0015\ns1501\nx0115\nw1500\n' "$width" | "$d/emit" > "$d/code"
  cat >"$d/ref.s" <<ASM
.text
mov$suffix $top(%rdi),%$acc
add$suffix %$acc,(%rdi)
mov$suffix $stride(%rdi),%$acc
sub$suffix %$acc,$top(%rdi)
mov$suffix $top(%rdi),%$acc
xor$suffix %$acc,$stride(%rdi)
mov$suffix (%rdi),%$acc
mov$suffix $top(%rdi),%$tmp
mov$suffix %$acc,$top(%rdi)
mov$suffix %$tmp,(%rdi)
ret
mov$suffix (%rdi),%$acc
mov$suffix $top(%rdi),%$tmp
mov$suffix %$acc,$top(%rdi)
mov$suffix %$tmp,(%rdi)
mov$suffix $top(%rdi),%$acc
xor$suffix %$acc,$stride(%rdi)
mov$suffix $stride(%rdi),%$acc
add$suffix %$acc,$top(%rdi)
mov$suffix $top(%rdi),%$acc
sub$suffix %$acc,(%rdi)
ret
ASM
  as --64 "$d/ref.s" -o "$d/ref.o"
  objcopy -O binary -j .text "$d/ref.o" "$d/ref"
  cmp "$d/ref" "$d/code"
done
reject() {
  rc=0
  "$d/emit" < "$d/input" > "$d/out" || rc=$?
  test "$rc" = 1 && test ! -s "$d/out" || exit 1
}
for row in a0000 x0002 w0101 s0200 z0100 a0001x; do
  printf 'RIR2 64 02\n%s\n' "$row" > "$d/input"
  reject
done
printf 'RIR2 64 02\n' > "$d/input"
reject
for i in $(seq 256); do printf 'w0001\n'; done >> "$d/input"
"$d/emit" < "$d/input" > "$d/out"
test -s "$d/out"
printf 'w0001\n' >> "$d/input"
reject
echo 'All four widths match GNU as. Eight invalid records rejected.'

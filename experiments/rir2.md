# Standalone Forge RIR2 emitter

On Linux x86-64 run sh verification/rir2.sh from the checkout root. This
compares all four operand widths with GNU as and checks rejection of malformed
input. Build the emitter with g++ -std=c++20 -O2 experiments/rir2.cpp -o emit.
It consumes one canonical RIR2 file on stdin and writes binary text on stdout.
Discard all output on failure. Never execute unchecked bytes.

The first function starts at zero and the second at the inverse offset
returned by the independent check-forge.c validator in atto-formal-verification.
Each takes one SysV RDI pointer to a private, initialized, packed array of
2 through 16 little-endian unsigned words. Both leaf functions use the
accumulator, RCX and flags. No frame, imports, relocations or per-step log.
Validate the raw and linked text against independently selected RIR2 before
calling the functions. The formal harness supplies trusted symbol bindings.
The driver is experimental and separate from production Forge guest compilation.

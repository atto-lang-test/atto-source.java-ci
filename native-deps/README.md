# Native scalar AOT preview

On Linux x86-64 the opt-in command below emits System V assembly. It parses
one native import and a single return call with two signed i64 literals.
The package, symbol and lowercase SHA-256 must come from the trusted host.

```sh
oresforge --native-dep-v1 regular archive_store append_blocking "$hash" append.atto > guest.s
cc guest.s "$LLVM_REPO/native-deps/launch.c" -o guest
```

The emitter has no LLVM dependency. The C launcher is the common process ABI
from atto-source.llvm PR 2547. It rechecks the grant and replaces the guest
process with the trusted package manager. This mode is for regular hosted
builds only. Never give a tenant access to the executable, host arguments
or launcher. Sealed images and non-x86-64 targets are outside this profile.

Run sh tests/native_dependency.sh to exercise the independent compiler entry
point and check signed bounds, tenant rejection and the generated machine
call. Set ATTO_FORGE_DRIVER to the complete oresforge binary to exercise its
CLI. For the real database test, pass this same variable to check-persistent.sh
in atto-source.llvm. The driver emits assembly and rejects unsupported syntax
before execution. It does not parse general Atto programs or expose raw FFI.

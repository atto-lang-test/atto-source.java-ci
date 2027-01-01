# Hostile tenant suite, from Java

Runs the shared attack table from `atto-source.llvm` (`tests/tenant-vm/hostile-suite`) against the shared
tenant-VM core, embedded in a JVM through the foreign function API. The rules are in that folder's README. While
it runs, other threads force garbage collections and take implicit null checks, because the JVM and the core both
handle SIGSEGV.

```sh
cmake -S LLVM/tools/tenant-vm -B core && cmake --build core            # libtenantvm
# LLVM/tests/tenant-vm lowers the guest, to lowered/hostile_bounds
java -XX:TieredStopAtLevel=1 --enable-native-access=ALL-UNNAMED HostileSuite.java core/libtenantvm.so GUEST SHA256 CASES_TSV
```

`-XX:TieredStopAtLevel=1` matters. The optimizing compiler soon replaces a null check that keeps failing with a
plain branch, and then the run no longer shows that the two signal handlers get along. Run it without the flag as
well.

For a Graal native image, `reachability-metadata.json` lists the native calls:

```sh
javac -d classes HostileSuite.java
native-image -cp classes -H:ConfigurationFileDirectories=$PWD --enable-native-access=ALL-UNNAMED HostileSuite
```

Needs JDK 22 or later. Passing does not admit untrusted tenants to this backend. That also needs the Spectre
tests and an outside security review.

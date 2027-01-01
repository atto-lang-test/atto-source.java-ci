# Hostile tenant suite, in several Graal isolates

A tenant's container here is a Graal isolate, with the tenant's guest on the tenant-VM core that all Atto backends
share (`libtenantvm`). This test shows that the two fit together in one process. Each isolate starts its own host on the
one core, runs all 31 attacks at the same time as the others, and is then torn down. At the end the first isolate runs
the suite again. With the last two arguments, each isolate also runs the compiled `.atto` actors of `AttoSuite`, which take
typed messages, of `FilesSuite`, which read and write files in a new folder in the current one, of `HttpSuite`, which call
servers on 127.0.0.1, of `UpgradeSuite`, which go on with other code, and of
`DeploySuite`, where an operator does that.

It needs `dev.atto.tenancy` and `verification/tenant-vm-hostile-suite`, which come from atto-source.java, and the
`nativeimage` and `word` jars of the Graal SDK, in the version of the JDK.

```sh
H=../tenant-vm-hostile-suite
javac -cp nativeimage.jar:word.jar -d classes ../../src/main/java/dev/atto/tenancy/*.java $H/*.java IsolateSuite.java
native-image -cp classes -H:+UnlockExperimentalVMOptions -H:ConfigurationFileDirectories=$PWD/$H \
    --enable-native-access=ALL-UNNAMED IsolateSuite
./isolatesuite 6 core/libtenantvm.so GUEST SHA256 CASES_TSV GUESTS_FOLDER ATTO_CASES_TSV
```

ATTO_CASES_TSV can also be the table of AttoAssembly programs, if their guest is in GUESTS_FOLDER too. That format is experimental
and only for reviewed code.

What an isolate adds is a separate Java heap for each tenant. It does not confine the guest. The core does that, with
its own memory cage, deadlines and kill.

Every isolate has its own copy of the rule that a process uses one core library, so nothing stops two isolates from
loading different ones. Use the same path in all of them.

Passing does not admit untrusted tenants. That also needs the Spectre tests and an outside security review.

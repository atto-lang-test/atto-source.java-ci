# JVM rendezvous guest experiment

This tool lowers the checked select IR into Java 21 source. Node runs the
frontend and emitter only. Java executes the guest, including channel storage,
pending tickets, matching, commit, cancellation and checked arithmetic.

Use atto-source.js at 21d1f9955d02991883846d3e0d61069ca4911544 and
atto-platform-conformance at 177a248b54b8c481e58d342e4dbb81e15f0d0cb7.
Run from the Java repository root with JDK 21 and Node 24.

```sh
export ATTO_JS=/path/to/atto-source.js
plans=/path/to/atto-platform-conformance/fixtures/select-plans
node tools/select-rendezvous-v1/test.mjs "$ATTO_JS" "$plans"
python3 "$plans/rendezvous-v1/check.py" --adapter tools/select-rendezvous-v1/run.sh
```

The batch test compiles all guest bodies together, using a fresh lane per
program. The adapter runs one fresh JVM per guest. The 16 negative cases test
the shared frontend. They do not establish independent Java parser coverage.

## Boundaries

This is a straight-line, single-owner execution profile. A live ticket sees
published changes. A snapshot retains the arm table at registration. An edit
batch publishes once. Group matching stages assignments before consuming any
input and excludes self-matches. Every successful pump iteration retires at
least one wait. Pending work with no producer at join fails deterministically.

Only immediate deadlines are supported. Positive delays, arm handles and
selection index access are outside this profile. The lane is isolated from
production ChannelRuntime and actor scheduling. No multi-actor suspension,
fairness, GraalVM Native Image or production CLI parity is claimed.

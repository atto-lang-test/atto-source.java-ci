# Sustained Truffle mailbox and recovery timings

Moved from the shared recovery notes, [ATTO_THEATRE_OTP_RECOVERY.md in atto-source.java](https://github.com/atto-lang/atto-source.java/blob/main/docs/ATTO_THEATRE_OTP_RECOVERY.md). It was measured by OpenAI Codex on the branch of [atto-source.java #3996](https://github.com/atto-lang/atto-source.java/pull/3996), before the repositories split, and has not been repeated here.

## Sustained mailbox and recovery comparison

JFR samples from the native-carrier JVM put guest member lookup on the
hot path. Mail envelopes and actor field reads now use a small dispatcher.
Direct fields avoid allocating an inheritance cycle guard. Visibility,
uninitialized-state checks and the inherited path still apply. The cached
method suspension check already covers synchronous loop backedges.

Run the optional long test in fresh VMs after compiling both suites as above.

```sh
mvn -Dores.runtime.carriers=native -Dtheatre.sustained=true \
  '-Dtest=TheatreRecoveryTest#repeatedCrashToFirstUsefulReplies' surefire:test
erl -noshell -pa target/otp -eval 'supervisor_retirement_tests:bench_sustained(), halt().'
```

The steady interval is a closed-loop request to C. Discard 20,000 requests
and measure 80,000 individually. Then discard 1,000 crash cycles and measure
3,000. The very first replacement of C must reply with 1 despite the old
counter reaching 100,000. Keep the shorter default workload separate.

[Both series](theatre-sustained-samples.txt) used the same test sources.
Within each series, alternate the order of the old and new Java processes
and run OTP after each pair. A separate build ran during part of the first
series, so the table reports the repeat with no other build scheduled by
this test. Values are medians of five per-process percentiles in µs.

| Interval | Implementation | p50 | p95 | p99 |
| --- | --- | ---: | ---: | ---: |
| steady | Java before | 11.792 | 22.958 | 31.667 |
| steady | Java after | 10.250 | 16.959 | 24.625 |
| steady | Erlang/OTP | 0.583 | 0.625 | 0.750 |
| healthy | Java before | 14.916 | 33.750 | 58.250 |
| healthy | Java after | 12.084 | 26.583 | 44.000 |
| healthy | Erlang/OTP | 0.584 | 1.375 | 2.958 |
| neighbor | Java before | 22.958 | 55.167 | 96.083 |
| neighbor | Java after | 18.042 | 41.458 | 66.959 |
| neighbor | Erlang/OTP | 11.000 | 31.791 | 39.167 |
| recovery | Java before | 90.792 | 224.667 | 374.583 |
| recovery | Java after | 76.791 | 188.208 | 296.750 |
| recovery | Erlang/OTP | 18.875 | 43.042 | 55.500 |

Java's steady and recovery p50s improved in both series. The first series
had a higher healthy p99 after the change, so these runs do not establish
uniform tail improvements. OTP still leads in all four intervals. These
are local end-to-end timings with different runtime and failure paths.
They do not measure an open-loop service at saturation.

The independent [TCP pressure test](https://github.com/atto-lang/atto-source.java/pull/3999)
holds 40 guest reads, fills each reader mailbox, cycles 32 worker failures
and checks 2,048 other guest actors on one shared carrier. Cancellation and
restart exhaustion must both close the affected channel before any peer
replies. The matching native scheduler test uses 32 distinct panic receipts
and host callbacks, so it cannot supply a guest recovery latency.

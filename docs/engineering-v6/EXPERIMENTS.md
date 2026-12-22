# FLUX — Experiments Index (F0.4)

Index only. Each experiment's full record lives in its own
report; verdicts below are copied from those records, not
re-derived. Evidence levels per `VERIFICATION.md`.

| # | Experiment | Record | Verdict |
|---|---|---|---|
| E1 | Fixed performance-policy comparison (burst/adaptive/range/tail/storage-gate combos across scenarios) | `F3.7-POLICY-COMPARISON.md` | No fixed policy robust across scenarios → all V2 machinery remains flag-OFF by default; legacy paths unchanged when off |
| E2 | Cronet embedded transport probe (dependency added, APK measured, conformance attempted) | `F6.2-CRONET-EVALUATION.md` | REJECTED: debug APK 8,290,463 → 19,158,388 B (+10,867,925, ~2.3×) from per-ABI native `libcronet`; native code cannot run in the JVM/Robolectric lane so zero HTTP/3 benefit was measurable; dependency reverted, OkHttp behind `FluxHttpTransport` retained. Revisit triggers recorded in the report |
| E3 | Direct-destination storage strategy (capability probe, space policy) | `F6.3-STORAGE-STRATEGY.md` | Hybrid adopted; direct-pending writes capability-GATED OFF pending device proof (measured peak: stage+export 2×S vs direct 1×S) |
| E4 | Native-code profiling triage (Amdahl bounds on SHA-256/copy/chooseBytes) | `F6.4-PROFILING-TRIAGE.md` | Native work REJECTED quantitatively (spec P=5%, S=2 → ~2.6% ceiling; <10% bound); device Perfetto/CPU/thermal profiling owed at L3 |
| E5 | Reference simulator policy ranking | `lab/FluxReferenceSimulatorTest`, `lab/FluxPolicyComparisonTest` | L1 ranking aid only; never device or competitive evidence |

Standing rule (N-12): an experiment verdict is only as
strong as its evidence level. E2 was decided on a measured
2.3× APK-size regression with no measurable benefit —
revisit only if a revisit trigger in the E2 record fires
AND a device lane exists to run the conformance suite.

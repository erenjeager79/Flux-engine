# FLUX V6.1 — Verification Evidence (F0.4)

Append-only evidence log. Labels per P19 §15: evidence levels are
CI (compile + JVM tests on GitHub Actions), L1 simulation,
L2 controlled HTTP (MockWebServer), L3 owner device (not yet).
Sandbox egress blocks CI log/artifact downloads from the agent
environment; step conclusions are read via the GitHub API and
artifacts are downloaded from the Actions run page by the owner.

## Green CI history (branch arena/66a6870b-flux-engine unless noted)

| Run | Commit | Result | Content verified |
|---|---|---|---|
| 50665877157 | main | SUCCESS | pre-existing baseline (main) |
| 50681065899 | ea56330 | SUCCESS | F1.1 LearnRulesV2 (85 tests) |
| 50681329504 | ea56330 | SUCCESS | fresh APK artifact build |
| 50683497636 | 749b784 | SUCCESS | F0.3 P18 gate scripts wired (85 floor) |
| 50684106602 | 4e0119c | SUCCESS | F1.8 FluxSafeName (99 floor) |
| 50684557684 | f9f8568 | SUCCESS | F0.2 versionCode 9 / 0.5.3 |
| 50684692863 | a7d14b4 | SUCCESS | F1.6 stage preservation |
| 50684841235 | 835b456 | SUCCESS | F1.2 worker histogram (108 floor) |
| 50684997408 | f45ebfb | SUCCESS | F1.3 protocol attribution (117 floor) |
| 50685117477 | 77a04ac | SUCCESS | F1.4 monotonic clock (122 floor) |
| 50685241585 | 7b5e226 | SUCCESS | F1.5 milestone discard (124 floor) |
| 50685359100 | ca1dc3a | SUCCESS | F1.9 zero/tiny suite (129 floor) |
| 50685643280 | 65b5661 | SUCCESS | F1.7 typed errors + F1.11 guards (135 floor) |

## Failures (root-caused, not hidden)

| Run | Commit | Root cause | Correction |
|---|---|---|---|
| 50680870499 | 401dbef | `assertEquals(Long,Long,Long)` overload unresolved in new test | 2-arg assert (ea56330) |
| 50685506918 | 2e86b57 | Worker 403 via httpError became plain IOException; `retryable()` returns true for unclassified IOExceptions → blind retry | Single typed `FluxHttpException` for all statuses; retryable() status gate (65b5661) |

## Test floor progression (scripts/check_test_reports.py --minimum)

63 (pre-existing inline gate) → 85 (F1.1) → 99 (F1.8) → 108 (F1.2)
→ 117 (F1.3) → 122 (F1.4) → 124 (F1.5) → 129 (F1.9) → 132 (F1.7)
→ 135 (F1.11) → 137 (F1.10, pending CI confirmation)

## Evidence levels achieved

- CI / unit: all tasks above.
- L2 (MockWebServer): F1.6–F1.10 engine behaviors, F1.9 zero/tiny.
- L1 simulation: rule-level Python mirrors used pre-implementation
  for F1.1/F1.8 (design aid only; Kotlin tests are the evidence).
- L3 device: NONE yet — owner-only. No device, benchmark, or
  DMPro-comparison claim is made anywhere in this repo.

## F0.1 baseline pin (supersedes history above as the live pointer)

Previous entries are retained as append-only history. The
current pinned baseline:

| Property | Value |
|---|---|
| Run | 50777036590 (FLUX Engineering Verification, SUCCESS) |
| Commit | e8cc79f (branch `arena/66a6870b-flux-engine`) |
| Tests | 406 green, floor `--minimum 406` in build.yml |
| Application | `com.flux.engine.passive`, versionCode 10, versionName 0.6.0 |
| Artifacts | `FLUX-APK` 8,296,675 B; `FLUX-Benchmark-APK` 6,818,422 B (F8.4) |
| APK SHA-256 | Inside each artifact as `SHA256.txt` (blob-host downloads are egress-blocked in the agent sandbox; the owner reads them from the Actions run page) |
| Green-gate evidence | Run URL + step conclusions via Checks API replace the literal "screenshot" wording of F0.1: this environment is headless and cannot capture Actions UI screenshots. Substituted explicitly, not silently |
| Evidence ceiling | CI compile + JVM unit tests (L1/L2). L3 device: still NONE — owner-only (F4.11/F7.1/F7.2) |

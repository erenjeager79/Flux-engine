# M1 Performance Engineering APK — Release Notes

- **Milestone:** M1 (after Phase 3) — **NOT FINAL, NOT STABLE**
- **Version:** 0.6.0 (versionCode 10), package `com.flux.engine.passive`
- **Date:** 2026-12-21
- **Build:** debug APK signed with the Android debug key,
  produced and verified by CI (apksigner + aapt badging).
  Artifact `FLUX-APK` contains the APK, `SHA256.txt`,
  `BUILD-COMMIT.txt`, signature and metadata summaries.
  Verify with `sha256sum -c SHA256.txt` before installing.
- **Tests:** 239 unit/lab tests, CI floor 239, all green
  (`build.yml` on GitHub Actions; no local Android toolchain
  was available during development).

## Included (Phases 0–3)

- Correctness foundation (Phase 1): learn rules, dominant-worker
  histogram, protocol attribution, monotonic metrics, milestone
  discard on fallback, zero/tiny-file handling, typed HTTP
  errors with a single retryable gate, scheduler guards,
  weak-ETag single-stream safety.
- Laboratory (Phase 2): deterministic reference simulator,
  fault fixture (throttling, truncation, mid-transfer ETag
  change), ownership property tests, startup critical-path
  markers.
- Performance engineering (Phase 3), **all default-off flags**:
  - F3.1 strict bounded buffer pools + guarded write loop.
  - F3.2 header-gated parallel activation (off).
  - F3.3 Adaptive V2 multiphase controller (off).
  - F3.4 Range V2 duration-targeted allocation (off).
  - F3.5 predictive tail planner, single helper (off;
    observe mode available scheduler-side).
  - F3.6 storage-pressure gate on write latency (off).
  - F3.7 simulator policy comparison + keep/revert decisions
    (`F3.7-POLICY-COMPARISON.md`): legacy AUTO retained as
    default; nothing default-enabled on simulator evidence.
  - F3.8 textual diagnostics surface (Diagnostics button;
    redacted, no URLs/paths).

Default behaviour is therefore the pre-Phase-3 production
path, with Phase-3 instrumentation (counters, discard
accounting, write timing) observable but inert.

## Known limitations

1. **No device validation.** All verification is CI unit/lab
   tests plus MockWebServer integration tests. Real-device
   radio, storage, thermal, and OEM behaviour are unmeasured.
2. **Simulator ≠ reality.** Policy comparisons use the F2.1
   fair-share simulator (no congestion, loss, connection-reuse
   costs, or AUTO dynamics modelling).
3. **Debug-signed APK.** Not a release build; do not ship to
   users as-is. Sideload for engineering evaluation only.
4. **Feature flags default off.** F3.2–F3.6 code paths are
   exercised in tests, not by default in this build.
5. minSdk 29 / targetSdk 34, AGP 8.5.2, Kotlin 1.9.24 as
   configured in `Flux/app/build.gradle`.

## Required device checks before any default-on decision

- [ ] Install M1 on a physical Android 10+ device; verify
      signature/sha256 of the downloaded artifact.
- [ ] Download a large file over Wi-Fi; verify size + SHA-256
      shown in-app matches an independent checksum.
- [ ] Pause/resume and cancel mid-transfer; resume completes
      with correct content.
- [ ] Range-rejected server (ETag change mid-transfer)
      falls back cleanly with correct final content.
- [ ] Weak-ETag server completes single-stream correctly.
- [ ] Nearly-full storage: failure surfaces cleanly, staged
      file preserved, no corruption of prior downloads.
- [ ] Diagnostics button renders all sections; no URLs or
      paths present; milestones show — where unavailable.
- [ ] Record: first-byte time, completion time, worker counts,
      stalls/retries for one Wi-Fi and one cellular transfer;
      attach to the F3.7 re-evaluation.
- [ ] Screen-off download completes.
- [ ] Repeat the Wi-Fi download with each Phase-3 flag
      enabled one at a time (engineering builds only) and
      record paired comparisons for F3.7 §6 triggers.

## Evidence index

- CI runs: build/test floor 239; APK verification, SHA-256,
  badging and step-summary metadata in the `FLUX-APK` artifact.
- Reports: `F3.7-POLICY-COMPARISON.md` (this directory).
- Backlog: `backlog.yaml` F3.1–F3.9 COMPLETE.

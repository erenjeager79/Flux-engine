# FLUX — Continuation Record (P18 §16, P19 §19)

CURRENT BRANCH: arena/66a6870b-flux-engine
CURRENT COMMIT: see git log (this record trails code commits by one docs commit)
LAST GREEN COMMIT: e8cc79f (run 50777036590, SUCCESS, 406 tests) — F8.4 deliverables + benchmark APK; live pin in VERIFICATION.md
CURRENT APK: FLUX-APK + FLUX-Benchmark-APK artifacts on latest green Actions run (debug-signed engineering builds; benchmark = non-debuggable variant)
CURRENT SIGNING IDENTITY: CI debug certificate per run (fingerprint in artifact signature.txt). No release identity established — owner-held F8.5 decision
CURRENT VERIFIED TEST COUNT: 406 (floor `--minimum 406` in .github/workflows/build.yml)
CURRENT CHECKPOINT: Phases 0–6 implementation complete to CI/L2 evidence; Phase 8 F8.1–F8.4 complete; autonomous work exhausted — remainder is owner-gated (below)
LAST COMPLETED MICRO-TASKS: F8.1 review (4 defects fixed), F8.2 security audit, F8.3 traceability, F8.4 deliverables pack + benchmark APK, F0.1/F0.4 memory completion, F8.5 RC assessment (NOT PASSED — blocked)
NEXT MICRO-TASK: owner round-7 retest of Phase 9 queue + Done history (FIFO drain, batch paste, background-finish Done row; MASTER-PROMPT.md SS5b + F4.11 round 6), then F7.1/F7.2 owner device work. MASTER-PROMPT.md is the continuation contract — read it first every session.
OPEN RELEASE BLOCKERS: F7.1, F7.2 (owner device/approvals); F4.11 device report; release signing identity. V1.0 RC gate evaluated in F8.5-RC-ASSESSMENT.md: NOT PASSED
UNVERIFIED FEATURES: everything at L3 — background/screen-off behaviour, fsync semantics on device, visual UI, all competitive performance claims. No device verification has occurred
KNOWN PERFORMANCE LIMITATIONS: V2 policies (burst/adaptive/range/tail/storage-gate) implemented but flag-OFF by default on F3.7 evidence; Cronet rejected on size (F6.2); native rejected on Amdahl bounds (F6.4)
REQUIRED OWNER ACTIONS: install latest FLUX-APK on a physical Android 10+ device and report pause/resume/persist/background behaviour (F4.11); allocate device+network time for F7.1 paired benchmarks; approve ≥1 GB transfers for F7.2 when ready; decide release signing identity for F8.5

## Standing constraints (do not regress)

- Correctness > user policy > server limits > storage safety >
  budgets > measured > learning > exploration > tail (P19 §5).
- Never fabricate measurements; UNVERIFIED stays UNVERIFIED (N-12).
- Current version: versionCode 10 / 0.6.0 (M1 lineage). Version
  progression beyond this is an intentional F8.5 RC-gate act.
- Local sandbox has no JDK/Android SDK: builds/tests via GitHub
  Actions only; CI logs/artifacts are egress-blocked for the agent
  (use API step conclusions + annotations).
- Dev-branch only; no force-push, no destructive git operations (N-17).

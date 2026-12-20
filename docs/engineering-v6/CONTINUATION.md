# FLUX V6.1 — Continuation Record (P18 §16, P19 §19)

CURRENT BRANCH: arena/66a6870b-flux-engine
CURRENT COMMIT: see git log (docs commits may trail code commits)
LAST GREEN COMMIT: 65b5661 (run 50685643280) + F1.10 tests at 3ee90d6 pending
CURRENT APK: FLUX-APK artifact on latest green Actions run (debug-signed engineering build)
CURRENT SIGNING IDENTITY: CI debug certificate (fingerprint in run logs; agent sandbox cannot fetch logs — read from Actions page if needed)
CURRENT VERIFIED TEST COUNT: 135 confirmed; 137 with F1.10 pending CI
CURRENT CHECKPOINT: Phase 1 (measurement & critical correctness) F1.1–F1.11 implemented to CI/L2 evidence level
LAST COMPLETED MICRO-TASK: F1.10 identity pins (pending CI), before that F1.7+F1.11 (65b5661)
NEXT MICRO-TASK: Phase 2 lab entry (F2.1 deterministic simulator per backlog) or F0.1/F0.4 evidence-doc completion; then Phase 3 performance (F3.x) toward M1
OPEN RELEASE BLOCKERS: none for engineering APK; V1.0 RC blocked on Phases 2–8 + L3 device verification (owner)
UNVERIFIED FEATURES: all performance claims vs competitors (no L3/benchmark evidence exists); Cronet/Native (Phase 6, not started); Room/controller persistence (Phase 4, not started)
KNOWN PERFORMANCE LIMITATIONS: adaptive scheduler is pre-V6 reference (trial policy C.04-era); BURST header-gated activation not implemented (Phase 3); learning now requires dominant-productive majority + negotiated-protocol attribution (F1.2/F1.3)
REQUIRED OWNER ACTIONS: L3 device tests when milestones are announced (install APK from Actions artifacts, run checklist in run summary); provide P15–P19-class packages only if new ones are authored (archive currently complete 21/21)

## Standing constraints (do not regress)

- Correctness > user policy > server limits > storage safety >
  budgets > measured > learning > exploration > tail (P19 §5).
- Never fabricate measurements; UNVERIFIED stays UNVERIFIED (N-12).
- V0.5.2 preserved as historical candidate; current version 9 / 0.5.3.
- Local sandbox has no JDK/Android SDK: builds/tests via GitHub
  Actions only; CI logs/artifacts are egress-blocked for the agent
  (use API step conclusions; owner downloads artifacts).
- Preserve working CI; extend additively (P18 §02). Test floor in
  build.yml must only rise with permanently added tests.

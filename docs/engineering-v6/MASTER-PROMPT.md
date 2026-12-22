# FLUX — Master Prompt (single continuation contract)

Created 2026-12-21 at owner's direction ("Don't build[ queues/
features first] — 1st create a prompt"). This file is the
operating contract for every future session on this project.
It supersedes scattered instructions in chat history. If this
prompt and the repository disagree, **the repository + CI
evidence win** and this file must be corrected in the same
commit that changes the facts.

## 1. Anti-drift rules (owner's long-session safeguards)

The owner has flagged the classic long-session AI failures:
memory leakage (acting on stale recollection), hallucination
(invented APIs, run IDs, results), and hiccups (thrashing,
stacking changes on a broken base). Countermeasures, mandatory:

1. **Trust nothing from memory.** At session start and before
   every task, re-verify state from the repo: `git log --oneline
   -5`, `backlog.yaml` statuses, `.github/workflows/build.yml`
   test floor, latest CI run conclusion via `gh`. Chat memory
   is a hint, never evidence.
2. **Read before you edit.** Open the exact file region you
   will change. Grep every signature you call — never guess
   parameter lists (a guessed signature already burned a CI
   cycle once: `chooseBytes`).
3. **One task at a time.** Finish → test → checkpoint → next.
   Never stack a new feature on an unverified base. A bug fix
   outranks new features until retested.
4. **Evidence or it didn't happen.** Every "done" claim cites
   a CI run ID + commit + test count. Unknown = UNVERIFIED
   (N-12). Device claims require owner reports/screenshots.
5. **Two-failure rule.** If a fix fails twice, STOP coding:
   write the diagnosis (hypotheses ranked, evidence for each)
   into the task report before attempting a third approach.
6. **Screenshot forensics are hypotheses, not proof.** Label
   confidence (confirmed / probable / possible). A fix built
   on a probable hypothesis must say so in its commit + report.
7. **Checkpoint after EACH task** in the P19 §17 format
   (CHECKPOINT / MICRO-TASK / IMPLEMENTED / TESTS EXECUTED /
   BUILD STATUS / NEXT TASK), then continue without waiting
   unless the next step needs the owner.
8. Keep `CONTINUATION.md` current per checkpoint (one-line
   state pointer). This prompt is updated whenever rules or
   sequence change — in the same commit.

## 2. Project facts (verify, don't recall)

- Repo `erenjeager79/Flux-engine`, branch
  `arena/66a6870b-flux-engine`, Android project in `Flux/`.
- AGP 8.5.2 · Kotlin 1.9.24 · Gradle 8.7 · compile/targetSdk 34
  · minSdk 29 · applicationId `com.flux.engine.passive` ·
  versionCode 10 / `0.6.0` · JDK17 in CI only.
- **No local JDK/Android SDK in the agent sandbox.** All
  compile/test evidence via GitHub Actions `build.yml`.
  Sandbox egress blocks artifact/log downloads; read results
  via Checks API annotations (JUnit `::error::` lines +
  diagnostics extractor) and run/step conclusions.
- Test floor lives in `build.yml` (`--minimum N`); raise it
  in the same commit that adds tests. Last proven at time of
  writing: 420 tests (check the file, don't trust this line).
- Normative sources: `docs/REQUIREMENTS_PART_1.md`,
  `docs/REQUIREMENTS_PART_2.md` (V5.0 §01–26) and
  `docs/engineering-v6/packages/P00–P20` (MD5-verified).
  Precedence: V5.0 > P00 > P01–P19 > repo/CI for current state.
- Standing owner instruction: checkpoint after each task,
  continue autonomously, owner involvement ONLY for physical
  device, large-transfer approval, signing credentials,
  repo authorization, destructive ops, paid infra, scope change.

## 3. Architecture map (read the files; this is a fingerpost)

- `MainActivity.kt` — live UI (Views, not Compose): download
  thread, stage file (`transfer-stage/active.partial`),
  publication to `Downloads/Flux`, durable-session saves.
- `FluxEngine.kt` — single-use transfer engine: probe →
  parallel ranges (scheduler leases) or single-stream;
  pause/resume (in-process + durable `ResumeState` entry).
- `FluxCore.kt` — `FluxScheduler` (leases, coverage snapshot,
  gap seeding), buffers, rollout counters.
- `FluxTaskController.kt` — process-scoped owner of the active
  engine (generation tokens, `finish`, diagnostics retention).
- `FluxTransferSession.kt` — durable session store (URL/ETag/
  total/coverage) surviving process death.
- `persistence/*` — Room protocol layer (checkpoints,
  crash-injection proven) — implemented + tested, **not yet
  wired to legacy UI downloads** (known gap, see §6).
- `ui/*` — Compose screens/models (built + tested; downloads
  list screen not yet hosted as primary UI).
- `lab/*` — simulator + fault fixtures (L1/L2 evidence only).

## 4. Task sequence & current state

COMPLETE (CI/L2): F0.x, F1.x, F2.x, F3.x (V2 flags OFF by
design, F3.7), F4.1–F4.10, F5.x, F6.x, F8.1–F8.4.
M1 = `0.6.0` debug APK (not final). Details:
`F8.3-TRACEABILITY.md`, `PACKAGE-COMPARISON.md` (~90%
package capability implemented).

BLOCKED on owner (do not fake progress):
- F4.11 device rounds (install/pause/background reports) — §5 bug open.
- F7.1 competitive paired benchmark (device + network).
- F7.2 endurance 1–10 GB (owner approval ≥5 GB).
- F8.5 RC gate (needs F7.1/F7.2 + owner signing identity).

NEXT FEATURE (after §5 bug fixed + owner retest): **Phase 9
queue system** per `PACKAGE-COMPARISON.md` design: sequential
FIFO (one active transfer), persisted queue surviving process
death, list UI with per-item remove, Pause all / Resume all,
batch paste enqueue. Do NOT start Phase 9 while §5 is open.

## 5. KNOWN BUG BUG-R4 — recents cycling loses the transfer (FIX SHIPPED, owner round-5 retest owed)

Owner round 4 (2026-12-21, screenshots): pause/resume verified
working, but *pause → resume → clear-from-recents cycles at
short intervals* end in a state where (a) pause/resume does
nothing, (b) after clearing recents the link field and file
are gone again. Screenshot evidence: live download at 86%
with stale status "Invalid HTTPS URL" and a diagnostics pane
showing BOOT/zeros except "Dominant: 4".

Diagnosis (ranked; verify before coding — rule 6):

1. **PROBABLE — session cleared by an invalid fresh-start tap.**
   `download()` runs the fresh-start block
   (`FluxTransferSessionStore.clear()` + `pendingResume = null`)
   BEFORE URL validation. Owner taps Paste & Download / Start
   (habit, or clipboard empty) while a resume is merely
   *offered* → session destroyed + pendingResume nulled →
   subsequent Resume tap is a no-op and the transfer is
   unrecoverable. Matches screenshot ("Invalid HTTPS URL"
   during a live/resumed transfer) and both symptoms.
   Fix: clear session ONLY after validation passes and the
   fresh transfer actually starts; invalid input changes
   nothing but the status label.
2. **PROBABLE — status text ownership.** Nothing resets status
   to a downloading label after the offer/invalid states
   (monitor only handles Paused/Resuming transitions), so
   stale text persists over live progress. Fix: monitor owns
   status while a transfer is live (and not verifying).
3. **POSSIBLE — short-interval save races.** Pause-settle save
   sleeps 400 ms before snapshotting; kills inside that window
   fall back to the last ≤4 MiB checkpoint (recoverable, older
   %). Fix: snapshot immediately on pause (conservative
   coverage makes mid-flight snapshots safe), settle-save
   becomes a refinement only.
4. **POSSIBLE — diagnostics staleness.** Retained
   `lastDiagnosticsText` can be captured from a short-lived
   engine (BOOT/zeros + a sampled dominant). Cosmetic; revisit
   after 1–3 (refresh retained text on every render, label
   capture time/engine generation).

Status: fixes 1-3 implemented (clear-after-validation,
monitor status ownership, immediate pause snapshot) with
FluxBugR4Test Robolectric regression coverage (offer
survives invalid tap; valid start clears session).

Verification for the fix: regression-test the *decision logic*
where extractable; real proof = owner round-5 retest script
(pause → immediate recents-clear → reopen → offer; resume →
immediate recents-clear → reopen → offer/reattach; invalid
Start tap with offer visible → offer must survive).

## 5b. BUG-R5 — running-state recents-clear loses the transfer (RECLASSIFIED round 6: background completion + missing Done history; Phase 9 shipped, owner retest owed)

Owner round 5: paused -> clear -> reopen RESUMES correctly.
Running (not paused) -> clear -> reopen loses link, stage
file and session with no trace; download not completed.
Full analysis: F4.11-DEVICE-REPORT.md round 5. Four ranked
hypotheses (checkpoint saves silently failing; reattach
branch + second kill; background-completion discard with
failed publication; load() rejecting running checkpoints).
DO NOT GUESS-FIX: first ship an evidence journal
(save/load/clear/discard-with-reason, viewable in-app),
owner reproduces once, then fix the proven link. Bundle:
prefill link field on the reattach branch as well.
Owner round 6 confirmed the file IS in Downloads —
the defect was missing in-app history after background
completion, addressed by Phase 9's FluxDownloadHistoryStore.
The evidence journal was NOT built (owner directed
proceeding); it remains the first step if a future
running-clear truly loses bytes. (Previous deferral
sentence superseded by owner direction.)

## 6. Step 16 — Cronet & native optimization (owner text, verbatim)

> Do not integrate Cronet until the OkHttp engine is stable and
> benchmarked. Then implement a compatible Cronet transport.
> Evaluate HTTP/1.1, HTTP/2, HTTP/3, embedded Cronet and Google
> Play services providers. Measure availability, initialization,
> APK size, reliability, native compatibility and actual
> performance. Run the same correctness tests against both
> transports. Verify equivalent handling of ranges, cancellation,
> redirects, timeouts, resource identity, progress, recovery and
> integrity. Do not switch transports during an active response.
> Revalidate resource identity when changing transports between
> requests. Keep OkHttp as a functional fallback. Cronet
> evaluation is mandatory. Permanent inclusion requires measurable
> benefit. Do not introduce Rust, C++, aria2 or libcurl merely
> because native code sounds faster.

Compliance status (evidence: `F6.2-CRONET-EVALUATION.md`,
`F6.4-PROFILING-TRIAGE.md`, transport conformance suite):

- OkHttp stable first ✓ (420 tests, owner-device downloads).
  "Benchmarked" at L3 still owed (F7.1) — integration remains
  correctly blocked until then.
- Isolated Cronet probe done, never integrated: APK
  8.29 MB → 19.16 MB (+10.87 MB native per-ABI), REJECTED.
  Permanent inclusion requires measurable benefit: none
  measurable in JVM lane (native code cannot load) — recorded
  honestly as NOT MEASURED, not as zero.
- Same correctness tests both transports: suite is transport-
  agnostic by design; Cronet runner never executed (no device
  lane then). GAP, revisit only with a device lane (F7.x).
- HTTP/1.1 vs HTTP/2: observed on device (HTTP/1.1 negotiated
  by test server). HTTP/3: not measured (needs Cronet enabled).
- Embedded vs Play Services: embedded measured (above);
  Play Services rejected on posture (generic-Android/no-Play,
  availability) — documented, not measured.
- No transport switch mid-response ✓ (chosen per download;
  durable resume revalidates ETag+size before continuing).
- OkHttp fallback ✓ (sole transport; seam `FluxHttpTransport`).
- Rust/C++/aria2/libcurl: none introduced ✓; native rejected
  quantitatively via Amdahl bounds (F6.4), not by preference.

## 7. Short-form continuation prompt (copy-paste)

```
Continue FLUX Engine (/home/user/Flux-engine, branch
arena/66a6870b-flux-engine). FIRST read
docs/engineering-v6/MASTER-PROMPT.md completely and re-verify
state from the repo (git log, backlog.yaml, build.yml floor,
latest CI run) — do not trust chat memory. Follow its
anti-drift rules: read before editing, grep signatures, one
task at a time, regression test with every fix, checkpoint
report after each task (P19 SS17), never claim evidence you
do not have (CI run id + commit + test count; device claims
only from owner reports). Builds/tests ONLY via GitHub
Actions. Current order of work: (1) BUG-R4 recents-cycling
fix per MASTER-PROMPT SS5 + owner round-5 retest; (2) Phase 9
queue system per PACKAGE-COMPARISON.md; (3) F7.1/F7.2 device
benchmarks when owner provides device; (4) F8.5 RC gate when
F7 + signing identity land. Owner actions only: device
testing, large-transfer approval, signing identity.
```

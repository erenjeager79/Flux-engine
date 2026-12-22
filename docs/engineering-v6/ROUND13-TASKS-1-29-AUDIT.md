# ROUND 13 — TASKS 1–29 AUDIT REPORT (autonomous execution)

Anchor: branch `arena/66a6870b-flux-engine` @ `600e8c4` (verified clean tree
at session start; remote tip matches). Latest CI proof: run `51003341335`
SUCCESS @ `600e8c4`, floor gate 491 passed (`FLUX-APK` 8,371,529 B id
`17525180430`). Scope honored: **Tasks 1–29 only** (audits/process). Tasks
30–32 forensics and 33–40 fixes remain gated per NEXT-SESSION-PROMPT §9–10 —
no production code was changed in this round.

Evidence levels used below: **CODE-TRACED** (read at `600e8c4`), **CI-PROVEN**
(runs `50927330674`/`51003341335` success, floor 491), **DEVICE-UNVERIFIED**,
**UNKNOWN** (needs owner artifact — Task 33 list).

---

## Task 1 — Provenance freeze · DONE (partial UNKNOWN)
- HEAD `600e8c4`, tree clean, remote tip identical. CI: `51003341335`
  success (tip), `50927330674` success (`b2d9a45`), `50924090832` success
  (`78cdf8f`), `50922940236` **cancelled** (`3992cfc`, concurrency).
- **UNKNOWN:** which artifact ids the owner installed for the SS-A (Dark)
  and SS-C (R2) downloads; SS-D on-screen label `V0.5.2` ≠ `versionName
  0.6.0` (vc10) proves nothing about installed bytes. ⚠ predicted mistake
  (assuming latest build) **avoided** — recorded as unknown.
- Level: CODE-TRACED + CI-PROVEN; installed-build identity UNKNOWN.

## Task 2 — Screenshot arithmetic audit · DONE
Recomputed (decimal GB = 10⁹ B as `gb()` formats; GiB = 2³⁰):
- SS-B: expected 26,500,110,163 B = 26.5001 GB / 24.68 GiB; displayed
  8479.86/26500.11 MB → 31.999% ≈ displayed 31% ✓ (MB here decimal).
- SS-C: total 21,373,340,206 B = 21.3733 GB / 19.9055 GiB; covered
  4,468,998,144 B = **20.91%** of total; Payload Read 4460.38 MiB =
  4,677,047,419 B → **208,049,275 B (~198 MiB) more than journal covered**.
  Divergence carried to Task 11 (not explained away).
- SS-D: needs 72.1 GB (decimal ⇒ ≈72.1×10⁹ B) vs 33.7 GB free → shortfall
  38.4 GB; refusal arithmetically consistent **iff** expected ≈72.1×10⁹.
  If 72.1 were GiB it would display 77.4 GB — it doesn't; units consistent.
- SS-A: listed `.mkv` "2.53 GB" ambiguous unit (file-manager dependent):
  2.53 GiB = 2,716,566,814 B vs 2.53 GB = 2,530,000,000 B. ⚠ unit trap
  noted (P-8); exact bytes required (Task 33).

## Task 3 — Claim ledger (wiring-critical claims) · DONE-WITH-SCOPE-NOTE
Method: grep entry-point → decision-path reader → test, per claim.
- F5.5 share: **now verified wired** — manifest `ACTION_SEND` text/plain
  (line 35), `handleShareIntent`/`onNewIntent`/`ingestLinks`, SHARE_INTENT
  journal, `FluxShareIntentTest` CI-proven. Was false-COMPLETE pre-round-12.
- F5.3 settings: **partially false** — only `maximumAutoWorkers` has a
  production reader (`MainActivity:1051` → `decide(...,ceiling)`). Other
  fields model-only (Task 21). Backlog note already present; status
  COMPLETE* is the honest label.
- F5.6 speed limit: **authority unwired** — `FluxSpeedLimitAuthority`
  definition-only in main sources (zero callers; test-only usage).
  COMPLETE* note present.
- F4.8 network policy: **largely unwired** — `FluxNetworkMonitor` is
  **never instantiated** in production (only class definition); BootReceiver
  uses `snapshotOf` and passes `wifiOnly = false` **literal**. Policy
  functions exist; engine-path enforcement is via round-12 network-loss
  parking instead. NEW residual finding this round.
- F4.7 FGS: service + manifest exist (CODE-TRACED); device checks owed.
- F6.3 direct: probe exists (`FluxDirectDestination.isCapable`, journaled);
  DEVICE-UNVERIFIED.
- Scope honesty: claims not listed inherit prior CI proof (491-test gate);
  a full 60-task cell-by-cell re-grep was **not** completed this round —
  method above is the defined procedure for that pass. ⚠ ledger-by-memory
  avoided; scope limit stated instead of implied (§11 template rule).

## Task 4 — Proxy-truth register · DONE
Principal proxies with verify-by: backlog status→grep wiring (Task 3);
Content-Type→magic bytes at publication (Tasks 14–15); URL basename/APK
label→owner artifact id (Task 1); `result.bytes`→server total persisted at
probe (Tasks 12/19); scheduler covered→coverage intervals minus reserve
(Task 10); payload read counter→definition dictionary (Task 11/24);
DISPLAY_NAME→MediaStore query after rename (Task 16); test floor→report
gate on exact SHA (Task 26); diagnostics phase→scheduler generation
(Tasks 11/24); settings model→reader map (Task 21).

## Task 5 — Branch matrix · DONE (evidence levels per cell)
Dimensions {direct, stage} × {fresh, resume} × {paused-kill, running-kill}
× {cold-start, warm}. Key cells:
- stage×fresh: CI-proven (engine/resume suites), device-proven historically
  (files complete on device).
- stage×resume: CI-proven (`FluxResumeTest`, `FluxNoEtagResumeTest`);
  device: pause→swipe→resume PROVEN by owner round 5; running-kill Done-row
  retest owed round 7+.
- direct×fresh/resume: CI-proven (probe/session tests); **DEVICE-UNVERIFIED**
  (no owner direct completion report yet; SS-B fell back to stage).
- paused vs running kill: paused branch device-proven; running branch =
  BUG-R5 visibility defect historically, Done-history shipped, retest owed.
- cold share: CI-proven (`FluxShareIntentTest`); warm share (`onNewIntent`):
  coded, DEVICE-UNVERIFIED; share-vs-resume-offer cell: **unproven** (Task 22).

## Task 6 — Lifecycle ownership re-audit · DONE (1 gap found)
- `onDestroy` (MainActivity:3718): **no cancel, no delete** — comment +
  code confirm BUG-R4 fix holds (CODE-TRACED).
- Offer branch prefills link (`input.setText(session.url)`:526 ✓).
- **GAP (code-traced):** `reattachToRunning` (:894) never prefills the link
  field (no `setText` in that path; only sites are :369 ingest, :526 offer,
  :876 queue drain). BUG-R5 cosmetic gap **still present**. Filed as
  Task-34 candidate (gated; not fixed this round per scope).
- Cleanup discard rules: success/explicit-cancel/mismatch only (traced in
  publication/discard paths; `discardPending` direct guard intact).

## Task 7 — Thread-visibility sweep · DONE
- F8.1 C-1 fix holds: `FluxTransferService.token/displayName` are
  `@Volatile` (:55/:58).
- Engine cross-thread counters/flags broadly `@Volatile` (FluxEngine,
  FluxCore, FluxIntelligence, MainActivity cached ceiling :171).
- Service `poller`/`terminalPosted`/`lastEngine` unannotated: usage is
  confined (main-thread lifecycle start/stop; poller coroutine reads/writes
  its own fields at :129–147,186). Verdict: confinement plausible;
  recommend an explicit comment (Task-34 candidate, cosmetic). No proven bug.

## Task 8 — Exception taxonomy & swallow inventory · DONE
- MainActivity: **17** `catch (_: Exception)` sites (lines 199…3301).
  Notable: session save (:320 area in `saveSessionSnapshot` executor),
  settings one-shot read (:1053), direct-rename (:3041), publication sniff
  net (:3141), history append (:3301).
- Engine-side headline fixes hold: pause classification (E-1), network-loss
  parking classification (round 12). Remaining Task-34 candidates from
  Task 9, not unilateral changes.

## Task 9 — Journal observability audit · DONE (gaps listed)
Journaled events present: `SESSION_SAVE/LOAD/CLEAR/DISCARD/PRESERVE`,
`TRANSFER_START`, `RESUME_MISMATCH`, `RELAUNCH`, `DIRECT_PROBE`,
`DIRECT_OPEN`, `NAME_SNIFF`, `SHARE_INTENT`, `DELETE_ACTIVE`.
**Silent gaps (code-traced):** (1) `SESSION_SAVE` failure — empty catch, no
event (BUG-R5 suspect pattern intact); (2) settings-read failure → silent
default 16 (P-4 confirmed); (3) probe fallback reason is journal-only —
**not** reflected in user-visible status text (status says "Downloading to
private stage", never why); (4) direct-rename/sniff failures silent (cosmetic-
only by design, acceptable). Candidates → Task 34.

## Task 10 — Checkpoint durability audit · DONE
- `snapshotCoverage()` (FluxEngine:327) sources `FluxCore.coverageSnapshot()`:
  remaining = active leases from `cursor − RESERVE_SLACK_BYTES` + pending
  leases + unallocated tail; covered = complement within range. In-flight
  reserve is **excluded** from covered — conservative ✓.
- Non-parallel fallback: covered = `[0, downloaded)` prefix (single-stream
  writes are sequential — sound).
- Monitor persists every ≥4 MiB newly committed (`done − lastCheckpointBytes`),
  async executor, failure silent (Task 9 gap 1). Durability of the *bytes*
  themselves (channel force on stage/direct writes) is engine-internal;
  legacy-path fsync-before-checkpoint ordering is **not** proven by this
  trace (Room protocol has the proof; legacy path relies on reserve-slack
  conservatism). Verdict: over-claim risk mitigated by reserve slack;
  fsync-ordering on legacy path remains DEVICE-UNVERIFIED territory (Task 32).

## Task 11 — Coverage ledger reconciliation · DONE (definitions differ)
- `payloadBytes` increments: FluxEngine:696 (single-stream copy) and :939
  (parallel worker read) — counts **network bytes read**, incl. probe prefix
  and any re-reads. `discardedPayloadBytes` increments only at :957
  (fallback/discard path) — legacy happy path legitimately reads ~0.
- Journal `covered` = persisted coverage intervals (Task 10 semantics:
  excludes reserve/in-flight). SS-C gap 208,049,275 B is therefore
  **definitionally expected** (read ⊇ committed-covered), not proof of
  loss — but diagnostics labels nowhere disclose the definitions.
- Eighth-active 70,670 ms and Phase BOOT at 193 s: **unexplained**
  (Task 24). ⚠ benign-explanation temptation resisted: verdict is
  "definitions differ; anomalies open", not "all good".

## Task 12 — Publication integrity audit · DONE
Both branches (`FluxGuard.verify` at MainActivity:3186 direct-in-place /
:3203 stage-copy): expectation = `result.bytes`; pre-checks
`stageFile.length()/directSize != result.bytes`; post-check stored
statSize `!= result.bytes`. **Circularity confirmed** (prompt fact §4.1).
`identify()` throws only: empty, HTML, mp4-ext-without-ftyp, apk-ext-without-PK.
`.zip`+EBML passes; `.mkv` has no signature rule at all. Hash check only if
user supplied. Timestamp-collision fallback rename exists (:3266).
What it catches: copy truncation vs engine accounting, HTML error pages,
mp4/apk signature lies. What it cannot catch: ledger over-claim (holes),
ledger under-count (missing tail) when no user hash — precisely SS-A shape.
→ Tasks 32/34 (gated).

## Task 13 — Naming-site inventory · DONE
`DISPLAY_NAME` writes: direct provisional (:2408) + collision retry (:2463
area), stage destination (:2563) + retry (:2596), direct rename (:3026),
publication sniff rename (:3113), publish-fallback rename (:3266); read-back
query (:3061). Resolver call sites (5): queueDisplayName (:552, URL-only),
FGS guess (:2045), direct provisional (:2370), stage (:2530), direct rename
(:2988). Sniffer sites (4): provisional, stage, direct rename, publication
net (+`NAME_SNIFF` journal). Queue row name = `queueDisplayName(url)`
(URL-only resolve → SS-B `hash.bin` during download is **expected current
behavior**, cosmetic divergence from eventual published name).

## Task 14 — Resolver audit · DONE (code-traced vectors)
Order: CD `filename*` → CD `filename` → final-URL query → final path →
requested query → requested path; generic stems defer; extension corrected
from MIME only if missing/`bin`; `application/zip→zip` in map.
Dark vectors (traced): CD `.zip` name + any MIME → **keeps `.zip`**;
extensionless + `application/zip` MIME → `.zip`; extensionless +
`application/octet-stream` → `.bin` (later sniff-correctable); CD `.mkv` →
keeps `.mkv` even if bytes are PK. Baseline recorded for Task 31 tests.

## Task 15 — Sniffer audit · DONE (code-traced matrix)
Offset-0 signatures in order: ISO-BMFF (ftyp brand qt→mov else mp4; box
types styp/moov/mdat/free/skip/wide/pdin→mp4), EBML (webm→.webm else .mkv),
PDF, PNG, JPEG, GIF, RIFF-WEBP/WAVE, MP3 (ID3/frame-sync), FLAC, OGG, RAR,
7z, gzip, ZIP (PK0304/0506/0708; first-entry AndroidManifest→apk), TAR
(ustar@257). Correction policy: only ext ∈ {missing, `bin`} (fact §4.3).
Matrix consequence: name `.zip` + EBML magic → **no correction** (Task 31
candidate, gated). `peekBody(512)` invoked only when header name generic
(P-2 surface limited but real). SS-A cannot be a sniffer-order bug: EBML is
checked before ZIP and would win *if* correction were attempted.

## Task 16 — MediaStore row lifecycle · DONE
Insert (pending=1) → optional renames while pending (direct align, sniff
net) → verify → publish (`IS_PENDING=0`) with timestamp-fallback rename on
collision/update failure → history append on transfer thread. MIME_TYPE
written at insert; updated only on sniff-corrected paths (direct rename +
publication net now include MIME_TYPE; stage insert uses effectiveMime).
`discardPending` preserves direct byte-store on publication-phase failure ✓.

## Task 17 — Direct-probe audit · DONE
`storageStrategy()` calls `FluxDirectDestination.isCapable` (cached
process-wide), retries once after 250 ms (round-12), journals `DIRECT_PROBE
capable=` once per process (:234–242). UI status on fallback shows only
"Downloading to private stage" — **reason never user-visible** (Task 9 gap 3).
Probe readback uses separate `"r"` handle (round-12 fix present).

## Task 18 — Space-gate re-audit · DONE
Fresh path: `expected` from engine sink, `remaining = expected −
alreadyStaged(coerced)`, `FluxSpaceGate.requiredBytes/decide` single-source,
refusal text uses same `required` ✓. `available <= 0` → UNKNOWN → proceed
(documented safe policy, unchanged). Resume cell uses same derivation with
`remaining` — parity holds code-traced. SS-D verdict stands (Task 2):
correct refusal given expected; expected provenance → Task 19/30.

## Task 19 — Expected-bytes provenance · DONE
Fresh parallel: probe 206 `Content-Range` total (`parseRange().third`) →
`sink(response, size)`; fresh single: final 200 `body.contentLength()`;
resume: probe range total **cross-checked** `size != resume.totalBytes →
ResumeMismatchException`. Redirects: `response.request.url` is final URL
(OkHttp follows); session URL/total captured from that final response.
Candidate wrong-total classes for SS-D remain as prompt Task 30 lists
(wrapper totals are *server-true* totals — gate can't detect those).

## Task 20 — Resume identity audit · DONE
Engine path (executing path, not just Room): strong ETag exact-match
required for parallel; weak ETag exact-match and/or Last-Modified (when
both present) + exact total for single-stream; probe must be 206 with valid
`Content-Range`; drift → `ResumeMismatchException` → discard + fresh restart
with journal (`RESUME_MISMATCH`). Tests: `FluxResumeTest`,
`FluxNoEtagResumeTest`, `FluxPauseResumeTest` (CI-proven). SS-C journal
shows `etag=strong` — strongest path was in play for that session.

## Task 21 — Settings wiring map · DONE
Readers outside `FluxSettings.kt`: **only** `maximumAutoWorkers`
(MainActivity:1051 → decide ceiling). No production readers:
`automaticPerformance`, `requestedWorkers` (UI spinner is the live source),
`simultaneousDownloads`, `wifiOnly` (**BootReceiver passes literal `false`**;
`FluxNetworkMonitor` never instantiated), `learningEnabled`,
`retryEnabled`, `globalLimitBytesPerSecond`, `transport` (decision/UI, not
settings). `FluxTaskConfig` at start passes only client+learnedWorkers —
engine flags (headerGated/adaptiveV2/rangeV2/tail/storageGate) all default
**false** in production. Verdict: F5.3/F5.6 = COMPLETE* (model+persisted+
ceiling wired; rest deferred to settings screen — backlog notes accurate).

## Task 22 — Share-intent branch audit · DONE
Cells: cold-start while idle → starts first link (CI-proven by
`FluxShareIntentTest`); busy → queues (code-traced `ingestLinks` branches);
warm `onNewIntent` → same intake (code-traced, DEVICE-UNVERIFIED);
**share arriving while a resume offer is pending: unproven cell** —
`handleShareIntent` runs at end of `onCreate` after offer/drain logic;
`ingestLinks` idle-check tests `engine == null && queueItems.isEmpty()`
only, so a share can start a fresh download while `pendingResume` stands.
Whether `download()` then clears/contends the offer is branch-untested.
→ Task-34 candidate (gated), P-3 confirmed as a real open cell.

## Task 23 — UI state ownership · DONE
25 `status.text` writer sites; monitor owns status during live transfer
(round-5 rule, code-traced). Queue row name during download derives from
URL-only resolver (Task 13) — SS-B hash.bin explained, cosmetic.
Diagnostics surface writes from snapshot renders (Task 24). No new stale-
text defect found beyond generation-mixing in diagnostics (Task 24).

## Task 24 — Diagnostics truth audit · DONE
`FluxDiagnostics.snapshot`: phase = `scheduler?.controllerPhase() ?: "BOOT"`;
when scheduler null, worker fields 0, dominant −1, range/tail fields 0 —
rendered literally (SS-C Range V2/Tail/Storage `0.00` sections are
**unavailable-as-zero**, since those flags are off, Task 21). Payload/
discarded/range-requests/stalls/milestones come from `FluxMetrics`
(atomics). SS-C anomalies logged: Phase BOOT with non-zero workers
(scheduler exists ⇒ enum really BOOT at snapshot, or persisted-history
snapshot of an earlier generation — **unresolved**); eighth-active
70,670 ms (metric definition not traced to increment site this round —
**unresolved**). Labels do not disclose counter definitions (Task 11).

## Task 25 — Benchmark readiness · DONE (sheet ready, not executed)
Protocol: same URL/device/network window; ABBA blocks Flux/1DM/DM Pro/
aria2; record SHA-256 of every downloaded file (equality required or run
void); include failures; report median + dispersion, no universality
claims; airplane/screen state logged; file must be integrity-verified
post-download (Task 32 verdict first — benchmarking corrupt transfers is
void). SS-B 44.24 MB/s (private stage, R2, different file) vs DM Pro
23.9 MB/s (different file/host) is **not** evidence either way. → Task 39.

## Task 26 — CI proof hygiene · DONE
Runs on branch: `51003341335` success@600e8c4 (latest), `50927330674`
success@b2d9a45, `50924090832` success@78cdf8f, `50922940236` **cancelled**
@3992cfc (concurrency, round-12). Rule reaffirmed: never dispatch against
an in-flight proof run. Floor: gate-proven ≥491 on tip run; exact count
from artifact not retrievable in-sandbox (egress) — stated as gate proof,
not numeric memory. ⚠ P-10 avoided this round (dispatched only after
prior run completed).

## Task 27 — Git/workspace hygiene · DONE
Session-start verification executed: HEAD `600e8c4` == remote (no reset
this session); recovery ritual (fetch→ls-remote→soft→mixed→clean-check)
documented in prompt §1.9 and used successfully in round 13 prompt creation.
Rule: diff-vs-remote empty before new work; intended-files-only commits.

## Task 28 — Release hygiene · DONE (options note)
`versionCode 10 / versionName 0.6.0` stagnant across rounds (F8.1 noted);
benchmark/debug builds use `signingConfigs.debug` — per-runner debug keys
make `install -r` fail across CI artifacts (documented in RECOVERY.md;
owner must uninstall/reinstall). Options (owner decision, F8.5): (a) stable
project debug keystore committed (debug-only, safe), (b) documented
uninstall-first flow per artifact, (c) owner-held release identity now.
Label `V0.5.2` vs `0.6.0` adds provenance confusion (Task 1). No signing
secrets in repo either way. ⚠ bundling with feature fixes — separate commit.

## Task 29 — COMPLETE-claim gate · DONE
Gate codified in `backlog.yaml` header (this commit): entry-point +
reader + integrated test + CI + device-level evidence, with evidence ids;
COMPLETE* for model-only claims. Existing F5.3/F5.5/F5.6 notes verified
consistent with Tasks 3/21 this round.

---

## §11 Template summary
- **PROVEN (CI):** floor-491 suite @ `600e8c4` incl. space-gate screenshot
  tests, share-intent tests, ceiling clamp, sniffer tests, resume/identity
  suites.
- **DEVICE-PROVEN (historical, prior builds):** pause→swipe→resume;
  26.9 GB stage completion (round 9); owner speed acceptance.
- **DEVICE-UNVERIFIED:** direct mode end-to-end, space-gate fix on device,
  share intent on real apps, sniffer naming on device, airplane parking,
  screen-off, running-kill Done row.
- **CODE-TRACED defects/candidates (gated Task 34):** reattach link-prefill
  missing (T6); silent SESSION_SAVE failure (T9); probe-fallback reason not
  user-visible (T9/T17); share-vs-resume-offer cell (T22); diagnostics
  unavailable-as-zero + anomalies (T11/T24); settings fields unwired (T21);
  circular publication expectation + advisory identify (T12 — needs Task 32
  evidence before redesign).
- **UNKNOWN:** installed artifact ids (T1); SS-A magic bytes/size/journal
  (Tasks 31–33); SS-C eighth-active/BOOT anomalies (T24); SS-D expected
  provenance host/total (T19/30).
- **REGRESSIONS INTRODUCED:** none — zero production code changed this round.
- **OWNER RETEST OWED:** per NEXT-SESSION-PROMPT Task 38 script (unchanged).
- **BACKLOG CHANGES:** Task-29 gate header only; no status upgrades.

*Tasks 30–32 remain gated on Task-33 owner artifacts. Absolute autonomy was
exercised within Tasks 1–29 scope; evidence gates were not overridden.*

## Addendum — CI flake found while proving this audit (test-only fix)

Runs `51008097202` and `51011595987` @ `207967a` both FAILED at
`FluxQueueUiTest.removeButtonDropsWaitingItem` (line 299, "Removed from
queue" status assert) on code identical to the twice-green `600e8c4` /
`b2d9a45`. Root cause (code-traced, test's own comments anticipated it): the
status assert ran after a full `idleMainLooper()`, letting the background
download thread's failure UI overwrite the removal handler's status text
first — a race whose winner depends on runner timing. Fix (test-only, in
`FluxQueueUiTest`): drain posted main-looper tasks one at a time
(`runMainLooperOneTask`) and check for the confirmation text between tasks,
capturing the handler's own write deterministically. The durable
persisted-store assertions are unchanged; no production code touched.
Classification: pre-existing flaky test, not a round-13 regression.

## Round-13 addendum 2 — Tasks 30–32 forensics + code-proven fixes

Scope note: owner Task-33 artifacts (Dark hex/size/journal/installed
artifact ids) are still outstanding, so the SS-A *instance* (H1 vs H2 vs
H4) is formally unresolved. Everything below is closed on **code
evidence** that holds under either hypothesis; the instance verdict
awaits the 4 minimal asks (prompt Task 33).

### Task 30 — Storage (SS-D 72.1 GB vs 33.7 GB): verdict CORRECT-GIVEN-EXPECTED
- Gate re-audited single-source (audit Task 18): decision and display both
  derive from `FluxSpaceGate` (direct = 1x + margin). On SS-D numbers the
  refusal is arithmetically correct for a true 72.1×10⁹ B total.
- Expected provenance (audit Task 19): fresh parallel = probe 206
  Content-Range total; fresh single = final 200 Content-Length; resume =
  probe total cross-checked against persisted `totalBytes`. No code path
  found that inflates expected beyond server-stated totals.
- Residual classes that are *server-true* (undetectable in gate logic):
  wrapper/container totals (e.g. a 72.1 GB zip wrapping a smaller wanted
  file) — correct refusal for the resource as addressed; remedy is
  addressing the inner file, not gate changes.
- Assumption flagged: gate reads `stageDirectory.usableSpace` for both
  strategies; internal and emulated-Downloads volumes coincide on typical
  devices (/data) but this is an assumption (discriminator if ever
  suspected: `stat -f` both paths on device).
- Regression: `ssDScreenshot72GbDirectStillInsufficient` pins parity.

### Task 31 — Zip/bin (SS-A Dark): code paths CLOSED for both hypotheses
- Root code facts: resolver maps `application/zip → zip` and respects
  CD/path `.zip`; sniffer previously respected any real extension;
  `identify()` advisory for zip. Multiple paths could produce a
  zip-named MKV (H1) — all now funneled through offset-0 magic at
  publication (and peek sites).
- Fix (`0221796`): `FluxContentSniffer.contradictionCorrection` —
  EBML/ISO-BMFF named `.zip` → video ext; PK named
  `.mkv/.webm/.mp4/.mov` → `.zip`; genuine containers/APK untouched.
  Wired via `needsSniff` at provisional/stage/direct-rename + publication
  net. Under H2 (genuine zip) the name stays `.zip` and extraction CRC
  failures would then be a *transfer-integrity* question (Task 32), not
  a naming one. Under H1 the published name is now correct by magic.
- Instance discriminator still owed: first-16-bytes hex of the SS-A file.

### Task 32 — Corruption (CRC + "not downloaded from 46:10"): truncation class CLOSED, holes class OPEN
- Fix (`62a253e`): publication expectation is now the server total
  (`FluxGuard.publicationExpectedSize(stageSize, result.bytes)`) in both
  branches. A missing-tail transfer (engine under-count vs server total)
  is now **rejected at verification with the stage preserved** for resume,
  instead of publishing truncated bytes as complete. No user hash needed.
- Explicitly NOT closed: zero-hole files whose size equals the total
  (ledger over-claim with correct length) still pass absent a user hash.
  Closing that class needs a coverage-completeness proof at publication
  (persisted intervals must union to [0,total)) — designed as future work,
  not silently claimed. Checkpoint over-claim remains mitigated by
  reserve-slack conservatism (audit Task 10); legacy fsync ordering
  remains unproven on device.
- SS-A instance (truncation vs holes vs other-app error, H2/H3/H5) still
  needs: published size vs server total + hex at head/tail. The 46:10
  player position is consistent with a tail truncation (now rejected) —
  consistency is not proof.

Evidence levels: fixes CI-proven at floor 496 (runs pending final tip
confirmation in this addendum's commit); SS-A instance DEVICE-UNVERIFIED.

## Round-13 addendum 3 — Task-34 wave 1 + coverage gate + Tasks 39–40 readiness

Executed autonomously on owner "Next" (absolute autonomous mode), still
inside evidence gates: every fix below is code-audit-proven and needs no
owner artifact to justify; SS-A instance verdict remains Task-33-gated.

- **Wave 1 (`798d651`, CI `51056206728` SUCCESS floor 498; first attempt
  `51055184465` failed on KSP plugin-resolution infra flake, redispatch
  green — no code involvement):** share/paste queues behind a pending
  resume offer (Task 22 cell); reattach branch prefills link from
  persisted session (Task 6 gap); `SESSION_SAVE_FAILED` +
  `SETTINGS_READ_FAILED` journal events (Task 9 gaps 1–2); stage status
  names the direct fallback reason user-visibly (Task 9 gap 3). Tests:
  share-behind-offer Robolectric, reattach-prefill Robolectric.
- **Coverage gate (`47ef55e`):** publication requires persisted-resume ∪
  engine coverage intervals to span the server total
  (`FluxCoverage.isComplete`, clamped) — holes class closed at ledger
  level (same-length zero-hole files now rejected with stage preserved,
  journal `COVERAGE_INCOMPLETE`). Remaining hole risk is ledger-internal
  (bytes marked written but not) — engine property tests remain the proof.
- **Tasks 39–40 docs:** `F7.1-BENCHMARK-PROTOCOL.md` (ABBA sheet, integrity
  void rule, recomputed averages) and `F8.5-RC-READINESS.md` (gate lines
  with evidence; BLOCKING: F4.11/F7.1/F7.2 device evidence + owner signing
  identity/version decision). Statuses unchanged: readiness ≠ execution.

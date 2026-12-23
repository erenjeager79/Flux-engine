# FLUX — NEXT-SESSION MASTER PROMPT (Round 13)

> **Purpose.** This prompt is written so a fresh agent session can continue
> FLUX without repeating any known mistake. It contains: the verified current
> state, the new device evidence (storage / zip-named file / corruption),
> the complete register of past agent problems and mistakes, a prediction
> register for future mistakes, and a numbered task list (**Tasks 1–29**
> process/forensic audits, **Tasks 30–32** the three above-issues from the
> latest screenshots, **Tasks 33–40** gated implementation and closure).
>
> **How to use:** execute tasks in order. Do not skip ahead to code changes.
> Tasks 33+ are **gated** on forensic evidence from Tasks 1–32.

---

## 1. Mission and non-negotiables

**Mission:** close the remaining FLUX package work honestly — forensic
clarity on storage refusal, zip/bin misnaming, and corrupted publication;
evidence-backed fixes; CI proof; owner device retest; then F4.11/F7.1/F7.2
device evidence toward the F8.5 RC gate.

**Non-negotiables (violating any of these is how every past mistake happened):**

1. **Evidence ladder.** L1 = unit/simulator, L2 = MockWebServer integration,
   L3 = owner's physical device. Never state an L3 conclusion from L1/L2
   evidence. The words "fixed" / "works" / "solved" are banned unless the
   level is attached ("CI-proven", "device-unverified").
2. **No COMPLETE without end-to-end wiring proof.** A feature is complete only
   when: (a) a real entry point exists (manifest/UI/caller), (b) the decision
   path actually reads it, (c) tests cover the integrated path, (d) CI green,
   (e) device evidence if the task requires L3. A model class + unit test is
   NOT a feature.
3. **Screenshot arithmetic before code defense.** Recompute every number in
   every owner screenshot (bytes↔GB/GiB, %, rates) *before* forming a theory.
   If the screenshot and the code disagree, the screenshot wins until proven
   otherwise. (Precedent: 03:59 space refusal — owner right, agent wrong.)
4. **Distrust every proxy.** Known proxy traps in this codebase: backlog
   status, Content-Type header, URL basename, `result.bytes` (engine's own
   accounting), scheduler "covered" bytes, displayed test-count floor,
   diagnostics fields, `MediaStore.DISPLAY_NAME` before publication rename.
   Prefer the measured thing (magic bytes, actual file length, journal,
   coverage intervals) at the last possible point.
5. **Single-source derivations.** Any number shown to the user and any number
   used in a decision must come from one function. (Precedent: space gate
   display vs decision divergence — fixed via `FluxSpaceGate`, do not regress.)
6. **One branch's success proves nothing about sibling branches.** Direct vs
   stage, fresh vs resume, paused vs running, cold-start vs warm intent —
   each cell needs its own evidence (see Task 5 matrix).
7. **No speculative tuning.** No scheduler/policy/pool changes without paired
   same-URL evidence. (Precedent: `+2` growth step broke 10 spec tests,
   reverted in `588da37`.)
8. **CI proof hygiene.** The workflow has `cancel-in-progress` concurrency:
   dispatching a new run **cancels** any in-flight run on the branch. Never
   dispatch while a proof run is in flight. Recompute the test floor from
   the actual report, never from memory.
9. **Git/workspace hygiene.** Sandbox restores have reset HEAD to the base
   commit and resurfaced stale files before (recovered at `b2d9a45` in
   round 13 by fetch → `ls-remote` → soft reset → mixed reset → clean-tree
   verification). Verify `git log --oneline -3` + `git status` at every
   session start and before every commit. Commit only intended files.
10. **Owner evidence is L3 and irreplaceable.** You cannot device-test.
    Never fabricate device results, never mark L3 tasks complete, and ask
    the owner only for *minimal discriminating artifacts* (exact list in
    Tasks 31–33), not open-ended debugging labor.

## 2. Verified current state (as of this prompt, commit `b2d9a45`)

- Branch: `arena/66a6870b-flux-engine`. Tip `b2d9a45` (docs) on top of
  `78cdf8f` (content sniffer), `b42c54e` (share intake + settings ceiling),
  `3992cfc` (strategy-aware space gate).
- **CI-proven:** run `50927330674` SUCCESS @ `b2d9a45`, test floor **491**.
  Artifacts: `FLUX-APK` 8,371,417 B (id `17494215119`),
  `FLUX-Benchmark-APK` 6,870,928 B, `FLUX-Source` 294,547 B,
  `FLUX-Engineering-Report` 10,049 B. (The `3992cfc`-only run `50922940236`
  was **cancelled** by workflow concurrency — cumulative tip proof covers it.)
- Packages status (`backlog.yaml`, P19 §03): everything COMPLETE except
  **F4.11** (device evidence), **F7.1** (paired benchmark), **F7.2**
  (endurance), **F8.5** (RC gate; also needs owner-held signing identity).
- Code-proven but **device-unverified**: strategy-aware space gate,
  `ACTION_SEND` share intake, settings ceiling clamp, content-sniffer
  naming, bounded (180 s) network-loss parking, direct pending destination.
- Owner verdict standing: *"download speed is good for now"* — no speed
  rework without F7.1 paired data.

## 3. New device evidence (2026-12-22 screenshots — read numbers exactly)

### SS-A 05:07 — zip-named Dark file + corruption (file manager + archive app + player toast)
- Listing shows `Dark S01E01 2160p WEBRip SDR 10bit HEVC [Hindi (Studio-Dub
  DDP5.1) + English DDP5.1 + German DDP5.1 Atmos] x265 (Joy-4kHDHub.com).mkv`
  — **2.53 GB**, video icon, in `/storage/emulated/0/Download/...`
- Archive app dialog for the **same stem with `.zip`** extension:
  1. "Action not supported by the specified archive format!"
  2. "Unconfirmed start of archive"
  3. "Corrupt archive (CRC error)"
- Player toast: **"This part of the file is not downloaded yet (from 46:10)…"**
- Owner summary: *"the file is zip, and this time it's corrupted."*
- **Unknown & decisive:** which artifact was actually downloaded by FLUX
  (a `.zip` container? an MKV misnamed `.zip`?), which build was installed
  (pre/post sniffer — see §4), exact published size vs server total, first
  bytes of the published file (EBML `1A45DFA3` vs ZIP `504B0304`).

### SS-B 04:38 — older R2 download to private stage (already analyzed round 12)
- `7af3335b0303865dd0f7a82c5d61b966.bin` at 31%, 44.24 MB/s, expected
  26,500,110,163 B, host `89849b04be0098bb9cdf4caa3b1d92ee.r2.cloudflarestorage.com`.
- Value now: queue row displays the raw hash `.bin` name during download —
  display-name propagation to queue UI is part of the naming problem.

### SS-C 05:50 — diagnostics during/after R2 download (total 21,373,340,206 B)
- Journal: `SESSION_SAVE source=monitor ... total=21373340206
  covered=4468998144 etag=strong modified=yes` (twice visible).
- Computed: total = 21.37 GB decimal / 19.91 GiB; covered = 4,468,998,144 B
  = 20.9% of total.
- Diagnostics: Phase **BOOT** (?!), elapsed 193,855 ms, probe 872 ms, first
  productive 1,750 ms, **eighth active 70,670 ms**, Payload Read
  **4460.38 MiB** (= 4,677,047,419 B — ~208 MB **more** than journal covered),
  Discarded 0.00 MiB, Range requests 567, Stalls 0, "No completed downloads yet".
- Open questions: why Read ≠ covered; why Phase BOOT at 193 s; why 8th worker
  took 70 s; is Discarded metric wired on the legacy path at all?

### SS-D 12:54 — storage refusal, different/larger file
- URL field: `fe81b68207ffc03f7fde8712de77cf3fd48b9b637…`
- Message: **"needs about 72.1 GB (direct to Downloads/Flux), only 33.7 GB
  free"** — arithmetically consistent *if* expected ≈ 72.1×10⁹ B and direct
  strategy. `gb()` formats decimal GB (`bytes/1e9`, `%.1f`).
- On-screen label reads `STABILITY CORE • V0.5.2` — installed-build identity
  is therefore **not proven** by the label; provenance must be established
  (Task 1), because SS-A may predate the sniffer entirely.

## 4. Confirmed code facts (verified at `b2d9a45` — cite, don't re-derive)

1. **Publication verify is circular.** Both branches call
   `FluxGuard.verify(input, actualName, result.bytes, expectedHash, …)` and
   pre-check `stageFile.length() != result.bytes` / `stored != result.bytes`.
   The expectation is the **engine's own byte accounting**, not the server
   total. If the engine's ledger over-claims coverage (holes) or under-counts
   (missing tail), a truncated/holey file can pass every size check when the
   user supplied no SHA-256. `verify()` itself compares input length to
   `expectedSize` and hashes only if `expectedHash` non-empty.
2. **`FluxGuard.identify()` is advisory almost everywhere.** It throws only
   for: empty file, HTML-as-file, mp4-family extension without `ftyp`, apk
   extension without PK signature. There is **no throw** for `.zip` name with
   EBML content, nor any rule for `.mkv` extension. A zip-named MKV passes
   verification today (returns "WebM / Matroska family" string, unused as a gate).
3. **Sniffer respects "real" extensions — including a wrong `.zip`.**
   `FluxContentSniffer.correctedName` returns null unless ext is missing or
   `bin`. A name resolved as `.zip` (from Content-Disposition, URL, or the
   resolver's `application/zip → zip` MIME map) is never sniff-corrected,
   even if the magic bytes are EBML. Peek/publication correction in
   `MainActivity` triggers only for ext ∈ {null, `bin`}.
4. **Resolver MIME map includes `application/zip → zip`** and
   `application/octet-stream → bin`; correction from MIME happens only for
   missing/`bin` extensions.
5. **Checkpoint saves are async and silent.** `saveSessionSnapshot` runs on
   `sessionExecutor`, catches all `Exception` with an empty catch (no
   journal on failure), journals `SESSION_SAVE` only on success. Coverage
   source: monitor every ≥4 MiB, `task.snapshotCoverage()`. (This is BUG-R5
   suspect link #1, still present as a pattern.)
6. **Space gate is now single-source** (`FluxSpaceGate.requiredBytes/decide`
   from one strategy-aware derivation; refusal text uses the same
   `required`). SS-D's refusal is consistent with a correct gate *given*
   expected ≈72.1 GB — the open question is expected-bytes provenance
   (Task 19/30), not the arithmetic.
7. **Known unproven branches:** share-intent vs pending-resume-offer
   interaction; direct-probe transient fallback visibility (journal now
   exists — `DIRECT_PROBE` once per process + 250 ms retry — UI status text
   does not explain fallback); `peekBody(512)` on trickling responses.

## 5. Hypotheses for SS-A (zip/corrupt) — ranked, NONE proven

| # | Hypothesis | Discriminator |
|---|-----------|---------------|
| H1 | FLUX published MKV bytes under a `.zip` name (resolver MIME `application/zip`, or CD filename `.zip`, sniffer respects real ext per fact 3) | First-16-bytes of published file = `1A45DFA3…` (EBML) while name ends `.zip`; MediaStore MIME = `application/zip` |
| H2 | Server truly served a `.zip` container that was truncated/holey in transfer; extracted `.mkv` (2.53 GB listing) is partial — hence player "not downloaded from 46:10" and CRC failures | First bytes = `504B0304`; published size < server Content-Length; zip entry CRC/size mismatch at tail |
| H3 | Download completed "successfully" per circular verify (fact 1) with missing tail or zero holes; ledger over-claimed on a resume/checkpoint cycle | Published size == `result.bytes` but < session `totalBytes`; journal `SESSION_SAVE covered` jumps; SHA in Done row ≠ recomputed |
| H4 | Older build (pre-sniffer / pre-space-fix) was installed for this download — SS-D label `V0.5.2` proves nothing either way | Owner confirms which artifact id was installed; journal contains/absence of `NAME_SNIFF`, `DIRECT_PROBE` |
| H5 | Extraction/playback error is in the *other* apps (archive app given the MKV file), FLUX file itself intact | Owner opens published file in a hex-capable tool / Files details; FLUX Done-row SHA recomputes equal |

**Rule:** no fix is chosen until H1–H5 are discriminated by artifacts in
Task 33. Fixing the wrong hypothesis is the exact round-9 `.bin` mistake.

## 6. Register of past agent problems & mistakes (do not repeat — mapped to tasks)

*Proxy-truth substitutions:* backlog COMPLETE taken as existence (F5.5 share,
F5.3 ceiling) → Tasks 3, 21, 22, 29. Unit-tested model taken as feature
(F5.6 limiter unwired; Room protocol vs legacy UI dual path) → Tasks 3, 21.
CI-green taken as device-works (screen-off/reboot owed) → Tasks 5, 29.
Content-Type taken as truth (`.bin`, now `.zip`) → Tasks 14, 15, 31.
Test-count floor taken as quality (484/485 slip) → Task 26.
Scheduler/`result.bytes` accounting taken as ground truth → Tasks 11, 12, 32.

*Branch blindness:* paused-resume fixed, running-resume broken (BUG-R5);
reattach branch unprefilled vs offer branch; direct/stage divergence in gate
and naming → Task 5.

*Lifecycle/ownership:* BUG-R4 `onDestroy` cancel+delete; F8.1 C-1 FGS
visibility; G-1 boot DB outside guard; session-clear-before-validation
destroying offers; stale status text → Tasks 6, 7, 23.

*Exception/silence:* E-1 pause caught only `IOException`; airplane
plain-`IOException` non-retryable; swallow-all checkpoint saves; silent
probe fallback → Tasks 8, 9, 17.

*Hypothesis without instrument:* BUG-R5 ranked guesses before journal
existed; CI "hang" bisect (~17 commits) never measuring cold-compile time;
`+2` growth speculation → Tasks 2, 9, 25 + non-negotiable 7.

*Caveat decay under compaction:* "180 s bounded park" → "auto-resume";
"CI-proven" → "fixed" → non-negotiables 1–2, Task 29.

*F8.1 late-found defects (first-pass code is unreliable):* C-1 visibility,
E-1 exception width, G-1 guard placement, I-1 clipboard overriding typed
input → Tasks 7, 8, 22. F3.2 en-route defects (coverage check, `stopGroup`
prefix cancel, fallback viability, cancel normalization) → Task 5 cells.

*Proof/asset:* own CI proof cancelled by concurrency dispatch; stale-file
workspace restore overwriting commits; queued-run cancel/redispatch reflex;
docs commit requiring re-proof → Tasks 26, 27.

*Hygiene:* `versionCode 10 / 0.6.0` stagnation across rounds; per-runner
debug-signing `install -r` friction → Task 28.

*Dead machinery:* Cronet probe +10,867,925 B unmeasurable in JVM lane
(reverted); flag-off inert engines confused with active features → Task 3.

## 7. Predicted future/present mistakes register (new risks from round-12 fixes)

- **P-1 Overcorrection on zip:** renaming every `.zip` by sniffed EBML could
  break genuine zip containers if magic parsing is sloppy (PK bytes can occur
  inside MKV at offsets — only offset-0 signatures count). Guard: Task 31
  discriminator tests incl. genuine-zip-preserved cases.
- **P-2 `peekBody(512)` blocking** on trickle/drip responses delays engine
  start; only invoked for generic names, but server-dependent. Guard: Task 15.
- **P-3 Cold-share vs resume-offer collision:** `handleShareIntent` at end of
  `onCreate` may start a download while a resume offer is pending (untested
  branch). Guard: Task 22.
- **P-4 Silent settings default:** DataStore read failure pins ceiling=16
  forever with no journal. Guard: Tasks 9, 21.
- **P-5 Verify-vs-total change breaking resume semantics:** switching
  publication expectation from `result.bytes` to server total must still
  pass legitimate resumed files (whole-file input — total is correct), but
  any path where input is partial (streaming publish?) would false-fail.
  Guard: Task 12 audits both branches before any change.
- **P-6 Hole-scan cost:** detecting zero-holes in a 26 GB publication pass
  adds a full extra read; legitimate sparse files would false-positive.
  Guard: prefer coverage-interval completeness proof (Task 32) over scans.
- **P-7 Hash-required UX:** rejecting publication when no user hash exists
  would break every normal download. Integrity floor must not depend on
  optional user input. Guard: Task 32 design constraint.
- **P-8 Decimal/binary GB confusion in new tests:** `gb()` is decimal (1e9);
  test vectors must state units explicitly (72.1 GB ≈ 72.1×10⁹ B). Guard: Task 2.
- **P-9 Owner-artifact burden creep:** asking for hexdumps/journals can bloat
  into unpaid QA labor. Guard: Task 33 asks are minimal, exact, and each maps
  to one hypothesis discriminator.
- **P-10 Proof cancellation repeat:** dispatching CI for the docs commit
  while a run is in flight. Guard: Task 26 single-dispatch rule.

---

## 8. TASK LIST — Tasks 1–29 (process & forensic audits, in order)

Each task: **Objective / Do / Done-when / ⚠ predicted mistake → guard.**

**Task 1 — Provenance freeze.** Objective: know exactly what code ran on the
device for SS-A/SS-C/SS-D. Do: `git log -3`, `git status`; record artifact
ids; ask owner which FLUX-APK artifact id(s) were installed for the Dark and
R2 downloads (Actions page history); note `V0.5.2` label is not proof.
Done-when: provenance table written in device report. ⚠ Assuming latest
build → guard: treat build identity as unknown until owner confirms.

**Task 2 — Screenshot arithmetic audit.** Objective: recompute every number
in SS-A…SS-D and round-12 screenshots (bytes↔GB decimal/GiB, %, MiB→B).
Do: table with formulas; flag Read-vs-covered divergence (SS-C). Done-when:
arithmetic table committed in report; every divergence listed as an open
question, not explained away. ⚠ GB/GiB slip → guard: state unit per cell.

**Task 3 — Claim ledger rebuild.** Objective: re-verify every COMPLETE claim
by grep end-to-end (entry point → decision → test). Do: for each F-task,
record file/symbol evidence or downgrade to COMPLETE* with note. Done-when:
ledger diff vs `backlog.yaml` reviewed. ⚠ Trusting backlog text → guard:
grep is the only accepted evidence.

**Task 4 — Proxy-truth register.** Objective: living list of every proxy the
code trusts (headers, accounting, labels). Do: enumerate with file refs;
each gets a "verify-by" column. Done-when: register in report; Tasks 11–19
reference it. ⚠ Register going stale → guard: update it in the same commit
as any code change touching a proxy.

**Task 5 — Branch matrix.** Objective: enumerate cells —
{direct, stage} × {fresh, resume} × {paused, running-kill} × {cold, warm} —
and mark evidence level per cell. Do: matrix table; name unproven cells
(share-vs-offer, probe-fallback UI, running-clear Done row). Done-when:
matrix in report. ⚠ Generalizing from one cell → guard: no cell inherits
another cell's evidence.

**Task 6 — Lifecycle ownership re-audit.** Objective: re-prove BUG-R4/R5
territory on current code. Do: trace `onDestroy`, FGS start/stop, monitor
callbacks, service poller; confirm teardown never cancels/deletes; confirm
both relaunch branches (reattach/offer) prefill link + queue state. Done-when:
trace notes + any gap filed as defect with branch cell. ⚠ Reading fix
commit messages as proof → guard: read current code only.

**Task 7 — Thread-visibility sweep.** Objective: hunt C-1 pattern.
Do: grep cross-thread fields (service token/displayName, engine snapshots,
cached settings ceiling) for `@Volatile`/synchronization. Done-when: list
with verdicts. ⚠ "It works in tests" → guard: Robolectric won't catch JMM
visibility; reason from happens-before only.

**Task 8 — Exception taxonomy & swallow inventory.** Objective: every
`catch` classified (which exceptions, propagated/classified/swallowed,
journaled?). Do: grep inventory incl. `saveSessionSnapshot` empty catch,
settings read, rename attempts. Done-when: table; swallow-all entries
flagged for Task 9. ⚠ Narrow-catch repeat (E-1) → guard: default to
classifying `Exception` with `CancellationException` rethrown.

**Task 9 — Journal observability audit.** Objective: no silent failure on
any transfer-critical path. Do: for each Task-8 swallow, require journal
event (save failure, settings default, probe fallback reason in UI-visible
diagnostics, publish rename failure). Done-when: event list; gaps become
Task 34 candidates. ⚠ Journal-only visibility (owner can't see it) →
guard: diagnostics-visible or status-visible for user-affecting fallbacks.

**Task 10 — Checkpoint durability audit.** Objective: prove persisted
`covered` never exceeds bytes actually written **and forced**. Do: trace
`snapshotCoverage()` semantics (granted leases vs completed writes),
monitor cadence (≥4 MiB), executor ordering, fsync points on stage and
direct channels. Done-when: written proof or defect with cell reference.
⚠ Assuming scheduler coverage == durable bytes → guard: demand the
write-completion edge in code.

**Task 11 — Coverage ledger reconciliation.** Objective: explain SS-C
Read (4460.38 MiB) vs covered (4,468,998,144 B) divergence and the 0.00
Discarded. Do: define each counter's source/generation; check diagnostics
snapshot atomicity (Phase BOOT at 193 s suggests mixed generations).
Done-when: counter dictionary + divergence verdict (benign definition
difference vs real over-read). ⚠ Explaining from labels → guard: trace to
increment sites.

**Task 12 — Publication integrity audit.** Objective: full trace of both
publish branches (stage copy vs direct in-place): expectation provenance
(`result.bytes` circularity, fact §4.1), `identify()` advisory gaps (fact
§4.2), statSize checks, hash-optional behavior, timestamp-fallback rename.
Done-when: audit table mapping each check to what it can/cannot catch.
⚠ Proposing total-based expectation without tracing resumed inputs →
guard: P-5 checklist per branch.

**Task 13 — Naming-site inventory.** Objective: every producer of a
user-visible name. Do: grep `DISPLAY_NAME`, resolver call sites (FGS guess,
direct provisional, stage destination, direct rename), queue-row naming,
history `displayName`, publication query of `actualName`. Done-when:
site map with divergence risks (SS-B hash.bin queue row explained).
⚠ Fixing one site → guard: Task 34 changes must enumerate all sites.

**Task 14 — Resolver audit.** Objective: order-of-sources correctness incl.
`application/zip` mapping and real-ext respect. Do: build Dark-filename test
vectors (CD `.zip`, CD `.mkv`, octet-stream + pathless, query names);
record current outputs. Done-when: vector table (pre-fix baseline).
⚠ Treating CD filename as truth → guard: magic wins at publication (Task 31).

**Task 15 — Sniffer audit.** Objective: signature order (ftyp/box, EBML,
PDF/PNG/JPEG/GIF/WebP/WAV, audio, archives incl. APK first-entry, TAR),
prefix-size guards, `peekBody(512)` behavior, respect-real-ext policy
(fact §4.3). Do: table of (name-ext × magic) → decision today. Done-when:
matrix committed; P-2 risk assessed. ⚠ Offset>0 signature false positives →
guard: offset-0 only, except documented box-type offset 4 for ISO-BMFF.

**Task 16 — MediaStore row lifecycle audit.** Objective: insert→rename→
publish→fallback states for both strategies. Do: trace collision handling
(timestamp suffix), MIME_TYPE written at each step, `IS_PENDING` flips,
`discardPending` guard. Done-when: state table. ⚠ Assuming DISPLAY_NAME
query returns what we set → guard: SS-A may involve collision-renamed rows.

**Task 17 — Direct-probe audit.** Objective: current probe retry + journal
sufficiency. Do: trace `isCapable` retry, `storageStrategy()`, once-per-
process `DIRECT_PROBE`; check whether UI status ever explains stage
fallback to the owner. Done-when: verdict + Task-34 candidate if UI-blind.
⚠ Journal-only diagnosability repeat → guard: Task 9 rule.

**Task 18 — Space-gate re-audit (post-fix).** Objective: confirm single-source
derivation holds everywhere (fresh + resume `remaining` paths). Do: trace
`requiredBytes`/`decide` call sites, `available.takeIf > 0` UNKNOWN policy,
margin source. Done-when: parity proof decision==display on both branches.
⚠ Testing fresh only → guard: resume `remaining` cell explicitly.

**Task 19 — Expected-bytes provenance.** Objective: where does `expected`
come from, per redirect hop? Do: trace probe response Content-Length →
final URL → `stageSize/activeSessionTotal`; zip-wrapper and redirect cases;
SS-D's `fe81…` file: host/total from journal if owner can share.
Done-when: provenance chain documented; wrong-response candidates named.
⚠ Trusting first response length → guard: final-response length is the
only candidate; verify 206-vs-200 handling.

**Task 20 — Resume identity audit.** Objective: strong/weak/none ETag ×
Last-Modified × size matrix on current engine path (not just Room layer).
Do: trace drift → discard/restart; 200-on-resume; SS-C shows `etag=strong
modified=yes` — confirm that path's tests exist. Done-when: matrix with
test refs. ⚠ Room-layer tests masking legacy-path gaps (dual-path trap) →
guard: evidence must name the executing path.

**Task 21 — Settings wiring map.** Objective: every `FluxSettings` field →
reader(s) → UI (or explicit deferred note). Do: grep each field; classify
wired/model-only. Done-when: map in backlog notes; no field claimed wired
without reader+test. ⚠ "Persisted therefore works" → guard: Task 3 rule.

**Task 22 — Share-intent branch audit.** Objective: cold-start vs
`onNewIntent` × {idle, busy, resume-offer pending, queue non-empty}.
Do: trace `ingestLinks` conditions per cell (P-3). Done-when: cell verdicts;
collision cell gets Task-34 candidate. ⚠ Testing idle-only → guard: matrix
from Task 5 is the checklist.

**Task 23 — UI state ownership audit.** Objective: queue-row names (SS-B
hash.bin), stale texts, diagnostics generation mixing (SS-C Phase BOOT).
Do: trace who writes status/queue/diagnostics per lifecycle moment.
Done-when: writer map; stale-value cells listed. ⚠ Fixing text without fix-
ing writer ownership → guard: single-writer rule per surface.

**Task 24 — Diagnostics truth audit.** Objective: every diagnostics field →
source counter + generation. Do: field-by-field trace (Phase, milestones —
incl. 70,670 ms eighth-active anomaly — payload read/discarded, ranges).
Done-when: dictionary; fields without wired sources marked FABRICATED-ZERO
or STALE. ⚠ Displaying zeros as measurements → guard: unavailable must
render unavailable (em-dash precedent in Compose cards).

**Task 25 — Benchmark readiness.** Objective: F7.1 protocol sheet ready
before any speed claim. Do: same-URL ABBA blocks, checksums, failure
inclusion, median/dispersion; competitor set {1DM, DM Pro, aria2, Flux}.
Done-when: sheet in docs; zero cross-host conclusions in any report.
⚠ SS-B-style comparisons → guard: reject any non-paired numbers in review.

**Task 26 — CI proof hygiene.** Objective: proof assets never self-destroyed.
Do: record concurrency rule in docs; recompute floor from test report;
record run ids + artifact ids/sizes per proof. Done-when: hygiene note +
floor recomputed for `b2d9a45` (expect ≥491). ⚠ Memory-based floor →
guard: report or it didn't happen. P-10 applies.

**Task 27 — Git/workspace hygiene.** Objective: clean-tree discipline.
Do: HEAD/status verification ritual documented; stale-restore detection
(untracked resurfacing) checklist; intended-files-only commits.
Done-when: ritual in prompt/report; current incident (round-13 recovery)
recorded. ⚠ Committing restored-files wholesale → guard: diff vs remote
tip must be empty before new work.

**Task 28 — Release hygiene.** Objective: version + signing friction plan.
Do: assess stagnant `versionCode`/label mismatch (SS-D `V0.5.2` vs
`0.6.0` vc10), per-runner debug signing impact on `install -r`; propose
stable-debug-key or documented uninstall-flow guidance (owner-held release
identity remains F8.5). Done-when: options note; no signing secrets in repo.
⚠ Bundling signing changes with feature fixes → guard: separate commit.

**Task 29 — COMPLETE-claim gate.** Objective: codify the new definition
(non-negotiable 2) into backlog workflow. Do: add gate checklist to
`backlog.yaml` header; downgrade/annotate any claim failing it (COMPLETE*).
Done-when: header updated; F5.3/F5.5/F5.6 notes consistent. ⚠ Gate becoming
rubber stamp → guard: each claim links grep/test/device evidence ids.

---

## 9. ABOVE-ISSUE TASKS 30–32 (latest screenshots — forensic, evidence first)

**Task 30 — Storage: SS-D "72.1 GB needed, 33.7 GB free" forensic.**
Objective: determine whether refusal is correct-given-expected, or expected
itself is wrong. Do: (a) recompute from screenshot (Task 2): refusal is
arithmetically correct iff direct + expected≈72.1×10⁹ B; (b) audit Task 19
chain for this input (host unknown — `fe81b68207ffc03f7fde8712de77cf3fd48b9b637`
is a URL path segment; journal lines would give host/total — request via
Task 33 only if needed); (c) candidate defect classes: expected from wrong
redirect hop, expected from a **zip-wrapper total** while user wants inner
file, `remaining` on resume mis-backfilled, margin surprise, available-bytes
from wrong volume, GB-decimal rounding at boundary. Done-when: verdict per
candidate with evidence level; regression tests: screenshot-number cases
(72.1/33.7 direct → INSUFFICIENT with required==display; 26.5/51.9 direct →
SUFFICIENT; stage variants). ⚠ "Fixing" a correct refusal or reintroducing
display/decision divergence → guards: non-negotiables 3, 5.

**Task 31 — Zip/bin: SS-A Dark file forensic.**
Objective: discriminate H1–H5 (§5) before touching naming code. Do:
(a) owner minimal artifacts (Task 33): first-16-bytes hex of the published
Dark file, its exact byte size, Files-app type/MIME details, FLUX journal
lines (`NAME_SNIFF`, `DIRECT_PROBE`, `SESSION_SAVE`, publish lines) and
Done-row SHA-256 if present; (b) code side: Tasks 13–16 matrices applied to
Dark filename vectors (CD `.zip` + EBML magic; octet-stream + extensionless;
CD `.mkv` + PK magic). Fix candidates **only if** evidence supports:
magic-contradicts-extension correction at publication for the confident
families (EBML↔zip, PK↔mkv/mp4, ftyp↔zip) while preserving genuine zip
containers (PK magic stays zip regardless of name); `identify()` policy for
extension/magic mismatch (reject vs rename vs warn — journal either way).
Done-when: discrimination table + failing-first tests (EBML-with-later-PK
bytes ≠ zip; genuine PK zip named `.mkv` → zip; APK first-entry preserved).
⚠ P-1 overcorrection and round-9 repeat → guards: offset-0 magic only;
genuine-container tests mandatory; installed-build provenance (Task 1/H4)
checked before blaming current code.

**Task 32 — Corruption: SS-A CRC + "not downloaded from 46:10" forensic.**
Objective: determine truncation vs holes vs wrong-expectation, and whether
FLUX published an incomplete file as complete. Do: (a) compare published
size vs server total vs journal `totalBytes` (Tasks 11, 19); (b) tail-vs-hole
discrimination: size==total + zero-ranges → holes; size<total → truncation
published anyway (circular verify, fact §4.1); (c) resume-checkpoint chain
audit (Tasks 10–11) for over-claimed `covered`; (d) if zip (H2): entry-level
CRC failure position localizes missing ranges. Design constraints for any
fix: integrity floor must not depend on optional user hash (P-7); prefer
coverage-completeness proof over hole scans (P-6); expectation = persisted
server total, verified per branch incl. resume (P-5). Done-when: mechanism
verdict with evidence, or explicit "insufficient evidence — Task 33 asks
pending" stop. ⚠ Speculative rewrite of publication → guard: Task 33 gate
is absolute; no evidence, no code change.

## 10. GATED FOLLOW-THROUGH — Tasks 33–40

**Task 33 — Evidence gate (STOP point).** Objective: obtain only the
discriminating artifacts still missing (§5/§9 lists), each mapped to the
hypothesis it kills. Ask owner (minimal, exact): 1) first 16 bytes hex of
the Dark file (MT Manager/Termux `xxd -l 16` or equivalent — one screenshot),
2) exact file size in bytes (Files details), 3) FLUX Diagnostics journal
excerpt (NAME_SNIFF/DIRECT_PROBE/SESSION_SAVE/publish), 4) which artifact
ids were installed. Done-when: H-table resolved or owner declines →
record "unresolvable" and scope fixes to code-audit-proven defects only.
⚠ Open-ended QA burden (P-9) → guard: four asks maximum per round.

**Task 34 — Evidence-backed fixes (small commits).** Objective: implement
only what Tasks 30–32 proved. Rules: one defect per commit; named arguments
for snapshot saves; Python string-replace edits must assert `count==1`;
every fix enumerates naming/publication sites from Tasks 13/16. ⚠ Bundling
unrelated fixes → guard: bisectable commits or reject the change.

**Task 35 — Regression tests.** Objective: failing-first tests per defect,
screenshot-number vectors (Tasks 2/30), branch-matrix cells (Task 5) —
including genuine-zip-preserved cases (Task 31) and both publish branches
(Task 12). Done-when: tests fail on old code (demonstrated), pass on new.
⚠ Green-on-old-code tests → guard: record the red run in the report.

**Task 36 — CI verification.** Objective: single dispatch, floor recomputed
from report (Task 26), artifact ids/sizes recorded. Never dispatch during
an in-flight run (P-10). Done-when: run SUCCESS + artifacts listed in
report with sizes/ids. ⚠ Claiming proof from a cancelled run → guard:
conclusion must read `success` on the exact tip SHA.

**Task 37 — Docs & backlog honesty.** Objective: device report Round-13
entry (evidence, verdicts, levels), backlog notes updated per Task 29 gate,
residuals listed without inflation. Done-when: docs match code+evidence;
no status upgraded without its evidence ids. ⚠ Summary-of-summary caveat
loss → guard: copy verdicts with their evidence levels verbatim.

**Task 38 — Owner retest script.** Objective: minimal exact steps closing
F4.11 items: storage start (device numbers), Dark-type file naming +
first-bytes check, share-intent from a real app, airplane park/resume,
pause→swipe→resume, delete-dialog states, screen-off stretch. Done-when:
script delivered; results recorded per cell when owner reports.
⚠ Mega-checklist burden → guard: one file, one behavior per step, expected
observable stated *before* the step.

**Task 39 — F7.1/F7.2 readiness.** Objective: after fixes are device-proven,
prepare (not claim) benchmark protocol sheet (Task 25) and endurance list
(1–10 GB, network loss, storage exhaustion) for owner approval.
Done-when: sheets ready; statuses remain BLOCKED until owner runs them.
⚠ Benchmarking before corruption verdict → guard: F7.1 compares speed of
*correct* transfers only.

**Task 40 — F8.5 RC readiness statement.** Objective: final honest gate
report: F4.11/F7.1/F7.2 evidence status, Task 28 signing options, residual
gaps (settings screen items from Task 21). Done-when: statement lists every
blocker with owner-side action; nothing marked passed without evidence ids.
⚠ "RC-ready" by accumulation → guard: gate passes only when each F8.5
deliverable line cites its proof.

## 11. Agent final-report template (mandatory shape)

```
ANCHOR: branch / HEAD sha / CI run id+conclusion / artifact ids+sizes
PROVEN (CI): ...
DEVICE-PROVEN: ... (or "none this round")
DEVICE-UNVERIFIED: ...
VERDICTS: per hypothesis/task with evidence ids
REGRESSIONS INTRODUCED: ... (or "none known" + how checked)
OWNER RETEST OWED: ... (exact observables)
BACKLOG CHANGES: ...
```

Any report missing the DEVICE-PROVEN/UNVERIFIED split is rejected as a
repeat of mistake §6.1/§6.3.

*End of prompt. Execute Task 1 first. Make no mistake unrecorded.*

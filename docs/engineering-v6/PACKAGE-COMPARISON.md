# Flux vs Packages (P00–P19) + DMPro — Comparison, % Complete, Next Steps

Date: 2026-12-21 · Baseline: 420 tests green, CI
`50788547948` @ `95eff0f` (+ this round-3 fix commit).
Method: SPEC-DIGEST §10 mapping checked against source and
test suites at this commit; DMPro column from the owner's
2026-12-21 recents screenshot. Percentages = share of that
package's specified scope implemented at CI/L1/L2 evidence.
L3 (device) evidence exists only from owner rounds 1–3.

## Executive summary

- **Agent-executable work: 100% done** (Phases 0–6 + 8,
  tasks F0–F8.4 COMPLETE in `backlog.yaml`).
- **Package capability implemented: ~90%** at unit/CI level.
- **Device-verified: in progress** — download/pause/resume
  personally verified by owner; recents-survival fix
  (round 3) awaiting owner retest; background/screen-off,
  competitive benchmarks, endurance still owed (F4.11/F7).
- **Current step:** F4.11 round-3 retest. **Next feature:
  queue system (Phase 9, design below) — starts immediately
  after this fix, no dependency on retest outcome.**
- V1.0 RC gate (F8.5): NOT PASSED, blocked on F7.1/F7.2 +
  signing identity (owner). Version stays `0.6.0`.

## Per-package comparison (P00–P19)

| Pkg | Subject | State in current app | % | Remaining gap |
|---|---|---|---|---|
| P00 | Continuation/evidence contract | CI gates, floor enforcement, honest status labels | 100 | — |
| P01 | Project memory (history) | Archived; used as history only | 100 | — (by design) |
| P02 | Performance protocol | Milestones, clocks, headline metric implemented | 80 | Competitive paired protocol = F7.1 (owner device) |
| P03 | BURST activation | Planner + header-gated mode implemented, flag OFF (F3.7 evidence) | 90 | Device tuning |
| P04 | ADAPTIVE V2 | Trial/discovery implemented, flag OFF | 90 | Device tuning |
| P05 | RANGE V2 | chooseBytes implemented, flag OFF | 90 | Device tuning |
| P06 | FINISH tail | Tail planner implemented, flag OFF | 90 | Device tuning |
| P07 | Transport/HTTP | OkHttp transport + conformance suite; Cronet measured & rejected | 100 | — (revisit triggers documented) |
| P08 | Buffers/writes | Bounded pool + write loop proven | 100 | — |
| P09 | Learn V2 | Rules + profiles implemented | 100 | — |
| P10 | Benchmark measurement | Windows/milestones/simulator done | 70 | Endurance 1–10 GB = F7.2 (owner approval) |
| P11 | Lab evidence | Simulator + fault fixture + property tests | 100 | — |
| P12 | Controller lifecycle | Controller/registry/protocol implemented; UI reads snapshots | 95 | Legacy buttons bypass controller commands (direct engine calls) |
| P13 | Recovery persistence | Room checkpoints/crash-injection proven; legacy UI bridge via durable sessions (rounds 2–3) | 95 | Full Room-protocol wiring into legacy download path |
| P14 | Background Android | FGS dataSync, notifications, network authority, boot reconcile | 80 | L3 background/screen-off evidence (owner round 4) |
| P15 | Storage/publication | Planner, space policy, journal, stage preservation | 85 | Publication unification; direct-destination gated OFF (device proof) |
| P16 | Compose M3 interface | Theme/screens/models built; legacy MainActivity is the live UI | 80 | Host Compose screens as primary UI (downloads list) |
| P17 | Advanced transport/native | Cronet rejected (E2), native rejected (Amdahl) | 100* | *as evaluated; revisit triggers documented |
| P18 | Guardian verification | CI gates, reports, annotation diagnostics | 100 | — |
| P19 | Integration/delivery | Review, audit, traceability, deliverables done | 85 | RC gate blocked (F7.1/F7.2/signing) |

## DMPro comparison (from owner's screenshot)

| DMPro feature (observed) | Flux today | Gap |
|---|---|---|
| Multiple simultaneous downloads list | Single active transfer | **Queue system — Phase 9 (next)** |
| Tabs: All / Downloading / Queued / Paused / Errors / Done + counts | Single-transfer screen | Phase 9 list UI |
| Pause all / Resume all | Per-transfer Pause/Resume button | Phase 9 |
| Per-item RESUME / DETAILS / REMOVE | Resume offer after relaunch; details text view | Phase 9 |
| Search downloads | — | Phase 9 (low priority) |
| Paste one or more links (batch) | Paste & Download (single; parser supports multi-line batches) | Wire batch→queue in Phase 9 |
| Custom save-to path (`/storage/emulated/0/Download`) | Fixed `Downloads/Flux` | SAF picker — later phase |
| Stream mode (in-order, single connection) | Parallel ranges only | Later phase |
| HLS master support | Direct HTTPS files only | Later phase |
| 4 parts / 8 parts with per-file progress | Workers + % in single view | Phase 9 list shows % per item |
| Paused items persist in list across days | Durable session (single) survives recents/process death | Phase 9 extends to N items |

DMPro files in owner's screenshot were **paused mid-transfer at
~55%** (84.6 MB / 154.5 MB) — note Flux now matches the
persistence expectation (round 3), but list/queue UX is the
remaining visible difference.

## Queue system — design (Phase 9, next task)

Decisions (locked unless owner objects):

1. **Sequential FIFO, one active transfer.** The engine +
   controller are single-active by design (N-04); the queue
   orchestrates: when the active transfer completes, is
   discarded (user cancel), or fails unrecoverably, the next
   queued URL starts automatically. Parallelism stays
   *within* a file (workers), matching Flux's speed model.
2. **Persistence:** queue v2 in the session store — ordered
   list of pending URLs kept alongside the active durable
   session; survives recents-clear/process death like the
   active transfer (round-3 machinery reused).
3. **UI:** below the existing controls, a programmatic list:
   one row per queued/active item (name, % when active,
   state), REMOVE per waiting item; "Pause all" pauses the
   active transfer, "Resume all" resumes/drains. Batch
   paste enqueues all parsed links.
4. **Ordering guarantee:** FIFO by enqueue time; a paused
   active transfer blocks the queue until resumed/discarded
   (predictable, DMPro-like enough); errors keep the item
   listed as resumable instead of vanishing.

ETA: implementation starts immediately after the round-3
recents fix (this commit). Sequence: store v2 + tests →
controller/Activity orchestration → list UI → owner retest.
No dependency on F7/F8.5.

## Continuation prompt (copy-paste for any future session)

```
Continue FLUX Engine at /home/user/Flux-engine, branch
arena/66a6870b-flux-engine. READ FIRST (in order):
docs/engineering-v6/CONTINUATION.md,
docs/engineering-v6/PACKAGE-COMPARISON.md,
docs/engineering-v6/backlog.yaml, docs/engineering-v6/F8.3-TRACEABILITY.md.
Constraints: builds/tests ONLY via GitHub Actions
(.github/workflows/build.yml, floor in file); no local JDK.
Never claim device/benchmark evidence that does not exist
(N-12); unknown = UNVERIFIED. Dev branch only, no force-push.
Checkpoint report after EACH task (P19 SS17 format), then
continue without waiting. Current state: 420 tests green;
F4.11 owner-device retest round 3 pending (pause/resume
verified; recents-survival fix shipped). NEXT TASK: Phase 9
queue system per PACKAGE-COMPARISON.md design. After queue:
F7.1 competitive benchmark + F7.2 endurance (owner device),
F8.5 RC gate (owner signing identity). Owner reports device
results in chat with screenshots — record them in
F4.11-DEVICE-REPORT.md rounds.
```

## Errata 2026-12-21 (round 4)

Owner directed: "Don't build, 1st create a prompt" — the
queue ETA above ("starts immediately") is superseded.
`MASTER-PROMPT.md` now governs sequencing: BUG-R4 (recents
short-interval cycling) fix + owner round-5 retest FIRST,
Phase 9 queue only after the base is stable again.

## Errata 2026-12-21 (round 7, P16 hosting step)

Owner directed proceeding ("Go") before round-7 retest
completed. P16 gap narrowed: the Compose downloads list
is now HOSTED — `FluxDownloadsActivity` (manifest, not
launcher) reachable via "Downloads list (Compose)" in the
legacy UI. It polls the same authoritative sources as the
legacy monitor (controller card snapshot, persisted queue,
Done history), maps them via the pure
`FluxDownloadsModels` builder, routes Pause/Resume/Cancel
to the controller, queued Cancel to queue-store removal,
and PasteBar enqueue into the persisted queue. The legacy
Views UI remains the launcher until owner round-7 passes;
flipping is then a one-line manifest change. Known v1
limits: active card name is the generic fallback (the
controller publishes no URL), Done cards expose no Open
(generate no content URI is stored), cancelling from the
Compose list preserves the stage for resume by design.

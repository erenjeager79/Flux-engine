# FLUX ENGINE — V6.0 SPEC DIGEST (working form)

Normative compression of Packages P00–P19 plus the standing V5.0 §01–26 authority.
This file is the *reading* form: rules, contracts, formulas, order of work.
It is not a substitute for repository inspection. Where this digest and the actual
source disagree, **source + measured evidence win**; where this digest and a package
disagree, re-read that package before acting.

Status: derived document. No requirement here is "implemented" merely by existing here.

---

## 0. Authority and precedence

| Rank | Source | Rule |
|---|---|---|
| 1 | V5.0 Final Engineering Specification §01–26 | Mandatory, authoritative, never discarded |
| 2 | Package 00 (master continuation directive) | Process/evidence contract |
| 3 | Packages 01–19 | Engineering blueprints; supplemental, revisable |
| 4 | Repository source + CI/artifacts + measurements | Authoritative for *current state* |
| 5 | Package 01 (project memory dossier) | Historical evidence only, never proof of current state |

`V6.0` is the *blueprint generation*, not an APK version. Reference Kotlin in packages is a
proposal until it compiles, passes tests, and is integrated — it has no status of its own.

---

## 1. Invariants (violation = release blocker)

| ID | Invariant | Enforced by |
|---|---|---|
| N-01 | No byte is published unless coverage is complete **and** integrity-verified. No partial, no mixed-representation file. | publication gate + coverage ledger |
| N-02 | Exactly one active writer per byte. Ownership ledger conserves the resource: `pending + activeUnreserved + reservedInFlight + committedUnique = total`. Overlap detection is independent of coverage normalization. | allocator + property tests |
| N-03 | Durable coverage never advances ahead of proven storage. fsync/force happens **before** the DB transaction records those intervals. | checkpoint protocol |
| N-04 | One authoritative controller owns every task lifecycle. UI, notification, worker, DB observer cannot complete, start, or duplicate a transfer. | controller + registry |
| N-05 | Every async callback carries a generation/execution token; stale tokens cannot write, complete, or publish. | generation checks |
| N-06 | Watchdog stays **passive** by default. Active cancellation requires classified cause + fault-injection proof + all passive-watchdog tests green. | FluxWatchdog |
| N-07 | Server backoff / `Retry-After` overrides adaptive exploration, learning, and tail splitting. Never shorten an applicable deadline. | backoff authority |
| N-08 | Manual configuration is respected up to real permissions/safety limits; AUTO may never override user-permitted ceilings, and learning may never override safety limits. | policy hierarchy |
| N-09 | No secrets in source, logs, diagnostics, artifacts, notifications, or workflow output. No TLS-validation bypass. No sensitive-header replay across origins. | security review |
| N-10 | Production modules: `:app` and `:engine` only. No whole-engine replacement, no `generate.sh` as source, no speculative framework introduction. | build/review |
| N-11 | Version/provenance honesty: an artifact must self-identify with the commit it was built from. | build stamping |
| N-12 | Unknown = `UNVERIFIED`. No fabricated execution, APKs, benchmarks, or reviewer identities. | status labels |
| N-13 | Exactly one authority may change concurrency. Watchdog, learning, transport and scheduler must not each raise worker counts. | controller |
| N-14 | Buffer pool is strictly bounded; "poll-or-allocate" escapes are defects. No use-after-release. | pool tests |
| N-15 | The headline metric spans initiation→published-usable-file inclusive of startup, retries, storage, verification, publication. Display speeds and benchmarks are distinct, named quantities. | measurement |
| N-16 | No ads, tracking, subscriptions, accounts, cloud dependency, or unrelated browser/media features. | scope |
| N-17 | No destructive git operations, no force-push to `main`, no modification of unrelated work, isolated dev branches only. | process |
| N-18 | Correctness is a hard constraint, never a weighted term. A faster corrupt file is a failure, not a better score. | objective function |
| N-19 | Resource identity (strong ETag / equivalent) must survive redirects, transport changes, resume and fallback. Filename+size is not identity. | HTTP layer |
| N-20 | Small remainders are always completed; zero-byte resources are legitimate; neither may be dropped by a planner's minimum-size policy. | planner contracts |

---

## 2. Target component map (responsibility / owns / must not)

| Component | Responsibility | Owns | Must not |
|---|---|---|---|
| `FluxController` (single) | command intake, state machine, generation issue, policy arbitration, snapshot publication | task state, generation, permits, decisions | hold locks across I/O; let UI/notify/worker mutate state |
| `FluxExecutionRegistry` | in-process duplicate-execution guard | active tokens | be the only guard across process death |
| Scheduler / Allocator | lease allocation, ownership ledger, work stealing, ledgers | intervals, leases, worker assignment | write bytes; call network under lock |
| AdaptiveController (AUTO) | phases BOOT→DISCOVER→SETTLE→CRUISE→PRESSURE→RECOVER→FINISH | target worker count, trial records | exceed permits; restore obsolete trials |
| Budgets (global/host/transport/storage) | permitted concurrency envelopes | permit counts | be derived from user config alone |
| Transport (OkHttp; Cronet experimental) | execute calls, stream bodies, protocol negotiation, metrics, cancellation | calls, responses | choose ranges, decide completion, buffer unboundedly |
| Buffers | bounded reusable buffers w/ exclusive leases | pool slots | allocate on exhaustion |
| Writer | positional writes, partial-write handling, committed accounting | write reservations | mark committed before write succeeds |
| Storage/Publication | stage, export, journal, publication commit | stage files, journal phases | delete a valid stage because publication failed |
| Persistence (Room + DataStore) | task rows, durable intervals, publication journal, settings | durable truth | be written per-buffer; drift ahead of fsync |
| Execution host | FGS `dataSync` / UIDT / WorkManager as *hosts* | Android execution | duplicate an owned task |
| Learning | host/network/size/transport profiles | local profiles | store URLs/credentials; refresh expiry on failure |
| Metrics/Bench | clocks, milestones, windows, reports | measurement | conflate window/average/peak; fabricate zeros |
| Lab (test-only) | deterministic simulation, fault injection, ownership oracles | seeds, reports | ship in APK; substitute for device evidence |

**Control plane vs data plane:** commands/lifecycle/policy flow through the controller; payload
never does. No central queue per received buffer. No global lock around network or disk I/O.

---

## 3. Policy contracts (pure logic, tested first)

Extract pure decision logic, test it deterministically, then wire it in behind the controller.
All must be total functions on documented input domains: reject NaN/Inf/negative/overflow
rather than propagate them.

| Contract | Key parameters | Invariants |
|---|---|---|
| `BurstActivationPlanner` (P03) | prefix ∈ [1, total]; worker budget 1..16; min additional range | prefix/remaining exactly adjacent; `additional < total budget`; never authorizes I/O; zero additional ⇒ sequential continuation, remainder never abandoned |
| Header-gated activation (P03, experimental) | prefix sizes 16/32/64/128/256/512 KiB | prefix is a counted lease against all budgets; no activation on HTTP 200, malformed `Content-Range`, unknown length, unsafe encoding, stale generation, pending cancel, active backoff, missing authorization |
| `FluxTrialPolicy` + config (P04) | minObs 1 s, maxObs 4 s, minGain 0.04, noise×1.5, severeRegression 0.15 | BACKOFF on pressure/backoff; ROLLBACK on invalid numerics or expired unproductive trial; OBSERVE bounded by deadline; KEEP requires all trial workers productive and gain ≥ max(minGain, 1.5·noise) |
| `FluxDiscoveryPlanner` (P04) | ladder 2→4→8→12→16 | candidate ≤ allowedMax ≤ work-limited max; reduced max never destroys active leases |
| `FluxExplorationBenefit` (P04) | R, A, B, startup L, extra cost | no double-counting startup; near-completion exploration returns ≤ 0 |
| `FluxRangePolicy` (P05) | min 1 MiB, max 32 MiB, align 64 KiB, target 2 s, E 0.90, fallback 4 MiB | never exceeds remaining/fair share/max; final byte preserved; uses BodyRate when adding turnaround (never CycleRate + turnaround twice) |
| `FluxTailPlanner` (P06) | minRetained 256 KiB, minHelper 256 KiB, minSavings 0.25 s, align 64 KiB | bytes conserved; reject if helper arrives after completion; reject if combinedRate ≤ current; split boundary outside all reservations (`reservedEnd ≤ split < oldEnd`) |
| `FluxTransportCost` (P17) | startup, rate, recovery, processing, uncertainty | reject unavailable/non-finite; no double-counted startup |
| `FluxLearnRulesV2` (P09) | expiry 7 d; min 8,000,000 B and 5,000 ms; α 1.0/0.40/0.22; caps 100/20 | failure never revives expired success; invalid inputs cannot create success; failure evidence ≠ performance sample |
| `FluxRollingRate` (P10) | window ns, ≤128 samples | monotonic, non-decreasing counters; periodic idle sample so display decays; reset on generation change |
| `FluxDisplayMath` (P16) | progress, ETA | no division by zero; unknown total ⇒ indeterminate; ETA covers transfer only, never implies verification done |
| `FluxCoverage` (P13) | normalize/missing/coveredBytes/isComplete | overflow-safe; duplicate bytes cannot mask a gap; empty resource is complete |
| `FluxSafeName` (P15) | ≤180 UTF-8 bytes default; compound extensions | strips control/separator/bidi chars; blocks traversal; preserves extension; re-sanitizes after collision suffix |
| `FluxSpacePolicy` (P15) | available, stage remaining, export extra, margin | UNKNOWN is an explicit safe policy, not acceptance; separate volumes assessed separately |
| `FluxStoragePlanner` (P15) | 8 capability flags | conservative: direct-pending only when all capabilities proven |
| `FluxStateMachine` + tokens (P12) | 16 states | no direct DOWNLOADING→COMPLETED; pause passes through PAUSING; terminal states never transition; restart uses explicit operation + new generation |
| `FluxNetworkPolicy` (P14) | available/internet/validated/wifi/metered/generation | WAIT_FOR_WIFI on policy; validation is signal not proof; Wi-Fi ≠ unmetered |
| `FluxContentRangeParser` (P07) | satisfied `bytes a-b/total`, ≤128 chars | reject malformed/unsatisfied; never loosen validation to accept more servers |
| `FluxBoundedBuffers` (P08) | capacity 1..64, 16 KiB..512 KiB | exhaustion returns null (never allocates); double close harmless; lease single-owner |
| `FluxWriteLoop` (P08) | zero-progress threshold 3 | partial writes looped; committed only after success; cancellation between writes; no optimistic progress |
| `FluxReferenceSimulator` (P11) | scenario matrix | deterministic; virtual clock; bounded event budget; never claims integrity |

Reference-code caveats (found while reading; see §8) must be resolved before integration.

---

## 4. Lifecycle, persistence, checkpoint contracts

**Pause:** accept → PAUSING → stop allocation/retries → cancel or cooperatively finish reads → let
issued writes reconcile → join workers → reconcile exact committed intervals → fsync → persist
checkpoint transactionally → release ownership → PAUSED. Never report PAUSED before quiescence; on
checkpoint failure keep the last proven durable checkpoint and classify the storage error.

**Cancel:** record intent → prevent activation → invalidate tokens → cancel calls → stop writers →
await cleanup → reconcile → remove owned artifacts per policy → confirm or persist cleanup debt →
CANCELLED. Never delete while a writer can still touch the file; late cancel after publication
commit must not rewrite history to "cancelled".

**Resume:** validate eligibility → acquire ownership → load durable metadata → inspect actual file →
revalidate identity → recover exact gaps → obtain permits → new session → continue compatible
intervals only. Unverifiable identity ⇒ safe restart, never append untrusted bytes.

**Checkpoint order:** snapshot eligible written intervals → writer barrier → filesystem durability
(`force`) → single Room transaction (generation + revision + ranges + totals) → publish progress.
Checkpoint cadence candidates: 1/2/5 s and 4/16/32/64 MiB (experimental; measure overhead vs
worst-case loss; always final checkpoint on pause/complete).

**Recovery reconciliation:** persisted DOWNLOADING ≠ still executing. On start: inspect state,
generation, cancel intent, actual stage file, identity, durable intervals, publication journal,
retry eligibility. Never auto-retry user-paused, never revive cancelled, never blindly restart a
committed publication. DB claims progress but file missing/short ⇒ invalidate that coverage.
File longer than coverage ⇒ do not accept extra bytes. Preallocated length ≠ completeness.

**Publication phases (persisted):** `NONE → STAGE_READY → DESTINATION_RESERVED → COPYING →
COPY_FINISHED → VERIFYING_DESTINATION → READY_TO_PUBLISH → PUBLISH_COMMITTED → CLEANUP_PENDING →
COMPLETE`. Preserve the valid stage on publication failure so retry needs no network. Publication
success + DB failure is reconciled by inspecting the owned destination — never create a duplicate.
Orphan detection only within application-owned resources.

**Android host:** FGS `dataSync` (`FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`,
`POST_NOTIFICATIONS`, service `exported=false`) and/or UIDT where supported; WorkManager for
deferred/eligible work only. One mechanism per task. No boot-time evasion of FGS rules, no
`START_STICKY` assumption, no permanent wakelocks, no battery-exemption demands. `onDestroy` is not
a cleanup guarantee. Notification actions carry task identity + generation, are revalidated, and
never leak URLs.

---

## 5. Measurement contract

Headline: `VerifiedUsefulThroughput = VerifiedUsefulBytes / (publishedUsable − initiated)`, one
monotonic origin (`elapsedRealtimeNanos` on Android; injected clock in tests). Initiation is the
user's explicit action; completion is after verification **and** publication.

Named, non-interchangeable quantities: current useful speed (rolling), smoothed display, active
average, end-to-end average, payload rate, peak sustained (windowed), provisional (incomplete).

Milestones: initiated, request prepared, call start, DNS start/end, connect start/end, headers,
identity validated, storage ready, first payload, first successful write, parallel activation,
2nd/4th/8th productive worker, 1/10/100 MiB written, 25/50/75/85/90/95/99 %, transfer finished,
verification finished, publication finished. Unavailable milestones stay unavailable — never zero.

Byte accounting stays separate: payload observed ≠ accepted ≠ written ≠ durable ≠ verified ≠
published; discarded/retry/duplicate tracked explicitly; fallback never resets lifetime network cost.

Worker metrics: requested / configuredMax / global-, host-, transport-permitted / target / active /
productive / awaiting-headers / awaiting-storage / in-retry. `productiveWorkerRatio`,
`assignmentIdleRatio`; active ≠ productive; HTTP/2 stream ≠ TCP connection.

Formulas in use (P02/P03/P05/P06/P10/P19): startup cost `T = F/S` vs `T_startup + T_transfer + tail`;
range efficiency `E = R/(R + V·L)`, `R_min = (E/(1−E))·V·L`; scaling
`ΔS/S`, `ΔS/Δn`, `S(n)/(n·S(1))`; regret `(T_policy − T_best)/T_best` (aspirational AUTO median ≤ ~5 %,
not a release gate); paired speedup `T_competitor/T_flux` vs time reduction `1 − T_flux/T_competitor`;
Amdahl `1/((1−P) + P/S)` to reject native work (5 % at 2× ⇒ 2.56 % overall).

Benchmarks: ABBA/repeated blocks, cold vs warm separated, one active transfer unless testing
concurrency, known size + known checksum + range support, external timing where displays differ,
report failures too. Escalation: fixture → 100 MB → 500 MB → 1 GB → 2 GB → 5 GB → 10 GB (last two
need owner approval).

---

## 6. Evidence ladder and status vocabulary

`NOT STARTED · IN PROGRESS · IMPLEMENTED · COMPILED · UNIT TESTED · INTEGRATION TESTED · DEVICE
VERIFIED · BENCHMARKED · BLOCKED · KNOWN LIMITATION · UNVERIFIED`

Level 1 = mathematical simulation. Level 2 = controlled HTTP (MockWebServer / local fault server).
Level 3 = physical Android device. Levels are not interchangeable; L1 never becomes L3 by repetition.
Correctness gates fail immediately; performance gates compare repeated comparable baselines and
never fail on shared-runner jitter.

---

## 7. Delivery sequence (P19) and milestones

| Phase | Content | Exit evidence |
|---|---|---|
| 0 | preserve baseline, verify CI, provenance, test inventory, release blockers | green run pinned to a commit + artifact SHA |
| 1 | correctness: learning, attribution, clocks, fallback, publication, retry class, filenames, identity | failing-first regression tests green |
| 2 | lab: simulator, HTTP fault fixtures, ownership property tests, startup critical path | L1/L2 reports, no production claims |
| 3 | performance: burst, adaptive v2, range v2, tail, buffers, pressure | measured keep/revert decisions |
| **M1** | **Performance Engineering APK** | installable artifact + report, labelled not-final |
| 4 | persistence: controller, Room, checkpoints, pause/resume/cancel, recovery, FGS, notifications, network mgmt | crash-injection + reconciliation tests |
| 5 | UI: Compose M3 (downloads/settings/diagnostics), paste&download, batch, limits | compile + logic tests; visual = device |
| **M2** | **Daily Driver APK** | working pause/resume/persist/background on hardware |
| 6 | advanced: Cronet/HTTP-3 evaluation, selection, direct-destination, profiling | accept or reject with report |
| 7 | competitive + endurance | paired L3 report incl. failures |
| **M3** | **V1.0 RC** | full audit, deliverables, no open blockers |

Priority order for optimization decisions: correctness → user/authorized policy → server limits →
storage/memory safety → budgets → measured conditions → learning → exploration → tail.

---

## 8. Known conflicts and reference-code defects (must be fixed, not inherited)

1. **P12 vs P15:** no `VERIFYING/PUBLISHING → QUEUED` edge, so a publication retry re-downloads.
   Needs a persisted publication phase + a re-queue path honouring N-01.
2. **P13 entity vs P15 journal:** missing `publicationOperationId`, expected/computed checksum,
   trusted copied boundary → P15 §06 cannot be implemented on P13's schema as written.
3. **Current `Flux-engine` source:** zero foreground-service / notification / WorkManager / wakelock
   references — P14 is new architecture, prerequisite for any "daily use" claim.
4. **Provenance:** `main` declares `versionCode 8` / `0.5.2` while carrying merged V0.5.3 work.
5. **P16** requires Compose + Room + DataStore on an OkHttp-only Gradle 8.7/AGP 8.5.2/Kotlin 1.9.24
   project: a controlled build migration, isolated from engine changes.
6. **P04** `OBSERVE` needs an externally scheduled deadline evaluation; nothing in the reference
   policy enforces that timer — a controller duty, not a policy duty.
7. **P03** permits shaping depends on `validatedPrefixBytes` derived from validated metadata, never
   from the requested range length; the reference planner cannot enforce that — integration duty.
8. **P07** `Call.execute()` concurrency is not governed by OkHttp `Dispatcher` async limits: the
   scheduler must own explicit limits; do not "tune the dispatcher" as an optimization.
9. **P05** fair-share bound is conservative, not optimal; weighted allocation needs confidence
   weighting and clamping to avoid starving workers on noisy samples.
10. **P11** simulator assumes fair shared capacity, no congestion control, no publication: it can
    rank policies, never certify performance.

---

## 9. Open external dependencies (owner / environment)

| Item | Needed for | State |
|---|---|---|
| Repo decision: `erenjeager79/Flux-engine` (`Flux/`) vs this session's `erenjeager79/Flux` | all engineering | **blocking** |
| Delivery mode: dev branch + PR vs branch-only pushes | all engineering | **blocking** |
| Physical device runs (install APK, report screen-off/background/behavior) | N-12, P14, P19 §15 | unavailable to agent |
| Competitive benchmarks vs DMPro et al. | P19 §08 | agent cannot perform |
| Approval for ≥5 GB real transfers | P10/P19 endurance | deferred |
| Local JDK/SDK/Maven network | local compile | **unavailable**; all compile/test evidence via GitHub Actions |

Environment fact: agent egress allows GitHub/npm/PyPI only; `dl.google.com`, `services.gradle.org`,
Maven Central, `developer.android.com`, `rfc-editor.org` are unreachable. Local JDK, Gradle and
Android SDK are absent. Verification therefore runs as CI round-trips (~1–2 min/run on a public repo).

---

## 10. Package → section traceability

| Package | Primary subject | Digest sections |
|---|---|---|
| 00 | continuation directive, evidence contract | 0, 6 |
| 01 | project memory, history, hypotheses | 0, 8, 9 |
| 02 | first-principles performance protocol | 5 |
| 03 | BURST startup activation | 3, 5 |
| 04 | ADAPTIVE V2 discovery/trials | 3, 5 |
| 05 | RANGE V2 duration-targeted segments | 3, 5 |
| 06 | FINISH slow-tail redistribution | 3, 8 |
| 07 | TRANSPORT / HTTP correctness | 1 (N-19), 3, 8 |
| 08 | BUFFER / write correctness | 1 (N-14), 3 |
| 09 | LEARN V2 correctness | 3, 8 |
| 10 | BENCH measurement | 5 |
| 11 | LAB evidence levels | 6, 8 |
| 12 | CONTROLLER lifecycle/concurrency | 2, 4, 8 |
| 13 | RECOVERY persistence | 4, 8 |
| 14 | BACKGROUND Android execution | 4, 9 |
| 15 | STORAGE publication/integrity | 1 (N-01/03), 4, 8 |
| 16 | INTERFACE (Compose M3) | 2, 3, 7 |
| 17 | ADVANCED TRANSPORT / native | 5, 7, 8 |
| 18 | GUARDIAN verification/debugging | 6, 7 |
| 19 | integration + delivery contract | 7, 9 |

Machine-readable forms: `backlog.yaml` (work DAG, evidence class), `packages.index.yaml`
(package registry). Verbatim package text is **not** stored here; see `README.md`.

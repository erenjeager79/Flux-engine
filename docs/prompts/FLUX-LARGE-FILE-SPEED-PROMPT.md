# FLUX ENGINE: MULTI-AGENT SPEED AUDIT FOR 20–50 GB FILES

## 1. Mission

Find out, by reading the app's code line by line, what limits Flux's **average download speed on 20–50 GB files**. Then design the strongest engineering solutions to push past those limits.

Average speed means:

> verified, published file bytes ÷ total time from tapping Start to the finished file

Total time includes connecting, ramp-up, transfer, retries, waiting, restarts, copying, hashing and publishing. A 50 GB download that fails at 45 GB and starts again has a terrible average speed, so **surviving a multi-hour transfer is part of speed**.

Reach conclusions through a structured argument between specialist roles (section 5). Deliver a ranked diagnosis and exact solution designs. Do not implement them.

Flux was built to compete with 1DM+ and similar apps. Never claim that Flux beats a competitor, or give a speedup percentage, unless controlled and repeated measurements in the repository show it.

## 2. How to work

This is a one-shot assignment.

- Do not ask questions, request approval or send partial results. Make evidence-based decisions yourself and return one final response.
- If something is missing or a limit stops you, continue with what is available and state exactly what is incomplete.
- If a routine step fails, try a reasonable alternative before marking it incomplete.

**Allowed**
- Read everything in the repository, including local git history.
- Run read-only searches and small calculations.
- Create or update report files in `docs/speed-audit/`. If `docs/engineering-v6/deep-audit/` exists, you may also update documents D0–D7 there, keeping them synchronized.

**Not allowed**
- Changing production code, tests, Gradle files, workflows or `generate.sh`.
- Running tests, builds, CI, releases, benchmarks or device sessions.
- Network requests, including new competitor research.
- Committing, pushing, merging, updating a PR, or creating, switching or renaming branches.
- Resetting, cleaning, stashing or overwriting existing work.
- Exposing credentials, signed URLs or private data in notes or output.

## 3. Starting state

1. Read `AGENTS.md` first. Its integrity, HTTP and storage rules apply to every solution. If it conflicts with this prompt, this prompt wins for this assignment, except that file integrity always comes first.
2. Record the current branch, commit and working-tree status. Work on the branch this session is on. List changes that already existed and do not claim them as yours.
3. If `docs/engineering-v6/deep-audit/` exists (files `00` to `07`, 31 defects), read it before repeating any work. Keep its defect IDs, qualifications, UNKNOWNs and the historical zero-CI failure `51139419862`. If it does not exist, say so once and continue. Do not reconstruct its contents.
4. Confirm which source is actually built. `generate.sh` may contain older embedded Kotlin, so cite the source that the current Gradle and workflow files compile.
5. Keep a compact progress ledger in `docs/speed-audit/LEDGER.md`: files and line ranges read, tests inspected, conclusions, open questions and next step.

## 4. Leads to verify

These leads are **not proven causes**. Confirm, correct or reject each one against the current checkout. Line numbers come from `main` at `23c56c4` and may differ on your branch.

### 4A. Large-file leads

| Lead | What the code appears to do | Where |
|---|---|---|
| L1 No resume | The partial file is always deleted when a download ends, including after a failure. A failure at 49 GB restarts from zero. | `MainActivity.kt` 1369–1377 |
| L2 Short outage ends the download | Each range gets 3 retries, with about 2.8–3.4 s of total retry sleep. The count never resets after progress. One exhausted range stops the whole download. | `FluxEngine.kt` 132, 814–880; `FluxCore.kt` 128–133 |
| L3 Validator mismatch restarts everything | One unexpected 200, 416, URL, ETag or range response resets progress to zero and falls back to one connection. Servers behind load balancers may return different ETags. | `FluxEngine.kt` 545–588, 1224–1239 |
| L4 Expiring links | A worker 403 is not retried, and the original URL is not resolved again. Multi-hour downloads can outlive signed links. | `FluxEngine.kt` 552–558, 694–706, 1169–1171 |
| L5 Single stream has no recovery | Only selected HTTP errors are retried. A dropped connection ends the download. | `FluxEngine.kt` 502–513, 976–1007 |
| L6 No background protection | There is no service, wake lock or background transfer job. `onDestroy` cancels the download, and no `configChanges` are declared, so rotating the screen may cancel it. | `AndroidManifest.xml`; `MainActivity.kt` 1402–1409 |
| L7 Range size shrinks by percentage | In Auto, ranges drop to 3 MiB after 65% and 2 MiB after 80%. On a 50 GB file, the last 20% is 10 GB, or about 4,770 requests. | `FluxCore.kt` 679–718 |
| L8 Too many requests | In Auto, a 50 GB file needs about 11,000–14,900 range requests. Fixed 64 MiB ranges would need about 745. Every request can leave a worker idle for at least one round trip. | `FluxCore.kt` 281–290, 481–500, 679–718 |
| L9 Whole-file copy and hash | The finished file is read, hashed and written again. The space check needs roughly twice the file size free, so 50 GB needs about 100 GB. | `MainActivity.kt` 946–962, 1074–1092 |
| L10 Small reads | The 128 KiB buffer may be filled only about 8 KiB at a time because of Okio segment size. That would mean about 6.1 million read, lock and write cycles for 50 GB. Verify from Okio source if it is available locally. Otherwise mark the library behavior UNKNOWN. | `FluxEngine.kt` 606–689; `FluxCore.kt` 568–625 |
| L11 Slow workers are left alone | The watchdog only records stalls. A silent connection can hold its range until the 25 s read timeout, and a very slow connection is never replaced. | `FluxIntelligence.kt` 321–385; `MainActivity.kt` 31–33 |

### 4B. Speed-control leads

| Lead | What the code appears to do | Where |
|---|---|---|
| L12 Slow ramp | Auto adds one worker at a time. In an ideal replay, going from 4 to 8 took 45 s, and from 2 to 8 took 72 s. Unsteady speed can prevent any increase, and increases stop at 60%. | `FluxCore.kt` 659–782 |
| L13 Worker caps | Auto is capped at 8, or 4 on HTTP/2. Manual HTTP/2 is capped at 6. The scheduler maximum is 16. | `FluxEngine.kt` 1135–1160; `FluxIntelligence.kt` 92; `FluxCore.kt` 299 |
| L14 Learning saves the starting count | If Auto starts at 4 and succeeds at 8, it records 4. | `MainActivity.kt` 1153–1175 |
| L15 Strong ETag required | Without one, Flux uses a single connection even if 16 workers are selected. | `FluxEngine.kt` 1125–1133 |
| L16 Tail splits may drop connections | A split range stops before its response ends, which may prevent that connection from being reused. | `FluxCore.kt` 503–558; `FluxEngine.kt` 612–617, 688 |

### 4C. Claims from the earlier audit

- Newer adaptive, range, tail and storage policies are disabled by default in the normal app path.
- One screenshot shows 73.927 s to reach eight workers and 93.589 s for the final 15%.
- One same-size pair shows 990.83 s for adaptive and 674.49 s for manual 16 workers. It was not a controlled benchmark.
- AUTO may be capped at eight even though a saved ceiling can be 16.
- Staged publication adds visible copy and hash time.
- Existing policy and simulator tests use synthetic input and do not prove real-server speed.

L12's 72 s replay is close to the recorded 73.927 s. Treat that as a clue, not proof: the recorded run may have used different code.

**Look beyond this list.** At least one full pass must search for limits that these leads miss.

## 5. The multi-agent argument

If you can run real sub-agents, use them for the specialist reviews. If not, perform each role yourself, in sequence. In that case, say in the final report that the roles were played by one AI and are **not independent reviews**.

### Roles

| Role | Focus |
|---|---|
| **A. Code Cartographer** | Actual production call graph, defaults, feature flags, dead code |
| **B. Network Engineer** | Probe, connections, HTTP/1.1 vs HTTP/2, reuse, timeouts, server behavior |
| **C. Scheduler Engineer** | Worker ramp, caps, range size, fairness, tail, learning |
| **D. Storage Engineer** | Buffers, locks, write path, flash pressure, space, copy, hash |
| **E. Long-Haul Engineer** | Everything that can stop, stall or restart a multi-hour 20–50 GB download |
| **F. Android Engineer** | Lifecycle, background limits, Doze, thermal, battery, storage APIs |
| **G. Measurement Scientist** | Whether counters, clocks and learning signals are trustworthy |
| **H. Red Team** | Tries to disprove every finding and break every solution |
| **I. Integrity Guardian** | Can veto anything that risks a corrupt or mixed-version file |
| **J. Chief Engineer** | Judges the arguments, resolves conflicts and sets the final ranking |

### Rounds

1. **Map.** A builds the verified call graph. Nobody argues before this is done.
2. **Claims.** B–G each review the relevant code and submit findings in this form: *claim → exact lines → mechanism → effect on a 20–50 GB file → confidence → what would prove it wrong*.
3. **Attack.** H challenges every finding. Is the code reachable? Is another layer already handling it? Is the effect meaningful at real speeds? Is there a simpler explanation?
4. **Defense.** The owner answers with new evidence, narrows the claim or withdraws it. Repeating a claim is not a defense.
5. **Solution contest.** For each surviving problem, at least two roles propose different solutions. H attacks both, and I checks file safety.
6. **Pre-mortem.** Assume the winning solutions shipped and a 50 GB download still failed or got slower. List the most likely reasons and fix the designs.
7. **Verdict.** J decides using evidence, not votes, and records any disagreement that remains.

Record the decisive claim, strongest objection, answer and verdict for each issue. Do not write theatrical dialogue. List rejected findings with the reason.

## 6. Line-by-line review

Read every production Kotlin file completely, plus the relevant manifest, Gradle files, workflows, tests and fixtures. Read in bounded chunks. If output is cut off, continue from the last confirmed line, and never treat omitted output as read.

Trace this path with real callers and actual arguments:

1. App entry, URL validation, queue and transfer start.
2. Settings, learned profile, worker limits and feature-flag defaults.
3. Probe, first useful byte, worker ramp and protocol choice.
4. Range assignment, fairness, range size, per-worker progress and tail splitting.
5. Retries, HTTP errors, server backoff, cancellation and network loss.
6. Connections, negotiated protocol, reuse and server behavior.
7. Buffers, bytes read vs committed vs discarded, write latency and storage pressure.
8. Resume and checkpoints, including bytes downloaded again.
9. Verification, hashing, copying, publication and total time.
10. Diagnostics and learning signals that influence the next download.

At each step, also follow the ownership and cleanup of calls, responses, sockets, buffers, ranges, worker slots, files, descriptors, temporary files, pending MediaStore rows, threads, executors, coroutines, callbacks, services and saved records. Do not call something a leak until you have followed its full path.

For large files, specifically check:

- `Int` overflow, and any percentage-based rule that behaves badly at 50 GB.
- Memory or bookkeeping that grows with file size or request count.
- Behavior during a 5-second, 60-second and 10-minute network loss.
- Switching between Wi-Fi and mobile data, screen off, rotation, app switching and process death.
- Low storage partway through, link expiry and server connection limits.
- How learning treats a multi-hour run in which network conditions changed.

For every relevant test, state its type (pure arithmetic, fake clock, local files, Robolectric, MockWebServer, device or end-to-end), what it actually asserts and what it cannot prove. Do not infer this from its name.

## 7. Time model

Build one clear model and use it to rank problems:

> total time = startup + ramp loss + (bytes ÷ steady speed) + request gaps + stalls and retries + expected restart loss + tail loss + finalization

- Calculate it for **20 GB and 50 GB** at **5, 10, 25 and 50 MB/s**.
- Show formulas and units, and state whether you use MB or MiB.
- Label every assumed value, such as round-trip time, failure chance or flash speed, and show a low and a high case.
- Show which problem dominates in each case. The biggest problem on fast Wi-Fi may differ from the one on slow mobile data.
- This is a model, not a measurement. Never present its output as an achieved speed.

## 8. Solutions

### Core solutions

For each confirmed or high-confidence problem, provide:

- One recommended solution and one real alternative, with the reason for the choice.
- Files, functions and exact intended behavior. Include pseudocode or a state diagram where it removes ambiguity.
- Why it should reduce time on 20–50 GB files.
- Effects on Auto, manual mode, retries, cancellation, resume, file safety, memory, battery and compatibility.
- Risks, dependencies and the condition for rolling it back.
- Tests to add, with exact assertions.
- Device or benchmark evidence needed before turning it on by default.
- Size of change (small, medium or large) and its place in the build order.

Prefer the smallest change that solves the problem. Do not enable an existing feature just because it exists or passes synthetic tests.

### Beyond current limits

Then evaluate these larger ideas. Give each a verdict: **build now, prototype, later or reject**.

1. Durable resume with a crash-safe journal, so no failure costs more than a small amount of data.
2. Range size based on time (for example, a target number of seconds per request) instead of file percentage, with small ranges only near the true end.
3. Fast ramp with quick rollback, periodic retesting on long downloads, and a justified Auto ceiling above 8.
4. Safe replacement of unusually slow connections. Account for the historical HTTP/2 watchdog cancellation regression.
5. Waiting for the network to return, instead of failing.
6. Refreshing an expired link and continuing only after confirming it is the same file.
7. Safe parallel downloads without a strong ETag, using `Last-Modified` only when HTTP rules make it a strong validator.
8. Writing directly to the final location, with no second copy and about half the space.
9. Faster verification. Note that SHA-256 needs bytes in order, so parallel ranges cannot simply be hashed as they arrive.
10. Larger write batches and less locking.
11. Reliable background transfers under current Android limits.
12. Several mirrors for one file, HTTP/3 through Cronet, and combined Wi-Fi and mobile data with the user's consent. Follow the evidence gates in `AGENTS.md`.

Do not propose bypassing server limits, ignoring `Retry-After`, disabling TLS checks or weakening file validation.

## 9. Benchmark plan: design only

Write a protocol that can be run later. It must include:

- The same device, file, server, network, storage path, OS and app version, with hotspot and browser-derived runs kept separate.
- Randomized or counterbalanced order, with cooling and connection-reset rules.
- A small-file screening stage first, so 20–50 GB runs are used only for the best candidates. State the data use, free space and approval required.
- Fixed 1, 2, 4, 8 and 16 workers, Auto and learned Auto.
- Sequential and simultaneous downloads as separate experiments.
- Transfer-only time and full end-to-end time.
- Time to probe completion, first useful byte, each worker milestone, 50%, 85%, 95% and completion.
- Per-worker speed, total useful speed, tail wait, retries, stalls, requests, discarded bytes, protocol and connection reuse.
- Write latency, free space, copy time, hash time, temperature and battery state.
- A forced-interruption test that measures how many bytes are downloaded again.
- Number of runs, exclusion rules, median, spread or confidence interval, and stopping rule.

List the instrumentation Flux lacks. Say which measurements must be added before each tuning change.

## 10. Evidence rules

- Cite the exact file and lines for every important code claim, and recheck citations before finishing.
- Label statements as **FACT, ARITHMETIC, INFERENCE, HYPOTHESIS, RECOMMENDATION** or **UNKNOWN**.
- If documents and code disagree, show the mismatch. Do not automatically trust either.
- A failure path in code is not proof that a failure happened.
- Synthetic tests are not evidence about real servers or phones.
- Reading every line does not mean every behavior has been proven.
- Never invent APIs, callers, test results, benchmarks, competitor internals or speed gains.
- Do not assume that one cause explains everything.

## 11. Final response

Save the full report as `docs/speed-audit/REPORT.md`. Then give one final response with:

1. **Answer in plain language.** What most limits 20–50 GB downloads, what to fix first, and whether there is evidence that Flux beats 1DM+.
2. **Ranked problems.** ID, title, severity, confidence, exact lines, reachability, evidence type and effect on large files.
3. **Argument record.** Decisive claim, strongest objection, answer and verdict for each main problem, plus rejected findings.
4. **Verified call graph.** Real defaults, active and dormant features, worker caps, transport, storage and publication.
5. **Time model.** 20 GB and 50 GB tables with assumptions.
6. **Solution matrix.** Recommendation, alternative, mechanism, risk, tests, evidence needed and rollback.
7. **Beyond-limits verdicts.**
8. **Build order.** Small, separately testable steps with dependencies. Put measurement and data-safety prerequisites first.
9. **Benchmark protocol.**
10. **Unknowns and completion status.** What was fully read, what was not, and what still needs a device, server or CI run.
11. **Next prompt.** A ready-to-paste implementation prompt for the first step only, with files, exact behavior, tests, acceptance criteria and rollback.

Before responding, confirm that every lead L1–L16 has a verdict, every main finding survived a real objection, every citation matches the current checkout, and nothing is described as tested, measured or faster unless it was.

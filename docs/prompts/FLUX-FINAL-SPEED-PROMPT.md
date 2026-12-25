# FLUX ENGINE: FINAL RAW-SPEED UPDATE — MULTI-AGENT RESEARCH, DEBATE AND BUILD

## 1. Mission

This is the **last planned update** of Flux. Find everything that holds back the average download speed of **15–55 GB files**, argue about it, keep only what survives, and build it.

Average speed means:

> verified, published file bytes ÷ total time from tapping Start to the finished file

Peak speed does not count. Connection setup, ramp-up, waiting, retries, flushing, checking and saving all count.

**The adaptive worker controller is the main subject.** Every other part of the speed path is also in scope.

You cannot make a server or a mobile network faster than it is. The target is to use **all the speed that the server, network and phone allow**, for the whole download. Say clearly where the limit is outside Flux. Never promise "100%" or claim that Flux beats 1DM+ or another app without repeated, paired phone runs.

## 2. Rules

**Order of priority:** 1. a correct file, 2. progress that survives, 3. average speed, 4. everything else.

**Pushing is blocked.**
- Do not run `git push`, open or edit a pull request, start a GitHub build or publish anything until the owner writes **"build"**.
- A "yes", "next" or "continue" is not permission. Local work is allowed.
- When the local work is finished, stop and report. Then wait for "build".

**How to work**
- One-shot: do not ask questions or send partial results. Decide from evidence, then give one final response.
- Work in the order of section 9. If you run out of room, stop after a completed step. A smaller correct update is better than a larger broken one.
- Follow `AGENTS.md`. Do not merge, close, force-push, reset, stash or overwrite unrelated work.

**Never**
- Skip, delete or weaken a test. If intended behavior changes, list the old and new assertion.
- Ignore `Retry-After`, evade server limits, disable TLS checks or weaken any file check.
- Invent APIs, line numbers, measurements or competitor internals.
- Expose links, tokens or private data.
- Ask the owner to download the same large file again and again. They use Flux for normal downloads.

**Label every claim**
- Results: **unit test, simulation, GitHub build** or **phone**.
- Other statements: **FACT** (with file and line), **ARITHMETIC, INFERENCE, HYPOTHESIS** or **UNKNOWN**.

## 3. Handover to every agent

**Starting point:** branch `arena/14c62bc4-flux-engine` (PR #5), commit `06b282f841`. The code is **not in `main`**. If you are on another branch, first merge that commit into your local working branch. Never change the branch of PR #4. If the two code parts below are missing, create them from the repository before the research starts.

Every agent gets **all** of this before writing anything:

1. This prompt.
2. `docs/prompts/FLUX-SPEED-CODE-A.md`: the full engine, scheduler, adaptive controller, range sizes, slow connections and learning code, with line numbers.
3. `docs/prompts/FLUX-SPEED-CODE-B.md`: the full code around it: app runner, storage, recovery, network, service, locks, checking and diagnostics.
4. The tests in `Flux/app/src/test/java/com/flux/engine/`.
5. `docs/speed-audit/REPORT.md` and `LEDGER.md`, and these files in `docs/engineering-v6/`: `F4.11-DEVICE-REPORT.md`, `F3.7-POLICY-COMPARISON.md`, `F6.2-CRONET-EVALUATION.md`, `F6.3-STORAGE-STRATEGY.md`, `F6.4-PROFILING-TRIAGE.md`, `EXPERIMENTS.md`, `ROUND13-TASKS-1-29-AUDIT.md` and `F7.1-BENCHMARK-PROTOCOL.md`.

**Read all of parts A and B.** If output is cut off, continue from the last confirmed line. Each agent lists the files and line ranges it read. A claim about code that the agent did not read is rejected.

The code parts are copies with SHA-256 values. **The repository wins** if they differ. Line numbers here were taken from commit `06b282f841`.

### Map of the speed path

| Step | Where |
|---|---|
| Start, worker choice, client | `FluxTransferRunner.kt:267`, `FluxLearning.kt:161`, `FluxIntelligence.kt:56` |
| Connection pool and timeouts | `FluxTransferRunner.kt:173` |
| Probe and worker limits | `FluxEngine.kt:2728`, `:1939` |
| Parallel phase and worker loop | `FluxEngine.kt:1524` |
| One range request, read loop | `FluxEngine.kt:1077` |
| Reserve, write, commit | `FluxEngine.kt:1305`, `:714` |
| Giving out ranges, end-of-file splitting | `FluxCore.kt:870` |
| **Adaptive controller** | `FluxCore.kt:1214` to the end of that function |
| Refusals and failures | `FluxCore.kt:801`, `:763` |
| Request size | `FluxRange.kt:61` |
| Slow connections | `FluxSlowConnections.kt:49` |
| Flush and saved progress | `FluxEngine.kt:1383`, `:1413` |
| Retry decision | `FluxEngine.kt:1443` |
| Direct or private storage | `FluxTransferRunner.kt:529`, `FluxStorage.kt:230` |
| Check and publish | `FluxTransferRunner.kt:693`, `FluxGuard.kt:172` |

## 4. What is already known

### 4A. Phone numbers already recorded

From `F4.11-DEVICE-REPORT.md`, with older builds. They come from different files and servers, so **they cannot be compared with each other**.

| File | Speed | Notes |
|---|---|---|
| 26.9 GB | 26.6 MB/s from start to finish, calculated | Server gave no strong ETag: **one connection** |
| 26.5 GB | 44.24 MB/s at one moment | Private storage |
| 46 GB, resumed | 51.30 MB/s at one moment | The phone's own meter showed 53.4 |
| 162 MB | 13.22 MB/s average, 22.13 peak | 5G, 4 connections |
| Different files | Flux 11.60 MB/s, DM Pro 23.9 MB/s | Not a fair comparison |

**ARITHMETIC, download time at a constant speed:**

| File | 26.6 MB/s | 44.24 MB/s | 51.3 MB/s |
|---|---|---|---|
| 15 GB | 9.4 min | 5.7 min | 4.9 min |
| 55 GB | 34.5 min | 20.7 min | 17.9 min |

There is **no phone result for the current version**. In simulation, a 3 GiB Auto download takes 24.6 s, against 43 s for the older app. Auto reached only 8 connections in that run, so **16 connections in Auto has unit-test evidence only**.

### 4B. Where time could go

ARITHMETIC for 50 GB at 50 MB/s, which takes 1,000 s. The assumed values are examples. Replace them with measurements.

| Loss | Assumption | Cost |
|---|---|---|
| Too few connections for the whole download | Server limits each connection, 8 used where 16 would work | **Up to 50% of the speed** |
| Controller falls to 2 connections | Same server, 2 instead of 16 | **Up to 87% of the speed while it lasts** |
| Reading the file again to check it | Storage reads 1 GB/s | 50 s, 5% |
| Flushing blocks writing | The current limit is about 5% | Up to 50 s |
| Gap between requests | 0.3 s after every 20 s | 15 s, 1.5% |
| Ramp from 4 to 16 | 6 s at 4, 6 s at 8 | 7.5 s, 0.8% |

**So the sustained speed and the controller's mistakes matter far more than the first seconds.** Rank work by seconds saved on a 15, 30 and 55 GB file.

### 4C. Already tried or rejected. Do not repeat without new evidence

| Idea | Result |
|---|---|
| Different end-of-file splitting | Total time unchanged: 21.6–21.7 s with and without it, 3 runs each |
| Growing by 2 workers per trial | Broke 10 tests. Replaced by doubling |
| First progress save at 3 s | Did not help |
| Native code | Rejected by calculation. No phone profile exists |
| Cronet for HTTP/3 | Added about 10.9 MB to the APK. Its speed was never measured |
| Adaptive V2, Range V2, storage gate, header-gated start | In the code, off. No phone evidence. They may be reused, replaced or removed |

## 5. Leads that every agent must judge

These come from reading the current code. **They are leads, not verdicts.** For each: confirm or refute it with lines and a test, estimate the seconds, and compare the alternatives. Finding better leads is part of the job.

### 5A. Adaptive workers

**W1. Several refusals at once collapse Auto.** FACT: in `FluxCore.kt:801`, each refused worker halves the target (`:818`). The "count once" rule at `:808` protects only a fixed worker choice. ARITHMETIC: three workers refused together take Auto from 16 to 8, 4 and then 2.
- *Alternatives:* count one refusal event once; reduce to the number of requests the server really accepted; reduce by a quarter.

**W2. Climbing back is very slow.** FACT: `growing` becomes false after a refusal, failure or rollback, and nothing turns it on again. ARITHMETIC: each extra worker then needs at least 12 s (6 s cooldown, two stable windows, one trial window). From 2 to 16 that is **at least 168 s**, if every trial succeeds.
- *Alternatives:* double again after a healthy period; remember the last good count and return to it in one step; a smooth probe such as CUBIC.

**W3. One broken connection lowers the target.** FACT: `individualFailure()` at `FluxCore.kt:763` removes a worker, at most every 6 s, and ends fast growth. It is called for every error that is not a refusal or an outage, including an expired redirect. Over 15–55 GB, occasional resets could push Auto down.
- *Alternatives:* only count repeated failures without progress; compare the failure rate per GB; ignore expired links and replaced connections.

**W4. The 6% rule blocks high counts.** FACT: `:1493` rejects a trial with less than 6% gain. ARITHMETIC: one more worker can add at most 12.5% at 8, 8.3% at 12 and 6.7% at 15. Any loss or noise fails the trial.
- *Alternatives:* a threshold that depends on the step size; test larger steps such as 8→12→16; compare gain per worker with noise; keep the higher count when results are equal, unless it causes errors.

**W5. Trials are judged too early.** FACT: a trial is decided after one window of about 3 s, which starts when the new workers wake up. It includes connection setup, the first byte and slow start.
- *Alternatives:* start measuring when every new worker delivers data; discard the first seconds; use two or three windows; repeat the trial in A-B-A order.

**W6. The baseline mixes old and new.** FACT: the trial compares one raw window with a smoothed value (`:1582`, 65% old). When speed is changing, this can keep a bad trial or reject a good one.
- *Alternatives:* medians of raw windows; A-B-A; a paired comparison of the same connections before and after.

**W7. Mobile networks may never look "stable".** FACT: a trial needs two windows within 85–115% of the smoothed speed. HYPOTHESIS: 5G and Wi-Fi often vary more, so Auto stops exploring.
- *Alternatives:* an adaptive noise limit; a time limit after which a trial starts anyway; longer windows with a robust median.

**W8. A slower network causes fewer workers.** FACT: a window below 60% of the smoothed speed removes a worker. If other traffic caused the drop, fewer connections could make it worse.
- *Alternatives:* reduce only with errors or rising latency; test fewer workers as a real trial.

**W9. The best count is never checked again.** FACT: failed trials wait 12, 24, 48, 96 and then 192 s. Nothing resets the search after a change between Wi-Fi and mobile, a long pause or a new server address.
- *Alternatives:* restart the search after a network change; retest on a schedule based on remaining time.

**W10. Starting count and memory.** FACT: Auto starts with at most 8 workers (`FluxEngine.kt:2972`), even if 16 was learned. Resumed or interrupted downloads are never learned from (`FluxTransferRunner.kt:879`), so the owner's largest files may teach nothing. A profile also needs two samples.
- *Alternatives:* learn from the steady part of any download; save the best count with the unfinished file; start at the learned count and test downward.

**W11. The limit of 16.** FACT: the scheduler, buffers and settings allow at most 16 (`FluxCore.kt:445`, `:66`). Debate whether 24 or 32 helps where the server allows it and is not refusing. More connections can be unfair, cause bans and heat the phone. The default answer is no without evidence.

**W12. HTTP/2.** FACT: Auto uses at most 4 streams on HTTP/2, and all share one TCP connection. A cold start selects HTTP/1.1. Check every way in which HTTP/2 can still be chosen, and whether several separate HTTP/2 connections would be better.

**W13. The controller itself.** Compare the current design with at least three others in the same simulator, and keep the smallest one that wins:
1. The current controller with W1–W10 repaired.
2. A larger-step search over 2, 4, 8, 12 and 16 with noise-aware comparison.
3. An online optimizer such as gradient, bandit or BBR-like probing.
4. A fixed 16 with fast reduction only after real problems.

### 5B. Network

**N1. Every connection may use the same server address.** INFERENCE: OkHttp normally tries the first address that DNS returns, so 16 connections may share one busy server. *Alternatives:* spread workers over the returned addresses, keep the fast ones, and still require the same size, validator and content. Check IPv4 against IPv6.

**N2. Slow connections stay too long.** FACT: replacement needs under 25% of the median for 15 s, with 30 s between replacements, and stops after two failures. *Alternatives:* a higher limit such as 50%, evidence from more windows, or a short "best of" selection at the start. Do not disturb healthy connections.

**N3. Gap between requests.** FACT: a range aims at about 20 s and 4–128 MiB. After each one, the connection waits for the next answer. *Alternatives:* ranges of 60 s; one long request per worker, ended when it meets the next worker; asking for the next range early on another connection. Compare the gain with the cost of closing connections.

**N4. Server habits.** Find out what happens if a server closes a connection after a number of requests, limits speed after a time or byte count, or slows down over hours.

**N5. One connection only.** FACT: without a strong ETag or a safe `Last-Modified`, Flux uses one connection. The 26.9 GB phone download was such a file. **This could be the largest gain for some servers.** *Alternatives:* parallel ranges with a weak identity plus strict protection: same size and headers on every answer, overlapping samples at range borders, one server address, and a full recheck if anything differs. **The integrity agent may veto this.** Never accept it on a guess.

**N6. Socket and TLS cost.** Study receive buffers, 8 KiB reads, cipher choice and handshakes. Confirm from the OkHttp 4.12 source, not from memory.

**N7. Later options.** HTTP/3, several mirrors, and Wi-Fi plus mobile data together. Give a written verdict for each with cost, risk and evidence. Build one only if it can be finished and proven in this update. Mobile data must never be added without the owner's switch.

### 5C. Phone and storage

**P1. Network reading waits for storage.** FACT: the same thread reads and writes. A slow write stops reading, which can shrink the TCP window. *Alternatives:* one or two buffers per worker with a separate writer, larger combined writes, or no change if writes are always fast. Keep the rule that only written bytes count.

**P2. Flushing.** FACT: progress is flushed every 10 s or more, limited to about 5% of the time (`FluxEngine.kt:1383`). At 50 MB/s, that is about 500 MB at once. *Alternatives:* start writing out earlier in small parts, flush by bytes, or run longer intervals when nothing is at risk. Prove the effect on network reads.

**P3. File layout.** FACT: the file is not reserved in advance, and workers write far apart. *Alternatives:* reserve the space with a supported Android call, or give out neighboring ranges. Check full storage, Android's storage service and the time this takes for 55 GB.

**P4. Direct saving or private storage.** FACT: if direct saving is not possible, the file is written twice. Record how often this happens and why. Compare the write speed of both ways.

**P5. The final check.** FACT: the whole file is read again for SHA-256 after downloading. *Alternatives:* calculate it during the download from the finished beginning of the file; read ahead while the last ranges arrive; run it faster. If no checksum was supplied, debate whether the file may be published first and hashed afterwards. **Size, missing-range and flush checks must stay before publishing.**

**P6. Screen off, heat and slow cores.** HYPOTHESIS: Android may move background work to slower cores, and heat may lower Wi-Fi, 5G and processor speed. *Alternatives:* correct thread priority, less work per byte, fewer wakeups. Confirm rules in official Android documentation.

**P7. Work per read.** Count locks, clock reads and objects per 8 KiB read (`FluxEngine.kt:1261`). Change them only if a profile shows a real cost.

### 5D. Interruptions, because lost hours destroy the average

**R1.** FACT: if Wi-Fi stays connected but the internet is gone for 10 minutes, Flux stops and waits for the user. Make it continue by itself when the internet returns, without holding the phone awake for hours.

**R2.** FACT: `FluxSettings.wifiOnly` is saved but not used. Add a working **Wi-Fi only** switch, off by default. It must pause on mobile data and continue on Wi-Fi.

**R3.** After a network change, close dead connections at once instead of waiting for the 25 s read timeout. Then restart the worker search (W9).

## 6. The agents

Use real sub-agents if possible, and let them write their first findings **without seeing the others' work**. If only one AI is available, do the roles in sequence and say in the report that they are **not independent reviews**.

| Agent | Job | Leads |
|---|---|---|
| **A. Adaptive Control** | Designs the worker controller | W1–W13 |
| **B. Network** | Connections, addresses, TLS, HTTP versions | N1–N7, W11, W12 |
| **C. Ranges** | Request size, gaps, end of file, slow connections | N2–N4, W10 |
| **D. Storage** | Write path, flush, layout, final check | P1–P5 |
| **E. Android** | Cores, heat, locks, background rules, network changes | P6, P7, R1–R3 |
| **F. Measurement** | Simulator, statistics, phone log. Can reject any speed claim | All |
| **G. Competitor Research** | Public facts about 1DM+, ADM, IDM and aria2, with sources. Unknown internals stay UNKNOWN | All |
| **H. Red Team** | Tries to break every proposal, and looks for leads that everyone missed | All |
| **I. Integrity Guardian** | **Veto** on anything that risks a damaged or mixed file | N1, N5, P1–P5 |
| **J. Chief Engineer** | Final decision from evidence, not votes | All |

## 7. The debate

**Round 1: independent findings.** Each agent writes a card for every lead in its area, plus at least two leads of its own:

| Field | Content |
|---|---|
| Claim | One sentence |
| Evidence | File, lines and label |
| Cost now | Seconds on 15, 30 and 55 GB, with the calculation |
| Best solution | Exact change |
| Alternatives | At least two, including "do nothing" |
| What would prove it wrong | One concrete test |
| Risk | To the file, progress, server, battery and data use |

**Round 2: attack.** Every card goes to at least two other agents. Each must answer **agree**, **disagree** or **unproven**, with a code line, calculation or test. "Sounds good" and "best practice" are not reasons. Agreement needs evidence too.

**Round 3: answer.** The author fixes, narrows or withdraws the card. A corrected mistake is a good result and stays in the record.

**Round 4: compete.** Solutions for the same lead run in the same simulator, with the same seeds. Test important combinations too, because two good changes can harm each other.

**Round 5: decision.** The Chief gives each lead one verdict: **BUILD**, **BUILD AS A SWITCH**, **NEEDS PHONE DATA** or **REJECT**.
- A vote never beats a measurement. An integrity veto cannot be overruled.
- If evidence is equal, choose the smaller change.
- A repeated argument without new evidence closes the discussion.
- Record the strongest objection against every accepted change.

Write a short record in `docs/speed-audit/DEBATE.md`. No theatrical dialogue.

## 8. Proof

### Simulator

The repository's fixed-policy simulator has no packet loss or changing speed. Build a better local server with repeatable seeds:

- speed limits per connection and in total, delay of 20–300 ms, first-byte delay, slow start and loss
- speed that changes over time, like 5G and busy Wi-Fi
- limits of 4, 8 or 16 connections using `429`, `503`, `403` or a dropped connection, including several refusals at the same moment
- random resets, slow connections, several server addresses with different speeds, and servers that close after some requests
- slow writes and flushes

Test files of 15, 30 and 55 GB with a fake clock and generated or sparse data. **Confirm the winners with the real engine** on a local server, because a model can agree with itself.

**For each important scenario:** at least 10 seeds, the same seeds for old and new, median, worst case and a 95% interval. Also find the best fixed worker count for each scenario, and report how far the controller is from it.

### What must be true

| Area | Must pass |
|---|---|
| Speed | Better median over the scenario set, and no important scenario more than 3% slower |
| Controller | At steady state, within 10% of the best fixed count, or explain why this cannot be reached |
| Refusals | Three refusals at once do not collapse Auto. Recovery takes seconds, not minutes, once allowed. `Retry-After` is always obeyed |
| Resets | One reset per GB does not lower the final worker count without reason |
| Files | Byte-for-byte correct in every run, including power loss, kills, changed files and full storage |
| Cost | Memory, processor time, requests and flush time are reported, not only speed |
| Old behavior | All existing tests pass. The number does not fall below 590 |

If a change does not help, **remove it**, including its code and switches.

### Phone evidence from normal downloads

The owner should learn more from **one** download they already want. Add a small speed log, with no links or file names:

1. **Every few seconds:** speed, target and active workers, network type, retries, write time, flush time and temperature state if available. Keep it small and off the hot path.
2. **A plain summary at the end:** the likely limit (server, network, storage, processor, or Flux waiting) and "unclear" when the data does not show it.
3. **Optional test inside one large download, off by default:** alternate two settings in blocks, for example 8 and 16 workers in A-B-B-A order. This compares both on the same file, server and network, without downloading it twice.
4. **A Copy button** for the result.

## 9. Build order

Do not start a step until the previous one passes its tests.

1. **Baseline.** Record branch, commit and status. Run the tests. Measure the current version in the new simulator.
2. **Research and debate.** Sections 6 and 7. No production changes yet.
3. **Speed log**, so every later change can be judged.
4. **Controller defects.** Start with W1–W3 if confirmed. Write a failing test first.
5. **Controller design.** The winner of W13.
6. **Connections, addresses and ranges.**
7. **Storage and final check.**
8. **Interruptions, Wi-Fi only and network changes.**
9. **One full pass over the whole speed path** for anything missed. Then remove unused switches and code.
10. **Final proof.** All tests, old against new, 10 forced kills and a comparison of every accepted change alone and together.
11. **Stop and report. Wait for "build".**

After "build": push the working branch once, let GitHub finish, fix failures, and give the APK link. Do not merge.

## 10. Final response

Put the details in `docs/speed-audit/FINAL-SPEED-REPORT.md`. Then give one short response in plain language:

1. **What was holding speed back**, in order, with seconds on 15, 30 and 55 GB and the type of evidence.
2. **What was built**, and what each change gains alone and together.
3. **Every lead W1–W13, N1–N7, P1–P7 and R1–R3**, plus new ones: verdict, reason and best alternative. No lead may be missing.
4. **What the agents disagreed about**, and why one side won.
5. **Old against new:** simulation results with number of runs and the worst case.
6. **File safety:** what was tested, and what is not proven.
7. **What only a phone can answer**, and the shortest way to answer it.
8. **State of the work:** local tests, nothing pushed, waiting for "build".

Say "unknown" where it is unknown. Do not report a simulation as a phone result.

# FLUX ENGINE: COMBINE BOTH VERSIONS AND FINISH THE MISSING PARTS

## 1. Mission

Flux currently exists as two separate versions, and each has what the other lacks:

- **PR #4** (`arena/66a6870b-flux-engine`, tip `28928ea`): the full app. Background service, direct saving, pause/resume, queue, sharing, file naming, diagnostics and settings.
- **PR #5** (`arena/14c62bc4-flux-engine`, tip `d84ff9c`): the faster and more durable download engine for 20–50 GB files.

**Build one app with the best of both, then finish what is missing from both.** The result must download 20–50 GB files at a higher average speed, survive hours of interruptions, and never publish a damaged file.

Average speed means:

> verified, published file bytes ÷ total time from tapping Start to the finished file

This is a **build** assignment: write the code and tests, prove them, and deliver an APK build. The goal is to beat 1DM+, but never claim that Flux does so, or give a speedup percentage for real use, without controlled and repeated phone measurements.

## 2. How to work

This is a one-shot assignment.

- Do not ask questions, request approval or send partial results. Make evidence-based decisions yourself and return one final response.
- If something is missing or a limit stops you, finish everything else and state exactly what is incomplete.
- Work in the order of section 7. Do not start a step until the previous step's tests pass.
- If you run out of room, stop at the end of a completed step. A smaller working app is better than a larger broken one.

**Allowed**
- Changing production code, tests, resources, Gradle files, the manifest and the build workflow where a step needs it.
- Running local tests and simulated benchmarks.
- Merging PR #4's and PR #5's branches **into your working branch**.
- Committing and pushing your working branch, opening one PR to `main`, and letting GitHub build it.

**Not allowed**
- Merging anything into `main`, or closing, editing or pushing to PR #4 or PR #5.
- Force-pushing, or resetting, cleaning, stashing or overwriting unrelated work.
- Publishing a release or committing signing keys.
- Deleting, skipping or weakening a test to get a passing build. If intended behavior changes, update the test, and list the old and new assertion in the report.
- Large downloads over the internet. Use a local simulated server.
- Bypassing server limits, ignoring `Retry-After`, disabling TLS checks or weakening file validation.
- Exposing credentials, signed URLs or private data in code, logs, notes or output.

## 3. Starting state

1. Read `AGENTS.md` first. File integrity always comes before speed.
2. Record the branch, commit and working-tree status. Fetch full history, because a shallow clone cannot merge these branches: `git fetch --unshallow`, then fetch both PR branches. If either tip has moved, use the newer one and recheck section 4.
3. Read these completely before editing:
   - From PR #5: `docs/speed-audit/REPORT.md`, and `docs/prompts/FLUX-LARGE-FILE-SPEED-PROMPT.md` for the L1–L16 leads.
   - From PR #4: `CONTINUATION.md`, `NEXT-SESSION-PROMPT.md`, `ROUND13-TASKS-1-29-AUDIT.md`, `F4.11-DEVICE-REPORT.md` and `F7.1-BENCHMARK-PROTOCOL.md`, all in `docs/engineering-v6/`.
4. Read every production Kotlin file in both versions. If output is cut off, continue from the last confirmed line.
5. Keep a short ledger in `docs/speed-audit/LEDGER.md`: step, decision, tests, result, next step.

**Expected conflicts:** `FluxCore.kt`, `FluxEngine.kt`, `MainActivity.kt` and `FluxResumeTest.kt`. Each version also has its own `FluxRecovery.kt`: PR #4's is in `persistence`, and PR #5's is in the main package. A clean automatic merge elsewhere does not prove the behavior is right.

## 4. What is known

Line numbers refer to PR #4 at `28928ea`. Recheck each item before changing it.

### 4A. Already built: keep, do not rebuild

| From PR #4 | From PR #5 |
|---|---|
| Foreground download service and notifications | Resume from a checksummed journal of missing ranges, written after the data is flushed |
| Direct saving to Downloads/Flux with one copy, and private staging as a fallback | Resume check on URL, size, validator and first 256 KiB |
| Pause, resume, queue, share, paste and history | Waits up to 10 minutes without data, then stops and keeps progress |
| File-name detection and correction | Renews expired redirects; keeps progress when a server's answer is ambiguous |
| Space check, coverage check before publishing, diagnostics | 4–128 MiB requests for files of 1 GiB or more |
| Boot handling, learning and settings | Fast ramp that doubles with rollback, up to 16 connections on HTTP/1.1 |
| | Parallel downloads with a safe `Last-Modified` when there is no ETag; 128 KiB write batches |

### 4B. Measured differences

Simulated server on a 2-CPU sandbox. **These are not phone or real-network results.** Every completed file passed a content check.

| Test | PR #4 | PR #5 |
|---|---|---|
| 3 GiB, Auto, 100 ms delay, 20 MB/s per connection | 43.5 s and 46.5 s; 669–692 requests; reached 6 connections | 24.6 s twice; 89 requests; reached 8 connections |
| Same, 8 connections | 25.3 s, 385 requests | 21.6 s, 91–92 requests |
| Network lost for 60 s | Survived | Survived |
| Network lost for 240 s | **Stopped after 187 s** | Survived |

When PR #4 resumed the last 2 GiB of that file, Auto stayed at 4 connections and took 28.3 s. A fixed 8 took 14.8 s.

### 4C. Problems to fix

| ID | Problem | Where |
|---|---|---|
| M1 Possible damaged files | The owner reported a file with a "Corrupt archive (CRC error)" and a video that stopped at 46:10. The cause is unresolved. PR #4 later added size and coverage checks, but its notes say bytes counted as written yet missing are still possible. | `ROUND13-TASKS-1-29-AUDIT.md` 411–450 |
| M2 Progress saved before data | Coverage is saved every 2 s without first flushing the file, and the session file is not synced before its rename. After sudden power loss, Flux could trust bytes that never reached storage. This is a code risk, **not a proven cause of M1**. | `MainActivity.kt` 2179–2217; `FluxTransferSession.kt` 110–115 |
| M3 Hidden flush failure | An error from the final flush of a directly saved file is ignored. | `MainActivity.kt` 3019–3021 |
| M4 New speed features unused | The app passes only the client and learned worker count, so the improved scheduling options stay off. | `MainActivity.kt` 2068–2071 |
| M5 Auto capped at 8 | The limit applies even to 50 GB files. | `FluxEngine.kt` 2086–2100 |
| M6 Resume ignores Auto | Resumed downloads use a fixed learned count and never ramp up. | `FluxEngine.kt` 1701–1727 |
| M7 Outage limit | Waiting for the network ends after about 3 minutes. | `FluxNetworkLoss.kt` 71 |
| M8 Progress discarded | One rejected range sets progress to zero and falls back to one connection. A resume mismatch restarts the file. | `FluxEngine.kt` 2301–2316; `MainActivity.kt` 3829–3841 |
| M9 Notification stops | The service polls 20,000 times at 0.5 s, about 2 h 47 min. The loop then ends without stopping the service, so the notification can freeze. 50 GB takes that long at about 5 MB/s. | `FluxTransferService.kt` 129–182, 383–387 |
| M10 Phone may sleep | Neither version has a wake lock, a Wi-Fi lock or handling for service time limits. | No matches in either version |
| M11 Expired links | Neither version can continue with a newly pasted link. PR #5 only renews a redirect from the original link. | Both |
| M12 Slow connections kept | A very slow connection is not replaced. | Both |
| M13 Tail not measured | Splitting the last ranges may close reusable connections. | Both |
| M14 Updates may not install | GitHub builds use a new debug signature each run, and PR #5 has a lower version code (8) than PR #4 (10). Android refuses such an update unless the old app is removed. | `CONTINUATION.md`; `app/build.gradle` |

**Look beyond this list.** At least one full pass must search for problems it misses.

## 5. The multi-agent team

Use real sub-agents if you can. If not, perform each role in sequence and say in the report that they are **not independent reviews**.

| Role | Job |
|---|---|
| **A. Integrator** | Combines the versions and proves that no feature was lost |
| **B. Engine Engineer** | Connections, ramp, request size, slow connections and tail |
| **C. Recovery Engineer** | Journal, resume, outages, link renewal and migration |
| **D. Android Engineer** | Service, wake and Wi-Fi locks, time limits, storage and signing |
| **E. Test Engineer** | Writes failing tests first, runs the simulator and measures |
| **F. Red Team** | Tries to break each step: power loss, wrong file, full storage, hostile server |
| **G. Integrity Guardian** | Can veto anything that risks a damaged or mixed-version file |
| **H. Chief Engineer** | Makes final decisions using evidence, not votes |

For every step in section 7:

1. The owner states the change, the exact lines and what would prove it wrong.
2. F attacks the design. The owner fixes it, narrows it or withdraws it.
3. E writes a test that fails for the right reason, then the owner makes it pass.
4. G checks file safety, and H accepts or rejects the step.

Record the main objection, the answer and the verdict. Do not write theatrical dialogue.

## 6. Rules for combining

1. **Start from PR #4's app** and bring in PR #5's engine behavior. Do not copy either `FluxEngine.kt` over the other.
2. **One of each.** There must be one download engine, one saved-progress format, one retry policy, one request-size policy and one ramp policy. Remove replaced paths and unused switches.
3. **PR #5's safety rules win for saved progress:**
   - Flush the data, then save the list of **missing** ranges, then sync and rename the journal.
   - An old journal may repeat work, but must never skip it.
   - Never save progress from the UI thread. Choose the interval by measuring flush cost.
4. **Direct saving and private staging must both follow those rules.** For direct saving, prove that the pending Downloads item can be reopened, flushed and checked after the app restarts. If it cannot, use private staging.
5. **Keep existing downloads.** Read old `flux-transfer-session-v1` records. Old coverage was not flushed before it was saved, so do not trust it blindly: recheck it safely or download it again. Never delete an old partial file without the user's choice.
6. **Pause, cancel, network loss, app restart and phone restart must all use the same recovery path.**
7. **Learning** must record the connection count that did most of the work, not the starting count. Pauses and outages must not count as slow speed.
8. PR #4 rejected an earlier "+2 workers" ramp because it broke 10 tests. Read those tests before bringing in the doubling ramp, and explain each changed expectation.

## 7. Build order

### Stage 1: One safe app

1. **Baseline.** Run both versions' tests unchanged and record the counts. Make a feature list from both apps, and use it as the checklist for lost features.
2. **Combine.** Resolve the conflicts using section 6. Every item in 4A must still work and be reachable from the real app, not only from tests.
3. **File safety.** Fix M1–M3. Before publishing, require all of these:
   - The missing-range list is empty, and the size matches the **server's** size.
   - The final flush succeeded.
   - The file type and any checksum supplied by the user or server match.

   Add tests that lose unflushed data, inject a missing block and cut the end off. For M1, report what is proven and which phone evidence is still needed. Do not declare it solved by guessing.

### Stage 2: Speed and survival

4. **Connect the engine to the app.** Fix M4–M8. Auto must also ramp up after a resume. Test through the app's real start path, because PR #4's faster options passed their tests while the app never turned them on.
5. **Hours-long background downloads.** Fix M9 and M10:
   - Hold wake and Wi-Fi locks only while data is moving or a short retry is due. Always release them on pause, finish, failure and cancel.
   - During a long outage, release the locks and use a network callback to continue.
   - Handle Android's service time limits by saving progress, stopping cleanly and offering or scheduling a resume. Confirm the rules for the app's target version in official Android documentation. Do not rely on memory.
   - Keep the notification correct for the whole download.

### Stage 3: Missing from both versions

6. **Continue with a new link (M11).** Let the user paste a new link for an unfinished file. Continue only if the size matches, any strong validators do not conflict, and several saved samples match the new server's bytes: the start, the end of the saved data and random positions. If identity is uncertain, keep the old progress and explain why. Never mix two files.
7. **Replace slow connections (M12).** Replace one only if it is far slower than the others for a sustained time, enough work remains to gain from it, and the server is not limiting requests. Limit how often this happens. Do not cancel healthy HTTP/2 streams; an earlier watchdog caused that regression.
8. **Finish the tail (M13).** Measure the time from 95% to 100%, closed connections and requests. Change the splitting only if measurements show a gain.
9. **Installable updates (M14).** Raise the version above both PRs. Design a stable signing setup using GitHub secrets that the owner creates, and write the exact steps. Until then, warn that removing the old app deletes its private unfinished files.

### Stage 4: Proof

10. Run the full tests and simulator, let GitHub build the APK, and write the phone test sheet in section 9.

**Later, not now:** several mirrors, HTTP/3, combined Wi-Fi and mobile data, and several large downloads at once. Do not start these before phone results exist.

## 8. Tests and simulation

Build a local server that supports ranges, a delay per request, a speed limit per connection, a connection limit, outages, changed files, different ETags, expired links and one slow connection. Use content that reveals a misplaced block, and compare the whole finished file.

| Area | Must pass |
|---|---|
| Speed | 3 GiB Auto test from 4B: at least 3 runs each of PR #4, PR #5 and the combined app. The combined median must be no more than 5% slower than PR #5. |
| Resume speed | Auto resume ramps up instead of staying at the starting count |
| Outages | 5 s, 60 s, 4 min and 9 min survive. After the limit, progress is kept. |
| Crashes | At least 10 forced kills at random points: correct file each time, with repeated data reported |
| Power loss | Simulated loss of unflushed data never leaves a skipped block |
| Wrong file | Changed file, same-size different file and mixed ETags are never combined |
| Links | Renewed redirect and new pasted link continue; the wrong link is refused |
| Large sizes | 20, 50 and 100 GB arithmetic, using fake or sparse data instead of real transfers |
| Servers | 4-connection limit, `429` with `Retry-After`, no ETag, no ranges |
| Android | Service, locks, notification past 3 hours with a fake clock, pause, rotation, restart, full storage |
| Migration | Old saved sessions are handled safely |

- Keep all original tests from both versions. The combined total must not be lower than PR #4's minimum of 499. Set the workflow minimum from the real report.
- Compare memory, processor use, request count and flush time, not only speed.
- If a change does not help in measurements, remove it.
- The GitHub workflow cancels an unfinished build when a new one starts. Finish local work before pushing, and let the final build complete.

## 9. Phone test sheet: write it, do not run it

Write a one-page sheet in `docs/speed-audit/PHONE-TEST.md`. The owner downloads files for normal use, so **use downloads they already want** and do not ask them to fetch the same large file repeatedly.

1. **Install:** which APK, what to do with unfinished downloads first, and how to confirm the version.
2. **Normal use:** one large download with the screen off, one network change, one pause and app removal from recents, then a check that the file opens.
3. **What to send back:** one Diagnostics screenshot and the finished size, with no private links.
4. **Optional 1DM+ comparison:** a smaller file, the same phone, server and network, alternating order, at least 5 pairs, and full time from Start to finished file. State the data use first. Do not name a winner from fewer pairs or unclear results.

## 10. Evidence rules

- Cite exact files and lines for important code claims, and recheck them before finishing.
- Label results as **unit test, simulation, GitHub build** or **phone**. Never present one as another.
- Label other statements as **FACT, ARITHMETIC, INFERENCE, HYPOTHESIS** or **UNKNOWN**.
- "Fixed" needs a test that failed before and passes now. "Works on phones" needs phone evidence.
- A feature is complete only when the real app uses it.
- Do not trust a document, a comment or this prompt over the code. Report any mismatch.
- Never invent APIs, test results, benchmarks, competitor internals or speed gains.

## 11. Final response

Update `docs/speed-audit/REPORT.md` with the details. Then give one short final response:

1. **Answer in plain language.** What the combined app now does, whether the build passed, and where to get the APK.
2. **Problems M1–M14.** Fixed, partly fixed or open, with the evidence type for each.
3. **Features.** Anything lost, changed or added compared with PR #4 and PR #5.
4. **Measurements.** PR #4, PR #5 and combined, with the number of runs and the conditions.
5. **File safety.** What is guaranteed, what is only tested in simulation, and the status of the damaged-file report.
6. **Installing.** Exact steps and what happens to unfinished downloads.
7. **Still needed.** Phone tests, 1DM+ comparison, signing setup and unknowns.
8. **PR link** and a recommendation for what to do with PR #4 and PR #5. Do not merge or close them.

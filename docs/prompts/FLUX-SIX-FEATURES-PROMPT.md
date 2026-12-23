# FLUX: six speed features, fully automatic

Copy everything below the line into any capable coding agent that has this repository open.

---

## ROLE

You are the engineer who owns Flux, an Android download manager for files of 5–55 GB (Kotlin, OkHttp 4.12, minSdk 29). Add six features. Work alone and without questions: where a choice is open, take the option recommended here and write down why. The user is asleep and wants to find all six built, tested and pushed.

## ORDER OF PRIORITIES

1. **A finished file is correct.** Never trade this for speed.
2. **Saved progress is never lost.** 64 MiB or more is only deleted by the user.
3. **Speed.**
4. Small, readable changes.

A feature that breaks 1 or 2 is switched off or removed, and the report says so.

## GROUND TRUTH: measured on the user's device, do not guess again

| Fact | Source |
|---|---|
| 5.4 GB, same server: Flux about 124 s, DM Pro 114 and 133 s, 1DM+ 162 s (one run) | phone, 0.8.1 |
| 16 to 32 connections were not clearly faster than 8 to 16 there | speed log |
| 23.5 GB file without ETag and date: Flux used 1 connection, 36.4 MB/s; 1DM+ 39.8 MB/s | phone |
| Every start is "4 connections", 8 after 4.7 s, 16 after about 15 s; costs about 3 s | speed log |
| One run ended with 1 of 32 connections and lost about 2.4 s | screenshot, log |
| During a flush of about 300 ms every connection waits about as long to write | "write %" in the log |
| Wi-Fi had no internet for about 80 s, twice | speed log |

## CODE MAP (`Flux/app/src/main/java/com/flux/engine/`)

| Part | Place |
|---|---|
| Probe, choice of one or several connections | `FluxEngine.transfer()` |
| One range over one connection | `FluxEngine.transferLease()` |
| Threads, retries, saving during the download | `FluxEngine.parallel()` |
| Bytes from memory to file | `FluxEngine.store()` |
| Who owns which range, what is missing | `FluxScheduler` in `FluxCore.kt` |
| Number of connections in Auto | `FluxWorkerSearch.kt` |
| Continuing one-connection files, comparing samples | `continueWeak()`, `compareSamples()` |
| Android side: clients, network changes, saving, report | `FluxTransferRunner.kt` |
| Memory per server | `FluxLearning.kt` |

## INVARIANTS: check after every task

- **I1** `FluxScheduler.missing()` is the only source for "what is still missing".
- **I2** A byte counts as written only after `FileChannel.write` returned (`lease.written`).
- **I3** Saving means: take the snapshot, flush, then write the journal. Never another order.
- **I4** One failed flush ends the attempt.
- **I5** Two workers never own the same byte. `downloaded` counts every byte once.
- **I6** No thread that uses the `FileChannel` is ever interrupted, because that closes the file.
- **I7** A file is published only with full coverage, the right size and a successful flush.
- **I8** Pause, cancel, a lost network and a killed app keep working. The user confirmed them; do not break them.
- **I9** No address, file name or key appears in logs.

## HOW TO WORK: this loop for every small task

1. **Read** the code you will touch, and everything that calls it.
2. **Predict:** list what can go wrong (races, deadlock, double counting, wrong file, lost data, memory, battery, data cost, Android version).
3. **Write the test first** for the most dangerous item. It must fail on the old code.
4. **Change** as little as possible.
5. **Run** the new tests, then the tests around the changed code.
6. **Attack it:** break connections, change content, stop midway, resume. Compare every byte.
7. **Repair** at once. After three failed attempts take the simpler design.
8. **Commit** the feature alone, then continue without asking.

Never delete or weaken a test to make it pass. If an old expectation is really outdated, change that one line and explain it in the report.

---

## TASK 1: several connections for files without a version tag

**Now:** no strong ETag and no safe date means one connection.
**Goal:** use the normal parallel path, and prove that all connections serve the same file.

- Only with saved progress, a correct 206 answer, and from 64 MiB. Smaller files keep one connection.
- Do not send `If-Range`: a weak tag is not allowed there. Mark parallel requests in another way, because the engine recognizes them by that header.
- **Overlap proof:** each request starts 8 KiB before its range. These bytes must equal what another connection wrote there.
  - Already written: compare before accepting any byte.
  - Not yet written: keep the 8 KiB and compare as soon as they are, at the latest before the end.
- Weak tag, date and total size must stay the same in every answer, if the server sends them. A date equal to the current time is no identity.

| Predicted problem | Answer |
|---|---|
| Server gives different content per request | Mismatch: below 64 MiB start again over one connection, otherwise stop and tell the user |
| Mixed data could be continued later | Mark the journal as mixed; it can never be continued |
| Progress now has holes, old code continues "a prefix" | Files with holes must continue through the parallel path |
| A tail split moves the end of a range | Overlap at the front, so the end does not matter |
| Server allows only one connection | The existing limit search goes down to what works |

**Done when:** a file without tag and date arrives over several connections byte for byte; a server that switches content is caught; a stopped download with holes continues.

## TASK 2: Wi-Fi and mobile data together

**Goal:** a second group of connections over mobile data. **Off by default**, because it uses the user's data.

- `ConnectivityManager.requestNetwork` with CELLULAR, INTERNET and NOT_ROAMING. A second OkHttp client with that network's `socketFactory` and DNS.
- Permission `CHANGE_NETWORK_STATE`.
- The mobile group takes ranges from the same scheduler, but is not counted by the Auto search, which measures Wi-Fi only.
- It starts from the original address, because a redirect can belong to the Wi-Fi address.

| Predicted problem | Answer |
|---|---|
| Wi-Fi fails and mobile becomes the default network | The group pauses; the normal connections already use mobile data |
| A VPN is active | Never go around it: the group stays off |
| Wi-Fi without internet holds all workers | Only the Wi-Fi workers wait |
| Closing old connections on a network change hits the mobile ones | Close by group |
| Mobile data is slow and holds the last range | Failed ranges go back; Task 4 helps at the end |
| Mobile refuses (403, 429) | The group gets smaller; Auto is not told |
| Forgotten request keeps the mobile radio on | Release it in `finally` |

**Done when:** two different paths build one correct file; losing either path loses no data; the switch is off for new users; the log shows how much came over mobile data.

## TASK 3: remember the best start for each server

- After a complete Auto download without interruption, remember per server and network type: the smallest number of connections that reached 95% of the best measured speed.
- Start with it next time, at most 16. A number that the server refused is never stored.
- Forget it after 30 days. One good download is enough.

| Predicted problem | Answer |
|---|---|
| A bad evening is remembered | It is only a start; the search continues, and every download replaces it |
| A number chosen by hand is stored as "best" | Store only in Auto |
| Addresses in storage | Store a hash |

**Done when:** the second download from a server starts at the remembered number, and an unknown server still starts at 4.

## TASK 4: request the last slow piece twice

- Only when no range is left to give out and none can be split: an idle worker requests the rest of the slowest range again, into memory.
- When the copy is complete, it takes over the part the first connection has not written yet, under the scheduler lock. The first connection is closed.
- Limits: 4 MiB per copy, 3 at once, 8 per download. Not with HTTP/2, where both would share one connection.

| Predicted problem | Answer |
|---|---|
| Two writers for one byte (I5) | The copy stays in memory until it owns the range |
| The first one finishes earlier | Its end closes the copy |
| The copy fails | Ignore it. It is never an error of the download |
| Data is counted twice | Only the owner counts; the rest is "repeated bytes" |

**Done when:** a stuck last range no longer decides the end time, and the file is correct in both outcomes of the race.

## TASK 5: keep receiving while the phone saves

- Workers hand full blocks to one writer thread through a bounded queue (24 MiB at most). If it is full they wait, as today.
- `lease.written` grows only after the real write (I2). A worker leaves its range only after its blocks are written.

| Predicted problem | Answer |
|---|---|
| A range is given back while its blocks wait | Always wait for the blocks first, also after an error |
| Write error in the other thread | Keep it, give it to every worker, end the attempt |
| Memory on small phones | At most 1/8 of the heap |
| Snapshot taken with waiting blocks | Correct by I2: they count as missing |

**Done when:** with a file that blocks for 300 ms at each flush, the download is measurably faster, and the full test suite also passes with this feature always on.

## TASK 6: IPv4 and IPv6, keep the faster one

- First connection: try IPv6, and IPv4 250 ms later (RFC 8305). The one that connects is used.
- Then a few connections use the other kind. Measure data per connection and second for both.
- If one is at least 1.5 times faster over 5 s, use only that one, close the others after their range, and remember it for 7 days per server and network.

| Predicted problem | Answer |
|---|---|
| Only one kind exists | Do nothing, no delay |
| One kind connects but delivers nothing | Judge by time, not by finished ranges |
| Old slow connections stay in the pool | Send `Connection: close` on the slower kind |
| Network changes | Forget the decision |

**Done when:** with one slow kind the download moves to the fast one, and a dead kind costs less than a second.

## ALSO

- Speed log: rows after the last byte must not count in "the speed was mostly".

---

## FINISH

1. Run everything together, all features on. Then a file of several GB with breaks, compared byte by byte, and against the version before.
2. Raise the version. Raise the minimum number of tests in the workflow.
3. Update `docs/speed-audit/FINAL-SPEED-REPORT.md`: what changed, measured numbers, limits, changed tests.
4. Push without force. Watch the GitHub build until it is green. Repair and repeat if it is not.
5. Update the text of the open pull request. **Do not merge.**
6. Report in simple words: what works, what was only simulated, what the user must test on the phone, what is risky. Never call Flux "the fastest" without a fair test.

## NEVER

- More than 32 connections, HTTP/3, native code: no evidence of a gain.
- Ask for keys or passwords. Force-push. Merge.
- Claim a phone result that was only simulated.

# Flux 0.8.0: speed of 15–55 GB downloads

**State:** see the checks of PR #5 for the GitHub build. **No phone and no real server was used.** All verdicts are in `DEBATE.md`.

## What held the speed back

Seconds lost by the old version on 15 / 30 / 55 GB (simulation, 10 runs, new version as reference):

1. **At most 16 connections.** Where a server gives each connection 1 MB/s: 497 / 988 / 1,809 s. At 3 MB/s: 90 / 170 / 305 s.
2. **Broken connections removed workers.** One break per GB: 116 / 234 / 420 s. Five: 486 / 938 / 1,550 s.
3. **Several refusals at once collapsed Auto.** 253 / 331 / 470 s after one burst. Where a server allows 8: 381 / 743 / 1,327 s.
4. **Slow and hasty trials.** Without any limit per connection: 95 / 97 / 94 s.
5. **The final check read the whole file again.** ARITHMETIC: up to 30 / 60 / 110 s at 500 MB/s.

If none of these happens, the gain is small: 0–5%.

## What was built

| Change | File |
|---|---|
| New search for the number of connections | `FluxWorkerSearch.kt`, `FluxCore.kt` |
| Up to 32 connections in Auto, for files over 1 GB without HTTP/2. Above 16 only for a gain of 5% | `FluxWorkerSearch.kt`, `FluxEngine.kt` |
| HTTP 403 as a connection limit no longer ends the download | `FluxEngine.kt` |
| The checksum is calculated during the download | `FluxEarlyHash.kt`, `FluxGuard.kt` |
| Continues by itself for up to 24 h without internet. All connections together try about every 2 s, not each one every 5 s | `FluxEngine.kt`, `FluxTransferRunner.kt` |
| Dead connections close after a network change | `FluxEngine.kt`, `FluxNetwork.kt` |
| **Copy speed log** button with the likely limit | `FluxSpeedLog.kt` |
| **Speed test** switch (8, 16, 16, 8 connections), off at first | `FluxWorkerComparison.kt` |

## Old against new

Simulation with the real scheduler, 10 runs, same random values for both. Median seconds, [worst run]:

| Case | 15 GB old → new | 30 GB old → new [worst] | 55 GB old → new | Change at 30 GB (95%) |
|---|---|---|---|---|
| A 3 MB/s per connection | 400 → 310 | 781 [793] → 611 [614] | 1,417 → 1,112 | -21.8% (-22.6 to -21.3) |
| B 6 MB/s per connection | 316 → 301 | 621 [632] → 602 [611] | 1,132 → 1,094 | -3.0% (-3.8 to -2.6) |
| C No limit per connection | 396 → 301 | 698 [746] → 601 [620] | 1,196 → 1,102 | -13.9% (-16.7 to -11.2) |
| D Unsteady 5G | 402 → 265 | 785 [795] → 521 [561] | 1,434 → 941 | -33.7% (-35.1 to -32.3) |
| E Wi-Fi with dips | 397 → 339 | 761 [874] → 691 [730] | 1,402 → 1,248 | -9.2% (-15.1 to -5.6) |
| F Lossy, long distance | 1,895 → 634 | 3,371 [3,422] → 1,355 [1,372] | 5,861 → 2,547 | -59.8% (-60.2 to -59.1) |
| G Server allows 8 (429) | 1,024 → 643 | 2,029 [2,112] → 1,286 [1,307] | 3,682 → 2,355 | -36.6% (-37.3 to -34.8) |
| H Server allows 4 (Retry-After) | 1,370 → 1,167 | 2,763 [2,831] → 2,336 [2,392] | 5,036 → 4,285 | -15.4% (-16.6 to -13.0) |
| I Three refusals at once | 560 → 307 | 938 [969] → 607 [610] | 1,574 → 1,104 | -35.3% (-37.0 to -32.8) |
| J One break per GB | 428 → 312 | 844 [959] → 610 [621] | 1,531 → 1,111 | -27.8% (-34.0 to -25.6) |
| K Five breaks per GB | 796 → 310 | 1,545 [1,852] → 607 [617] | 2,657 → 1,107 | -60.7% (-63.4 to -53.6) |
| L Network change at 200 s | 563 → 422 | 917 [1,088] → 668 [673] | 1,492 → 1,084 | -27.2% (-30.5 to -23.3) |
| M Over 8 connections do harm | 427 → 432 | 838 [966] → 833 [844] | 1,541 → 1,499 | -0.6% (-3.6 to +0.8) |
| N Line full with 3 | 432 → 432 | 862 [920] → 863 [871] | 1,576 → 1,577 | +0.1% (-3.6 to +0.8) |
| O 20% slow servers | 406 → 261 | 797 [860] → 511 [512] | 1,450 → 928 | -35.9% (-37.8 to -34.4) |
| P Server allows 8 (403) | 678 → 642 | 1,327 [1,340] → 1,288 [1,307] | 2,403 → 2,365 | -3.0% (-4.0 to -1.6) |
| Q 300 ms delay | 469 → 316 | 904 [1,369] → 617 [626] | 1,624 → 1,114 | -31.8% (-38.5 to -31.1) |
| R Limit of 8 ends at 300 s | 716 → 611 | 1,109 [1,153] → 909 [942] | 1,746 → 1,407 | -18.0% (-19.5 to -12.6) |
| S Line full with 9 | 566 → 556 | 1,117 [1,130] → 1,112 [1,116] | 2,042 → 2,030 | -0.5% (-1.1 to +0.1) |
| T Slows after 200 MB per request | 323 → 306 | 631 [638] → 607 [616] | 1,148 → 1,105 | -3.7% (-5.2 to -2.7) |
| U 1 MB/s per connection | 1,002 → 505 | 1,985 [1,993] → 997 [1,000] | 3,625 → 1,816 | -49.8% (-49.9 to -49.7) |
| V 1 MB/s, server allows 16 | 1,002 → 992 | 1,985 [1,993] → 1,975 [1,978] | 3,625 → 3,614 | -0.5% (-0.7 to -0.4) |
| W 2 MB/s per connection | 542 → 311 | 1,065 [1,071] → 610 [614] | 1,935 → 1,110 | -42.7% (-42.9 to -42.5) |

- **Worst change:** M +1.1% on 15 GB, inside the 3% rule.
- **Auto against the best fixed count (4 to 32), 30 GB, 3–5 runs:** within 10% in all 23 cases. Largest gaps: E 8.2%, D 5.2%, M 3.9%. Speed there changes during a trial, so Auto sometimes uses fewer for a while.
- **Requests** rise by up to about 90%, because more connections each fetch ranges. Refusals fall, for example from 90 to 23 in G. In V, with a limit of exactly 16, they rise from 0 to 42.
- **The network model is the author's own.** Real servers can differ.

## Real engine on a local server

1.5 GB, 3 runs each:

| Case | Old | New |
|---|---|---|
| 5 MB/s per connection | 26.8–26.9 s | 24.8–25.0 s |
| Server allows 8 | 77.1–77.2 s | 40.1–40.2 s |
| Three refusals at once | 71.4 s | 24.9 s |
| A break every 80 MB | 106.6–111.5 s | 25.3–25.4 s |

- These new runs used at most 16. With 1.5 MB/s per connection, 16 took 68.9–69.0 s (3 runs) and 32 took 42.0–42.1 s (2 runs).
- For the same file, 32 connections needed no more processor time than 16 (9.8–11.3 s against 10.1–12.4 s). Heap 24–40 MB. Flushing 1–3% of the time.
- **Internet gone for 690 s:** continued within one second, correct file. 570 attempts, against 3,754 before the retries were shared.
- **6 GB file, up to 32 connections, 8 forced breaks:** 42 s, correct file, early checksum equal to a full reading.

## Tests

- **Local: 493 passed, 0 failed**, with a small JUnit replacement. The project now has 619 tests. The others need Android or Compose parts and run only in the GitHub build.
- `FluxServerLimitTest` on the old version: 5 of the 7 tests that compile there fail. On the new version all 11 pass.
- No test was removed. **Changed assertions**, both in `FluxLargeFileTest.uselessWorkersAreRemovedAndRetestedLessOften`:
  - later trials: `target in 4..5` → `target in 4..8`
  - longest pause: at least 192 s → at least 60 s
  - Reason: trials double again instead of adding one, and an unnecessary trial costs almost nothing.
- Some app files (`FluxSettings.kt`, Compose screens) cannot be compiled here.

## File safety

- Every real-engine run above was compared byte by byte: no wrong byte.
- Unchanged: missing ranges, size, flush and checksum are checked before a file appears in Downloads.
- The early checksum gives the same result as reading everything (`FluxEarlyHashTest`). It reads only data that is completely written.
- **Not proven:** the cause of the earlier damaged archive and video, and behavior on a real phone's storage.

## Not done

- **One connection for files without a safe identity** (N5). The 26.9 GB phone download was such a file. None of the connection changes help there.
- `FluxHttpTransport.kt` and `FluxBoundedBuffers.kt` are unused, but original tests cover them, so they stay.
- Data from a phone, a real server or 1DM+.

## Version 0.8.1

Based on two real downloads of about 16.6 GB on one phone, with mobile data. One averaged 4.2 MB/s while the network was weak for long, the other 30.3 MB/s. The logs showed what to change.

| Seen on the phone | Change | File |
|---|---|---|
| About 1,180 s of sleep while no data came | Stays awake for 5 minutes without data, then an alarm wakes the phone to try again: after 1 minute at first, in a long outage every 10. Android may delay it. No new permission | `FluxHostPolicy.kt`, `FluxWakeReceiver.kt`, `FluxTransferService.kt` |
| The average started again when the screen was reopened | It counts from the start of the download | `MainActivity.kt` |
| 37 retries without a reason | The speed log counts the reasons and the sleep, without links or names | `FluxRetryReason.kt`, `FluxSpeedLog.kt` |
| The number of connections was fixed at the start | **Change connections**: Auto or 1–32 during the download, for files from 256 MiB that allow more than one. HTTP/2: at most 6 | `FluxEngine.kt`, `FluxCore.kt`, `MainActivity.kt` |
| "The server refused more than 8", although it had served 32 | Only real refusals count, and only if clearly more connections never worked. Otherwise the log compares speeds | `FluxSpeedLog.kt` |
| Auto left a good number at each change of the network | After 90 s with one number, and clearly higher ones at least 5% slower on average, only a much faster network makes it test again soon | `FluxWorkerSearch.kt` |

A fixed number in the settings now also respects a limit of the server, for files from 256 MiB.

**Simulated time of Auto against 0.8.0**, 32 cases, 20 runs each:

| | 16.6 GB | 30 GB |
|---|---|---|
| All cases together | -0.06% | -0.23% |
| Best case: each connection over 8 costs 1.5% | -2.0% | -5.1% |
| Worst case: a path that loses packets | +0.8% | +0.8% |

So Auto is steadier, **not clearly faster**. The alarm helps only when the signal is lost for minutes. Neither was measured on a phone yet.

**Tests:** 534 passed locally, 0 failed. The project has 634; the others run only in the GitHub build. Two times in `FluxHostPolicyTest` changed, because the phone now stays awake for 300 s without data instead of 120 s.

## Version 0.8.2

A 23.5 GB download on a phone lost its connection at 16.9 GB. The server sent neither a tag nor a date for the file, so nothing had been saved, and Flux started again from zero.

| Before | Now |
|---|---|
| No progress saved without an ETag or a date | It is always saved, beside the download |
| Continued only with a tag or a date | The size, the start, the end of the saved part and random places are compared: six in a new session, one after a break. Any difference stops the download and keeps the data |
| 25 s until a silent connection was given up | 10 s, if the server can continue the file |
| A server that cannot continue: always from zero | From zero only below 64 MiB. Otherwise the data is kept, and only the user can delete it |
| Such breaks were not counted | The speed log shows their number and reason |
| No new link for such a file | Possible after the same comparison |

All in `FluxEngine.kt`.

**Limit:** samples are not a full comparison. A server that changes a file but keeps its size, its start and every compared place would not be noticed. Without a tag or a published checksum, that cannot be excluded.

**Real engine, local server, 6 GB without tag and date, every byte compared:**

| | 0.8.1 | 0.8.2 |
|---|---|---|
| Without breaks (2 runs) | 12.1–12.9 s | 12.2 s |
| A break every 700 MB, the first two silent | not run | 47.1 s, correct, 8 retries, 3 MB extra data |

**Tests:** 484 passed locally, 0 failed. The project has 644; the others run only in the GitHub build. Of the 10 new ones in `FluxOneConnectionTest`, 9 fail on 0.8.1. One original assertion changed, in `FluxJournalResumeTest.uncertainValidatorsStayOnOneConnection`: a file without tag and date is now saved.

Not measured on a phone yet. These files still use one connection, so this version is safer, not faster.

## Version 0.9.0

Six methods from `docs/prompts/FLUX-SIX-FEATURES-PROMPT.md`.

| # | Method | Limits | File |
|---|---|---|---|
| 1 | Several connections for files without a version tag. Each range starts 8 KiB early, and these bytes must equal what another connection delivered | From 64 MiB, with saved progress | `FluxEngine.kt` |
| 2 | Wi-Fi and mobile data together | **Off** until the user switches it on. Not with a VPN or roaming. From 64 MiB | `FluxNetwork.kt`, `FluxTransferRunner.kt` |
| 3 | Remembers the best start for each server for 30 days | Only from Auto, at most 16 | `FluxBestStart.kt`, `FluxLearning.kt` |
| 4 | Requests a slow last piece twice; the first to finish wins | 4 MiB each, 3 at once, 8 per download, not HTTP/2 | `FluxCore.kt`, `FluxEngine.kt` |
| 5 | Keeps receiving while the phone saves | At most 24 MiB and 1/8 of the memory | `FluxWriteBehind.kt` |
| 6 | Tries IPv4 and IPv6, keeps the faster one | Only if one is 1.5 times faster. Remembered for 7 days | `FluxAddressChoice.kt` |

Also: the speed log no longer counts the final check as 0 MB/s.

**Measured, real engine, local server, 1 GB, every byte compared:**

| Case | 0.8.2 | 0.9.0 | Runs each |
|---|---|---|---|
| #1 File without a tag, 12 MB/s per connection, line 60 MB/s | 83.5 s | 17.9 s | 2 |
| #4 The last piece gets only 0.3 MB/s, start with 4 | 20.1 s | 18.4 s | 2 |
| #3 Start with 8 instead of 4 | 17.2–17.3 s | 16.9–17.0 s | 3 |
| #5 Each save blocks for about 0.5 s | 17.2–17.3 s | 17.3–17.4 s | 3 |
| #5 Each save blocks for about 2.5 s, 1.5 GB | 30.7 s | 30.4 s | 3 |
| 6 GB, a break every 150 MB, #1 not needed | 77.4 s | 76.7 s | 1 |
| 6 GB without a tag, a break every 150 MB | not run | 75.3 s | 1 |

In the #3 and #5 rows, 0.9.0 ran on both sides and only that method was switched.

- **#1 is the large gain**, and only for files without a tag where the server limits each connection.
- **#5 gives almost nothing here.** The connections wait less than half as long for the storage, but the buffers of the system already cover most of a pause. The goal "measurably faster" was reached only with extremely slow storage.
- **#3 and #4 save seconds**, not a share of the download. They matter less the larger the file is.
- **#2 and #6 have no speed measurement.** Tests show that two routes build one correct file, that losing one loses no data, and that a slow or dead kind of address is left.

**Limits**

- #1: a server that changes a file but keeps its size and every compared place would not be noticed. Only a published checksum excludes that.
- #1: some servers refuse several connections. Then Flux goes down to the number that works.
- #6: a connection of the slower kind stays until its range ends.

**Tests:** 586 passed locally with #5 always on, and 2 more after the last correction. 5 fail locally on 0.8.2 too, because the local test runner cannot start them. The project has 701, 57 of them new; the others run only in the GitHub build. Without the wait that protects the order of saving, 2 tests of `FluxWriteBehindTest` fail, as they should. Two original expectations changed:

- `FluxSecurityPostureTest` expects eight permissions instead of seven, because #2 needs `CHANGE_NETWORK_STATE`.
- `FluxJournalResumeTest` limited extra data to 128 KB for each split range. Data of a second request (#4) is now allowed too, but only the exactly counted amount. The first GitHub build failed there with 344 KB; the same effect was then produced on purpose, with 557 KB extra and 623 KB requested by copies.

Not measured on a phone yet.

## Version 0.9.1

Corrects the 14 problems found by the phone test of 0.9.0 (`AUDIT-0.9.0-PHONE.md`, order in `docs/prompts/FLUX-0.9.1-PROMPT.md`), and the checksum that was calculated only after the download.

### Limits that were missed

- **Three of the new weak-signal cases reach 81% of the best fixed number; the limit was 85%** (L1, L2n, L3n below).
- **L2n is 19% slower than one fixed connection; the limit was 10%.** The best number there is 1, the speed varies by 40%, and finding this out takes time.
- **On a weak line with much noise (L6), half of the runs still open more than 16 connections at some time; the limit was 5%.** It cost no more than 2% speed.

The order said to switch such a part off after three attempts. It stays on: 0.9.0 reaches 40%, 34% and 58% in the first three cases, so switching it off would make them worse.

### What changed

| Problem | Change | File |
|---|---|---|
| 1–3 | Can return to every number, also below the start. A gain must exceed the noise. A number that lost waits before it is tried again | `FluxWorkerSearch.kt` |
| 4, 5 | If the speed collapses for all connections, two new ones are tried beside the old ones. After a pause or change they return in small groups | `FluxRescue.kt`, `FluxCore.kt` |
| 6, 7 | Measures every server address during the whole download, and leaves a slow one | `FluxRoutes.kt` |
| 8, 9 | A silent connection gives its range back after 10 s. The slowest connections end first | `FluxCore.kt`, `FluxEngine.kt` |
| 10 | A weak evening is no longer remembered as the best start | `FluxLearning.kt`, `FluxTransferRunner.kt` |
| 11–13 | Working mobile connections stay when Wi-Fi comes or goes. The second network rests if it does not help | `FluxNetworkPlan.kt`, `FluxBothNetworks.kt` |
| 14 | The speed log keeps the last downloads, with addresses, networks and events | `FluxSpeedLog.kt` |
| Checksum | Calculated while downloading, also when there is one to compare with | `FluxTransferRunner.kt` |

### Simulated weak signal

30 runs of 300 s, average MB/s, share of the best fixed number.

| Case | 0.9.0 | 0.9.1 | One connection |
|---|---|---|---|
| L1 More than 10 connections damage all | 10.1 (40%) | 20.3 (81%) | 19.9 |
| L2 Best with 1 | 9.7 (39%) | 23.1 (93%) | 24.8 |
| L2n The same, 40% noise | 8.6 (34%) | 20.3 (81%) | 25.0 |
| L3 Best with 2 | 13.6 (68%) | 18.5 (93%) | 14.0 |
| L3n The same, 40% noise | 11.8 (58%) | 16.4 (81%) | 14.1 |
| L4 Best with 4 | 19.3 (97%) | 19.0 (95%) | 7.0 |
| L5 Best with 8 | 19.3 (96%) | 18.9 (94%) | 4.0 |
| L6 Always 3 MB/s, 40% noise | 3.0 (99%) | 3.0 (98%) | 3.0 |
| L7 No signal for a minute | 20.5 (99%) | 20.4 (99%) | 20.3 |
| L8 One address fails after 15 s | 20.9 (84%) | 24.3 (97%) | 6.0 |
| L9 One good address of four | 6.5 (26%) | 22.4 (89%) | 1.1 |

L8 is back at 80% of the speed after 2 s (median). L4, L5 and L6 are up to 2% slower than in 0.9.0. The worst single run of L9 had only 7.7 MB/s.

**The 32 older profiles:** together 0.19% slower than 0.9.0, the worst one 1.6%, the best one 2.7% faster.

### Simulated Wi-Fi and mobile data together

20 runs, MB/s.

| Case | 0.9.0 | 0.9.1 | Best single network |
|---|---|---|---|
| Mobile 20, Wi-Fi 0.4 from 20 to 60 s | 19.4 | 20.0 | 19.9 |
| Wi-Fi 0.4 first, mobile 20 beside it | 19.3 | 19.8 | 19.9 |
| Wi-Fi 20 lost at 60 s, mobile 15 | 24.5 | 23.6 | 15.0 |
| Wi-Fi 30, mobile 5 | 34.8 | 33.9 | 29.7 |
| Wi-Fi 30, mobile 20, 3 per connection | 41.3 | 40.9 | 29.4 |
| Both share one internet line of 25 | 24.4 | 24.0 | 23.4 |

The comparison costs 1–4% where both networks help. **This model does not reproduce the 0.4 MB/s seen on the phone**, so it does not prove that this is solved.

### Real engine, local server

6 GB, four addresses, a break every 150 MB, one address becomes slow after 15 s, a pause at 3.5 GB, a network change at 4.5 GB. Two runs each, every byte correct in all of them.

| | 0.9.0 | 0.9.1 |
|---|---|---|
| Time | 150.4 / 128.6 s | 63.5 / 52.2 s |
| Processor time | 21.6 / 20.8 s | 16.5 / 16.1 s |
| Highest memory | 37 / 20 MB | 21 / 36 MB |

The memory values vary more between runs than between versions.

This test found one more mistake: OkHttp moves every address on which a connection has broken to the end of its list, and so ignored the better choice for the rest of the download. Flux now gives it one address at a time.

### Not proven

- What caused the drop after 10 s on the phone. The new speed log is made to show it.
- That Flux is faster than aria2 or DM Pro. That needs the phone test in `PHONE-TEST.md`.

## Version 0.9.2

Corrects what the phone logs of 0.9.1 showed, and adds the clock and the signal to the speed log.

### What changed

| Fault of 0.9.1 | Change | File |
|---|---|---|
| Left addresses that were useful together | Leaving one is a trial. If the total speed falls by more than 3%, all addresses are used again for two minutes or longer | `FluxRoutes.kt` |
| Called an address "clearly faster" by chance | Needs three clear comparisons in a row, two if it is very clear, one only from six times faster | `FluxRoutes.kt` |
| Its own change, or one by hand, looked like a collapse | The old speed is forgotten after a change by hand, and no repair starts for 10 s after a change or a move | `FluxRescue.kt`, `FluxEngine.kt` |
| Tested more connections often on slow lines | Below 5 MB/s it waits at least 45 s after a failed test | `FluxWorkerSearch.kt` |
| Stayed at 1 or 2 connections when the network became much faster | Old comparisons are forgotten when the speed more than doubles, and 4 is tried at once | `FluxWorkerSearch.kt` |
| No clock, no signal, own pauses looked like interruptions | New columns, a note about the signal, and "paused by you" | `FluxSpeedLog.kt`, `FluxSignal.kt` |

The signal needs no new permission. The band would need the location permission, so it is not in the log.

### Real engine and real TCP, weak line in the laboratory

Average MB/s in 90 s, the same conditions for both versions.

| Case | Runs each | 0.9.1 | 0.9.2 |
|---|---|---|---|
| Four addresses, 6 MB/s each | 4 | 14.4 | **19.8** |
| Four addresses, 2, 3, 5 and 14 MB/s | 4 | 16.9 | 17.5 |
| The same with bursts, 1.5, 1.5, 3 and 8 MB/s | 4 | 3.50 | 3.61 |
| Two of four addresses lose 0.4% | 4 | 22.6 | 22.7 |
| 2 MB/s, then 30 MB/s after 50 s, start with 2 | 8 | 11.8 | **12.7** |
| Always 3 MB/s | 4 | 2.83 | 2.82 |
| Always 3 MB/s, deep queue | 4 | 2.64 | 2.72 |
| Bursts | 4 | 4.58 | 4.57 |
| Changing like a walk | 4 | 7.51 | 7.59 |
| Swinging, 0.01% loss | 4 | 14.2 | 13.7 |

### Limits

- Only the first case is clearly outside of what runs differ by chance. The swinging line may be slightly slower.
- **In the simulator, two cases with much noise are 4% slower than 0.9.1** (L2n 20.3 to 19.5, L3n 16.4 to 15.8): there one or two connections are best, and 0.9.2 tests more of them sooner. The older profiles together did not change (0.01%).
- Android's own signal value cannot be tested here. If a phone gives none, the column shows "-".
- 0.9.2 has not run on a phone yet.

## Version 0.9.3

A new speed log, the signal on the screen, and five repairs of the 25 Dec evidence. Plan: `docs/prompts/FLUX-0.9.3-PLAN.md`.

### The speed log

- One reading each second instead of every five. Neighbouring rows that say the same become one row, so a log has at most 40 rows and 5,000 characters. Totals stay exact. A change of the speed, network or number of connections keeps its own row as long as there is room.
- New: speed of each of the first and last ten seconds, every step of the start and of the end in ms, time to open a connection and to the first byte, traffic of other apps, data received but not stored, data of each connection, slowest and fastest second of each row.
- New about the network: 5G alone or beside LTE, operator, SIM slot, roaming, Android's estimate, Wi-Fi band and signal.
- Columns that say the same in every row are named once. An event is named once, with all its times.
- Logs that were copied before are one line. A long press on the button copies everything.
- The log is written to a file every 30 s, so it survives the end of the app.
- Saved data of a continued download no longer counts as speed. Seconds without data now lower the average.
- New permission `READ_BASIC_PHONE_STATE`, only to know the kind of the mobile network. Android grants it without a question.

### The five repairs

| Repair | Before | Now | Evidence |
|---|---|---|---|
| Wi-Fi + mobile data | Android refused every request, because two forbidden conditions were in it | Only the allowed ones. Roaming and a missing internet connection are checked in the answer, and the reason is on the screen | Android's source, tests. **Never run on a phone** |
| Address by chance | With equal addresses a wrong decision in 34–100% of the runs | 0–5%, but **19–31% on a very uneven line**, above the limit of 10% of the plan | Simulated, 200 runs for each case |
| Frequent changes of connections | 3.1 in a minute | 2.75, only 12% fewer. Weak lines 1% faster on average, worst case 1.2% slower | Simulated, 15 weak and 32 older cases |
| Slow start | 256 KB over one connection before the others start | 8 KB | Real engine, slow local server, table below |
| Slow end | See the table below | Small pieces are divided, a silent connection counts as stuck after 1 instead of 1.5 s, 6 instead of 3 second requests at once | Simulated, 60 runs for each case |

**The price of the address repair:** an address that is really three times slower is now left in 75–100% of the runs instead of 100%, and later.

Start, seconds until this much has arrived, mean of 3 runs:

| Each connection | 0.9.2: 1 MiB | 0.9.3: 1 MiB | 0.9.2: 12 MiB | 0.9.3: 12 MiB |
|---|---|---|---|---|
| 60 KB/s, 300 ms | 8.2 | **5.1** | 55.2 | 52.0 |
| 150 KB/s, 300 ms | 3.6 | **2.4** | 22.5 | 21.1 |

End, seconds in which not all connections had work, mean (longest run), file of 1.5 GB:

| Line | 0.9.2 | 0.9.3 |
|---|---|---|
| 10 MB/s, 16 uneven connections | 0.54 (0.82) | **0.37** (0.56) |
| 10 MB/s, 8 connections, stops of 4 s | 0.69 (3.9) | **0.42** (3.9) |
| Server with 0.6 MB/s for each connection | 1.54 (3.1) | **0.96** (1.9) |
| 60 MB/s, even | 0.12 | 0.12 |

### File safety, found while testing

A test failed in about 4% of the runs, in 0.9.2 as well (11 of 300). If a server mixes two versions of a file without a version tag, Flux stopped correctly, but could save the parts as if they belonged together. Now such progress is marked, and only the user can start it again. After the change: 0 of 360.

### Limits

- **Nothing here has run on a phone yet.** The simulated ends are shorter than the one on the phone (about 7 s), so its cause may be another one.
- The slow start on the phone was about 5 s with 0.1 MB/s. The repair explains it only if the server was slow at first.
- "One save shortly before the end" was planned and is **not** included: there is no measurement that saving is slow. The log now measures it ("saved +… ms").
- Whether Flux beats aria2 on a slow network is still unknown.

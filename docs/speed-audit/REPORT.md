# Flux 0.7.0: PR #4 and PR #5 combined

**Newer versions:** see `FINAL-SPEED-REPORT.md`.

One AI did the design, the build and the review. This is **not an independent review**. The work log is in `LEDGER.md`.

## Status

| Check | Type | Result |
|---|---|---|
| All tests | GitHub build | 590 passed, 0 failed, 0 skipped ([run](https://github.com/erenjeager79/Flux-engine/actions/runs/51289456170)) |
| APK build and inspection | GitHub build | Passed, with a **temporary signature** |
| Real phone, real servers, 1DM+ comparison | Phone | **NOT RUN** |

The GitHub tests use simulated Android (Robolectric), not a phone. The APK itself could not be downloaded or opened from the build machine used here.

## Problems M1–M14

Line numbers are for this version. "Simulation" means a local server on a 2-core machine.

| ID | Status | Evidence |
|---|---|---|
| M1 Damaged files | **One cause fixed.** PR #4 could count missing blocks as downloaded. Parallel downloads now need an empty missing list (`FluxEngine.kt:1859`) | `FluxFalseCoverageTest` fails on PR #4, passes now. **UNKNOWN** whether this caused the owner's damaged files |
| M2 Progress before data | Fixed. Snapshot, flush, save, sync, rename (`FluxEngine.kt:1413`) | Unit test with simulated power loss |
| M3 Hidden flush failure | Fixed. One failed flush ends the attempt (`FluxEngine.kt:1383`, `FluxTransferRunner.kt:693`) | Unit test |
| M4 Fast options unused | Fixed. The app starts the measured engine | Unit test, simulation |
| M5 Auto capped at 8 | Fixed. Up to 16 on HTTP/1.1 for files of 1 GiB or more | Unit test |
| M6 Resume ignored Auto | Fixed. 4 to 8 connections after about 6 s | Simulation, 3 runs |
| M7 Outage limit | Fixed. 10 minutes without data. No limit while Android reports no network | Simulation |
| M8 Progress discarded | Fixed | Unit test |
| M9 Notification stops | Fixed in code. No time limit (`FluxTransferService.kt:159`) | Service test with a clock that jumps 10 hours, simulated Android |
| M10 Phone may sleep | Fixed in code. Processor and Wi-Fi locks, `onTimeout` | Service test on simulated Android. Real battery and sleep behavior: **not tested** |
| M11 Expired links | Fixed. "New link" on an unfinished download | Unit test |
| M12 Slow connections | Fixed, with strict limits | Unit test, simulation |
| M13 End of file | Measured, no change needed | Simulation, 3 runs each |
| M14 Updates | **Partly.** Version 0.7.0 (code 11) is above both PRs. The owner must create the key: `SIGNING.md` | Version: built. Permanent key: not set up |

Also fixed: see "Problems found beyond M1–M14" in `LEDGER.md`.

## Simulated measurements

These show that the mechanisms work. **They do not predict phone speed.** Every finished file was compared byte for byte.

**3 GiB, Auto, 100 ms delay, 20 MB/s per connection, 3 runs each**

| | PR #4 | PR #5 | Combined |
|---|---|---|---|
| Time | 43.2–43.3 s | 24.6 s | 24.6–24.7 s |
| Requests | 668–670 | 89 | 89 |
| Most connections | 6 | 8 | 8 |
| Last 5% | 2.62–2.71 s | 1.53–1.57 s | 1.56–1.64 s |
| Processor time | 10.8–13.1 s | 9.4–12.3 s | 9.5–10.2 s |
| Peak memory | 102–109 MB | 94–98 MB | 96–102 MB |
| Flushing | not measured | not measured | 4 flushes, 235–453 ms in total |

The limit of 5% slower than PR #5 is met.

| Other scenario | Result |
|---|---|
| One connection at 300 KB/s, seven at 5 MB/s, 3 GiB, 3 runs each | Combined 83.9–84.0 s, PR #5 93.4 s |
| Different plan for the end of the file, 3 GiB, 8 connections, 3 runs each | 21.6–21.7 s with and without it. The last 5% took 1.52–1.56 s against 1.59–1.64 s |
| Resume of 2 GiB in Auto, 3 runs | 18.6, 18.9 and 21.7 s |
| Server allows 4 connections, 8 requested, 3 runs | Completed in 19.1–19.3 s |
| `429` with `Retry-After: 2` above 5 connections, 3 runs | Completed in 19.3–21.2 s. No request was sent early |
| Outage of 5, 60, 240 and 540 s, 1 run each | Completed |
| Outage of 660 s, 1 run | Stopped at the 10-minute limit, kept its progress, then continued |
| 10 forced kills after 4–13 s each, 8 GiB | Correct file. 2,650 MiB was downloaded twice, about 265 MiB per kill |

A forced kill can cost about the last 10 s of downloading. An earlier first save was tried, did not help and was removed.

## Changed assertions

No test was deleted or skipped. Every test from both versions is still present.

| Test | Old | New | Reason |
|---|---|---|---|
| `FluxJournalResumeTest.uncertainValidatorsStayOnOneConnection` (was in PR #5's `FluxResumeTest`) | Nothing is saved | A finished record exists if the server sent an ETag or date | Such files can now continue |
| `FluxRangeV2SchedulerTest.flagOffUsesLegacyChunkAndRecordsNoMetrics` | First request 8 MiB | 16 MiB | One request-size rule for files of 1 GiB or more |
| `FluxSecurityPostureTest.exactlyTheSix…`, now `exactlyTheSeven…` | Exactly six permissions | Exactly seven, with `WAKE_LOCK` | M10 requires it |
| `FluxSecurityPostureTest.noBroadStorageOrIntrusivePermissions` | `WAKE_LOCK` forbidden | Removed from the forbidden list | Same |

## Features

- **Kept from PR #4:** background service and notification, direct saving with private storage as a fallback, pause and resume, queue, sharing, pasting, history, file naming, space check, diagnostics, settings and learning.
- **Kept from PR #5:** safe resume, long outages, renewed redirects, large requests, fast ramp and up to 16 connections.
- **Added:** new link, slow-connection replacement, phone kept awake, server checksum, and "Unfinished downloads" with Continue, New link and Delete.
- **Changed:** "Stop" in the notification keeps the progress. After a phone restart, a notification offers to continue. It does not start alone.
- **Not continued:** unfinished files from PR #4's app. Their saved progress cannot be trusted. The file stays until the user deletes it.
- **Old experiment switches** remain in the code, off, because original tests use them.

## File safety

- **Enforced in code before a file appears in Downloads:** no missing range in parallel downloads, the stored size equals the server's size when it is known, the last flush succeeded, the file type fits, and any checksum from the user or server matches.
- **Not possible to guarantee:** a server that sends wrong bytes with the right size and no checksum.
- **Shown only in simulation:** power loss and forced kills.

## Still open

1. The signing key (`SIGNING.md`).
2. The phone test (`PHONE-TEST.md`): long downloads with the screen off, and files left unfinished in Downloads for more than 7 days.
3. Any comparison with 1DM+.
4. No Wi-Fi-only option. `FluxSettings.wifiOnly` is stored, but nothing uses it and no screen shows it. A download continues over mobile data if Wi-Fi drops.
5. If Wi-Fi stays connected but the internet is gone for more than 10 minutes, the download stops with its progress saved. It must then be continued by hand.

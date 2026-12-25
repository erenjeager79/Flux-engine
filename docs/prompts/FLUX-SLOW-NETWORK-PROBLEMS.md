> **Parked, 25 Dec.** Evidence is collected first. The current list is `docs/speed-audit/EVIDENCE.md`; its numbers count, not the ones here.

# Flux 0.9.2: problems on a slow network or a slow server

Copy from the line down. Fill in the tests at the end. **Audit the new test results first. Build only if the user writes "build".**

---

Proof: **P** seen on the phone, **S** shown by a test with Flux's real code, **C** certain from the code. Decimal MB/s.

## Slow server

| # | Problem | Proof |
|---|---|---|
| **1** | **Too few connections for smaller files.** Auto uses at most 4 below 64 MB and 8 below 1 GiB, whatever the server gives (`autoCap()` in `FluxEngine.kt`). With 0.3 MB/s for each connection, 8 reach 2.4; 16 would reach 4.8 and 32 would reach 9.6 | C S |
| **2** | **Slow start on an unknown server.** Auto starts with 4 and needs about 12 s to find the right number, 17 s when the speed varies much. In the first minute it reaches 8.1 of 9.6, or 6.4 when the speed varies much | S |

## Slow or weak network

| # | Problem | Proof |
|---|---|---|
| **3** | **Clearly slower than aria2 on weak 5G, cause unknown.** 24 Dec, 13:52–14:08, version 0.9.1: Flux 4.9 and 5.2, aria2 14.0. 0.9.2 has no phone test on a slow network yet | P |
| **4** | **Too many connections when one or two are best.** With a very uneven speed Flux reaches 19.5 where one connection reaches 25.0. 0.9.2 made this 4% worse than 0.9.1 (`FluxWorkerSearch.kt`) | S |
| **5** | **"Slow from the start" is not noticed.** `FluxRescue` starts only when the speed falls below half of the best of the last minute. `FluxSlowConnections` needs at least three connections to compare | C |
| **6** | **Long wait after a failed repair.** One connection is renewed. If that does not help, the next try comes after 30 s, then 60, 120 and 240 s | C |
| **7** | **Can stay too long on a slow server address.** With one good address of four, the worst of 30 runs of 0.9.1 reached 7.7, the average 22.4 | S |
| **8** | **A weak evening can teach a wrong start.** `rememberStart()` checks that the speed was steady, `learning.record()` does not. Two such downloads are enough for the next start number | C |
| **9** | **Wi-Fi and mobile data together can be very slow.** 0.4 on the phone with 0.9.0, never reproduced. On 24 Dec, 22:13, the box was ticked, but the result showed no mobile data and no reason | P |

## New: phone test of 0.9.2, 25 Dec, 01:37–01:52, one 1472.96 MB file on a Cloudflare `r2.dev` address

| Start | App | Network | Result |
|---|---|---|---|
| 01:37:12 | Flux | Wi-Fi, "with mobile data" ticked | whole file, 152 s, 9.7 MB/s |
| 01:40:07 | Flux | mobile, about -101 dBm | whole file, 161 s, 9.1 MB/s |
| about 01:48:09 | DM Pro, 16 connections | mobile | 420.2 MB in 70.95 s = 5.92 MB/s |
| 01:49:54 | Flux | mobile | ended after 10 s, not used |
| 01:50:39 | Flux | mobile, about -101 dBm | 431.9 MB on a stopwatch of 70.38 s = 6.14 MB/s |

**Flux and DM Pro were equal here** (stopwatches started by hand, one run each). Cloudflare writes that it may slow down `r2.dev` addresses, so this server can change its speed itself. The signal stayed between -99 and -104 dBm while the speed went from 32.1 to 1.3, so signal strength does not explain the drops.

| # | Problem | Proof |
|---|---|---|
| **12** | **Wi-Fi + mobile data can never start.** `FluxSecondNetwork.start()` asks for `NET_CAPABILITY_NOT_ROAMING`. Android forbids this in `requestNetwork()` and throws an error, from Android 10 to the newest source. Log at 01:37:13: "Android does not allow a second network". Repair: remove it from the request, and check it in `onCapabilitiesChanged()` together with `VALIDATED`. The rest of this function has then never run on a phone, so it needs a careful phone test. Probably also the reason for problem 9 | P C |
| **13** | **"Address is clearly faster" is mostly chance.** Six decisions; the speed was lower after every one, and Flux itself took four back as slower. Two got no result in the log: `judge()` gives up after 15 s if the left address still sends. Worst: 01:40:35, from about 18.6 to 6.7 MB/s. Test with the real class and four **equal** addresses: a wrong decision in 72–100% of the runs of 160 s. How much speed this costs is **not** proven: the test showed almost none | P C S |
| **14** | **The number of connections changes about every 13 s** (33 changes in 423 s, a few by hand), and the measurements contradict each other: 16 connections once had 32.1, later 6.2. On this line the speed moves too much for tests of a few seconds. Holding a good number longer must be tested against 0.9.2 before it is changed | P |
| **15** | **The first 5 s bring almost nothing:** 0.1 MB/s in all four downloads. The 5 GB server did not show this. Cause open: slow answers of the server, or Flux's own first steps. Diagnostics has a line "Start: probe, first data, 8 connections"; it must also be in the speed log | P |
| **16** | **Slow end.** On Wi-Fi the last 7 s had 1.8 MB/s, after 8–12 before | P |
| **17** | **"Likely limit" guesses.** Same file, same evening: once "each connection is slow, more helped", once "more did not help". If the speeds of one number differ this much, it must say "unclear" | P |
| **18** | The blue "Engine" line showed 8 workers while 12 of 12 ran. The log has no row for a change by hand. Time left was 898 s, about 400 s by the last rows | P C |

## Why the cause stays hidden

| # | Problem | Proof |
|---|---|---|
| **10** | **The log cannot show whether network, server or phone storage was slow.** It counts only stored data, in rows of 5 s | C |
| **11** | **Wrong speed, peak, time left and average, and gaps in the log.** All 16 are in `FLUX-0.9.3-PROMPT.md` | P C S |

## Checked, and not a problem

- On a line that always gives 3 MB/s to all connections together, the search for the right number costs nothing: 3.0 of 3.0.
- Auto uses HTTP/1.1 on a new server, so its connections are really separate.

## Limits for the repair

- A finished file stays correct, and saved progress is never lost.
- The speed on fast networks stays as it is: at most 1% slower than 0.9.2.
- Slow server, 500 MB file, 0.3 MB/s for each connection: at least 85% of 16 connections. If the server refuses, go down at once and do not insist.
- One connection is best, very uneven speed: at least 85% of one connection, and the older cases do not get slower.
- Do not claim a cause that the new logs do not show.

## Phone tests

One app at a time, same link, same place, one after another: **aria2, Flux, aria2, Flux.** On a slow line 60–90 s for each is enough.

| Clock | App and version | File size | Server | Network (5G, 4G, Wi-Fi) | dBm | MB received | Seconds |
|---|---|---|---|---|---|---|---|
| | | | | | | | |
| | | | | | | | |
| | | | | | | | |
| | | | | | | | |

After each Flux run: **Copy speed log** before closing the app, and paste it here.

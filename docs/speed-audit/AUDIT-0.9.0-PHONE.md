# Audit: Flux 0.9.0 on a weak mobile network, 24 Dec, 10:20–10:29

Sources: 15 screenshots, 4 copies of the speed log, the code of `23ae16d`, the source of aria2, and a simulation with the real classes of Flux (`simulator/Audit090.kt.txt`, `Audit090More.kt.txt`). No app code was changed.

File: 5,367,734,192 bytes from `mmatechnical.com`. All speeds in decimal MB/s. aria2 and DM Pro show MiB/s.

## 1. Timeline

| Time | App | Network | Connections | Speed | From |
|---|---|---|---|---|---|
| 10:20:54–10:21:42 | Flux, run 1 | mobile | 8 | 3.2 average, peak 21.9 | size / time |
| 10:21:42–10:22:14 | Flux | mobile, then Wi-Fi too | 8 → 12 | 4.9 | size difference, includes a pause |
| 10:22:27–10:22:35 | Flux, both networks | Wi-Fi + mobile | 24 → 32 | **0.4** | size difference |
| 10:22:57 | Flux | mobile | 32 | 1.9 | screen |
| 10:25:42 | aria2 | mobile | 1 | 23.7 | screen |
| 10:26:06 | aria2 | mobile | 1 | **28.9** | screen |
| 10:26:27–10:26:37 | Flux, run 2 | mobile | 4 → 16 | 13.3, then **26.0** | log |
| 10:26:42–10:27:17 | Flux | mobile | 16 → 8 | 9.5, then **2.8–5.9** | log |
| 10:27:37 | aria2 | mobile | 1 | **22.1** | screen |
| 10:28:36–10:29:10 | DM Pro | mobile | 4 | 12.2, then **15.9** | size difference |

The start times of Flux are calculated from size and average.

- aria2 was fast 20 s before and about 20 s after the slow part of Flux. So the weak signal alone does not explain it.
- Flux was as fast as aria2 for its first 10 s, and never again.
- "Average since start" includes the pauses: 328.94 MB / 2.70 MB/s = 122 s, which matches the clock. It must not be compared.

## 2. Faults in the code

### F1. Auto cannot go back to a number that was fast (certain)

Log: 4 connections 22.6 MB/s, but Flux stayed at 8 with about 3–5 MB/s.

- `FluxWorkerSearch.tryFewer()` ignores numbers measured for less than 5 s. 4 was measured for 3 s.
- After a collapse, the search only tries **more** connections.
- Simulation with the speeds of the log: 4 → 8 → 16 → 8, as on the phone. In 10 minutes it never tried 4 again.

### F2. On a weak network, Auto climbs because of noise (certain)

A step needs only 1% gain, but the speed varies by far more. Seen in run 1: 8 → 12 → 24 → 32 while the speed fell.

Simulation, 200 runs of 120 s, 3 MB/s in total whatever the number, 40% noise, start with 8:

- 79.5% reached 32 connections.
- None ever tried fewer than 8.

### F3. The choice between IPv4 and IPv6 is unsound (certain; new in 0.9.0)

Log: IPv4 2.02 MB/s, IPv6 1.16 MB/s for each connection, "IPv6 used".

- `FluxAddressChoice` decides once, after about 5 s, and never checks again.
- Simulation with two **equally fast** routes: it still chose one of them in 36% of the runs with moderately uneven connections, and in 65% with very uneven ones.
- When IPv6 was faster at first and later five times slower than IPv4, 82% still used IPv6 after 10 minutes.
- After a complete download, the choice is remembered for 7 days, also for mobile data.
- The server has two IPv4 and two IPv6 addresses. Flux compares the kinds, not the addresses.

### F4. Wi-Fi together with mobile data can be slower than mobile data alone (certain from the code)

- When Wi-Fi appears, Android makes it the main network. Flux then closes **all** its connections and opens them over Wi-Fi, even if mobile data was faster.
- Mobile data gets only 4 connections.
- Nothing compares the two networks, or switches the feature off if it does not help.
- F2 then raised the slow Wi-Fi group to 32 connections. Retries went from 2 to 22 when Wi-Fi was lost.

No speed log of this phase exists, so the share of each network is unknown.

### Second look: more faults

| Fault | Proof |
|---|---|
| Fewer connections than the start (4) are never tried. If 1 is best, Flux reaches 36% of the possible speed; if 2 are best, 63% | simulation, 300 runs of 120 s |
| If all connections become slow together, none is replaced, because each is only compared with the others | code |
| After a pause or a network change, all connections return at once: 32 stays 32 | phone, code, simulation |
| With several connections, a silent one is given up after 25 s, not 10 | code |
| When Flux closes connections, it picks the one with the most work left, not the slowest | code |
| This log would store 8 connections as the best start for 30 days. The key only knows "mobile" and "wifi", not the place | code, simulation |
| Losing Wi-Fi also stops the working mobile connections | code |
| The log keeps only the last download, and shows no events, routes or protocol over time | code |

All 14 problems with rules and tests: `docs/prompts/FLUX-0.9.1-PROMPT.md`.

## 3. What is not proven

**Why the speed collapsed about 10 s after the start.** Two things happened at that time: the step to 16 connections, and the choice of IPv6. Either can be the cause, or both, or a short drop of the signal. What is certain is that Flux then did nothing useful against it.

- **For too many connections:** Flux already lost clearly on mobile data before F3 existed (0.8.1, pixeldrain: 1.0 MB/s against at least 14.8 for DM Pro).
- **Against "IPv6 is slow":** aria2 uses the first address that the system offers, and that is often IPv6. Its route was not recorded.
- The IPv4 and IPv6 speeds in the log come from different moments.

## 4. Why aria2 does well here

Its defaults: one connection for each server, the first address, no search, no lower speed limit. One connection stays open and keeps its speed. Flux opened and closed up to 16 in the first 20 s. aria2 showed "Connections: 1".

On a fast, limited server this is a disadvantage: one connection cannot pass a limit for each connection. Flux needs both behaviours.

## 5. First plan for 0.9.1

Replaced by the more exact one in the prompt.

| # | Change | Fixes |
|---|---|---|
| 1 | **Rescue:** below half of the best speed for 5 s, return to the best number so far, also after 3 s of measuring, over new connections. Keep it only if it is faster | F1, collapse |
| 2 | **Weak network:** a step up needs a gain larger than the noise. Also try 4, 2 and 1 | F2 |
| 3 | **Route:** compare the four addresses, not two kinds. No final choice. Check again when the speed falls. Nothing remembered for mobile data | F3 |
| 4 | **Two networks:** Wi-Fi joins and does not replace fast mobile connections. The faster network gets more. Off by itself if both together are not faster | F4 |
| 5 | **Log:** speed of each route and network every 5 s. Average without pauses | open question above |

**Must hold before delivery:**

- With the speeds of this log, Flux returns to the fast number within 15 s.
- Weak networks: within 10% of the best of 1, 2, 4 and 8 connections.
- The 32 older cases: at most 3% slower in any of them.
- Two networks are never more than 5% slower than the better one alone.
- All 701 tests, and byte comparison with breaks.

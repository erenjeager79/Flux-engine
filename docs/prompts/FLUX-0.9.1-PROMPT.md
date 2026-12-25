# FLUX 0.9.1: win on weak and changing networks

Copy everything below the line into any capable coding agent that has this repository open.

---

## ROLE

You are the engineer who owns Flux, an Android download manager for files of 5–55 GB (Kotlin, OkHttp 4.12, minSdk 29). Version 0.9.0 lost badly on weak 5G. Repair all 14 problems below in one version. Work alone and without questions: where a choice is open, take the option recommended here and write down why.

## ORDER OF PRIORITIES

1. **A finished file is correct.** Never trade this for speed.
2. **Saved progress is never lost.** 64 MiB or more is only deleted by the user.
3. **Never much slower than the simplest method:** one or four fixed connections.
4. **Top speed** on good networks. Keep what 0.9.0 reaches there.
5. Small, readable changes. Removing a rule is better than adding a second one that corrects it.

## GROUND TRUTH: the user's phone, 24 Dec, weak 5G, one after another

File: 5,367,734,192 bytes, `mmatechnical.com`, which has two IPv4 and two IPv6 addresses. Decimal MB/s.

| Time | App | Connections | Speed |
|---|---|---|---|
| 10:22:27–35 | Flux, Wi-Fi and mobile together | 24 → 32 | **0.4** |
| 10:22:57 | Flux, mobile, right after Wi-Fi was lost | 32 | 1.9 |
| 10:26:06 | aria2 | 1 | **28.9** |
| 10:26:27–37 | Flux, first 10 s | 4 → 16 | 13.3, then **26.0** |
| 10:26:42–10:27:17 | Flux, after that | 16 → 8 | 9.5, then **2.8–5.9** |
| 10:27:37 | aria2 | 1 | **22.1** |
| 10:28:50–10:29:10 | DM Pro | 4 | **15.9** |

Speed log of the second Flux run:

```
Kind of address: for each connection IPv4 2.02 MB/s, IPv6 1.16 MB/s; IPv6 used
Measured: 4 connections 22.6 MB/s (3 s); 8 connections 6.1 MB/s (35 s); 16 connections 9.2 MB/s (3 s)
5 | 13.3 | 4/4      10 | 26.0 | 16/16    15 | 9.5 | 16/16    20 | 5.4 | 8/9
25 | 3.2 | 8/8      30 | 3.2 | 8/8       35 | 2.8 | 8/8      40 | 4.7 | 8/8
45 | 4.4 | 8/8      50 | 5.9 | 8/8, write 15%
```

**Not known: what started the collapse after 10 s.** The step to 16 connections and the choice of IPv6 both happened around then, and the signal may have dropped too. Do not claim a cause. Build a repair that works for all three.

aria2 by default: one connection for each server, the first address of the system, no search. Its route was not recorded, so "IPv6 is slow" is **not** proven.

## THE 14 PROBLEMS

Proof: **P** seen on the phone, **C** certain from the code, **S** shown by simulation with the real classes.

### A. Number of connections (`FluxWorkerSearch.kt`, `FluxCore.kt`)

| # | Problem | Proof |
|---|---|---|
| **1** | **No way back.** `tryFewer()` ignores a number measured for under 5 s. 4 connections had 22.6 MB/s, but for 3 s. In 10 simulated minutes they were never tried again | P C S |
| **2** | **Never fewer than the start.** Only numbers that were already measured can be tried, and the start is 4 (at least 2). If 1 connection is best, Flux reaches 36% of the possible speed. If 2 are best, 63% | C S |
| **3** | **Climbs because of noise.** A step needs only 1% gain. On a steady 3 MB/s with 40% noise, 79.5% of the runs reached 32 | P C S |
| **4** | **No reaction to a collapse.** After it, Auto only tries more. `FluxSlowConnections` compares each connection with the others. If all are slow, none is replaced | P C |
| **5** | **All connections return at once** after a pause or a change of network. `networkChanged()` forgets every measurement but keeps the number: 32 stays 32 | P C S |

### B. Connections and routes (`FluxEngine.kt`, `FluxCore.kt`, `FluxAddressChoice.kt`, `FluxLearning.kt`)

| # | Problem | Proof |
|---|---|---|
| **6** | **The route is chosen once, after about 5 s, and never checked again.** With two equal routes it still locked one in 36–65% of the runs. When the chosen route became 5 times slower, 82% stayed on it for 10 minutes | P C S |
| **7** | **It compares IPv4 with IPv6, not the four addresses.** Two addresses of one kind can differ just as much | C |
| **8** | **A silent connection blocks its range for 25 s** if several are used. With one connection the limit is 10 s. The phone showed 32 stalls | P C |
| **9** | **Closing connections ignores their speed.** `endOne()` ends the range with the most work left, which can be the fastest connection | C |
| **10** | **Weak evenings are remembered.** This log would store 8 as the best start for 30 days, and an IPv4/IPv6 result for 7. The key is only "mobile" or "wifi", so another place counts as the same | C S |

### C. Wi-Fi and mobile data together (`FluxNetwork.kt`, `FluxTransferRunner.kt`)

| # | Problem | Proof |
|---|---|---|
| **11** | **Wi-Fi joins and takes over.** Android makes it the main network. Flux then closes every connection and opens it over Wi-Fi, even if mobile data was faster | P C |
| **12** | **Losing Wi-Fi also stops the working mobile connections.** `defaultChanged(null)` reports the second network as unusable, and `holdForNetwork(true)` stops every worker | C, fits P |
| **13** | **Nothing checks whether both together are faster.** Mobile data always gets 4 connections and no choice of address | C |

### D. Evidence (`FluxSpeedLog.kt`, `MainActivity.kt`)

| # | Problem | Proof |
|---|---|---|
| **14** | **The log cannot name the cause.** No speed for each route or network over time, no events, no protocol. Only the last download is kept. "Average since start" includes pauses: 2.70 MB/s were shown after about a minute of pausing | P C |

## INVARIANTS: check after every task

- **I1** `FluxScheduler.missing()` is the only source for "what is still missing".
- **I2** A byte counts as written only after `FileChannel.write` returned (`lease.written`).
- **I3** Saving means: snapshot, flush, then the journal. Never another order.
- **I4** One failed flush ends the attempt.
- **I5** Two workers never own the same byte. `downloaded` counts every byte once.
- **I6** No thread that uses the `FileChannel` is ever interrupted, because that closes the file.
- **I7** A file is published only with full coverage, the right size and a successful flush.
- **I8** Pause, cancel, a lost network and a killed app keep working. The user confirmed them.
- **I9** No address, file name or key appears in logs. Addresses are called A, B, C, D.
- **I10** Mobile data beside Wi-Fi is only used while the user's switch is on.
- **I11** A connection that Flux closes itself is never counted as an error or a retry.

## HOW TO WORK: this loop for every task

1. **Read** the code you will touch, and everything that calls it.
2. **Predict** what can go wrong. Add to the tables below.
3. **Test first.** The test must fail on 0.9.0 and show the numbers.
4. **Change** as little as possible.
5. **Run** the new tests, then the neighbours.
6. **Attack it:** break connections, change the speed in the middle, pause, resume. Compare every byte.
7. **Repair** at once. After three failed attempts take the simpler design.
8. **Commit** the task alone, then continue.

Never delete or weaken a test to make it pass. If an old expectation is really outdated, change that one line and explain it in the report.

---

## TASK 0: a laboratory that shows the defeat

Nothing is repaired before it can be measured. 0.9.0 must lose here as it did on the phone.

- **Network model** for the real scheduler, search and route classes, with a simulated clock. Every connection starts slowly and grows. When the sum exceeds the line, some lose data and fall back. A new connection is not affected by the old losses.
- **Profiles**, 30 runs each, 300 s:

| Profile | Shape |
|---|---|
| L1 log of the phone | 4 connections 22.6; 16 make all of them collapse; old ones stay slow, new ones do not |
| L2 best with 1 | 1: 25, 2: 20, 4: 10, 8: 5, 16: 3, 32: 2 MB/s |
| L3 best with 2 | 14, 20, 14, 9, 6, 4 |
| L4 best with 4 | 7, 13, 20, 13, 8, 5 |
| L5 best with 8 | 4, 8, 14, 20, 13, 8 |
| L6 weak | 3 MB/s, whatever the number, 40% noise |
| L7 signal hole | 25 MB/s, from 20 to 80 s only 3, then 25 |
| L8 route fails | address A fast, after 15 s 5 times slower; B, C, D stay normal |
| L9 one of four | A 1, B 25, C 5, D 5 MB/s |
| L10 equal routes | four equal addresses, uneven connections |
| L11 Wi-Fi 0.4, mobile 20 | Wi-Fi joins at 20 s, is lost at 60 s |
| L12 Wi-Fi 30, mobile 5 | both from the start |
| L13 shared internet | both networks together are never faster than one |

- **Reference:** fixed 1, 2, 4, 8, 16 connections, and an imitation of aria2: one connection, first address, never changed.
- Also a local server with several addresses, limits for each connection and forced breaks, for the real engine.
- Keep the 32 older profiles in `docs/speed-audit/simulator/`. They protect the good networks.

**Done when:** 0.9.0 clearly loses to aria2 and to 4 fixed connections in L1, L2, L8 and L11. The numbers are written down before any repair.

## TASK 1: a log that names the cause (14)

- Each 5 s row also shows: data for each address (A–D), data for each network, silent connections.
- A list of events with their time: step up or down and why, rescue and its result, route change, pause, resume, network joined or lost. At most 200.
- Header: version, protocol, kind of network, number of addresses.
- Keep the logs of the last 5 downloads. The button copies all of them, newest first.
- "Average while downloading" without pauses and waiting. "Total time" separately.
- New verdicts: "collapse at 12 s, rescue helped or did not help", "weak signal: new connections were slow too".

| Predicted problem | Answer |
|---|---|
| The log slows the download | Only counters in the reading path, no lock for each block |
| An address leaks | Letters only, tested with a real IPv6 text |
| Old logs grow | 5 logs, at most 60 KB each |

**Done when:** from the text alone one can tell which route, network and event came before a collapse.

## TASK 2: the right number, also a small one (1, 2, 3)

Change the rules in `FluxWorkerSearch`. No second search beside it.

- **Fair comparison:** old and new number each get at least 3 s after the settling time, longer if the speed is unsteady.
- **Step up:** on a steady network the present 1% (5% above 16). If the speed is unsteady, the gain must also exceed the noise: about twice the uncertainty of both averages, and at least 8%.
- **Undecided means back** to the smaller number. The next attempt comes later and later, at most 4 minutes.
- **Step down:** if a step up made it worse by more than 8%, or no larger number helped, test half once. If it is not slower than the uncertainty allows, keep it and go on: 4, 2, 1. Only from 256 MiB, and never while the server limits connections.
- **Memory of the best:** every number with 3 s or more counts. The value ages: after 60 s it is only a reason to test, not a fact.
- **Order after a failed step:** the best number of the last 60 s, then its neighbours.

| Predicted problem | Answer |
|---|---|
| Testing 2 and 1 costs speed on a fast network | At most once at the start, only after a failed step up, at most 4 s, ended early if clearly slower |
| A limit for each connection (1 MB/s) needs 32 | Gains there are large and pass every noise rule. Old profile U must not get slower |
| The network changes during a test | Compare with the speed before **and** after it, as now |
| It jumps between two numbers | A number that lost is not tested again for 60 s, then 120, then 240 |
| Lossy paths needed more connections | Old profiles F and K guard this |

**Done when:** L2 and L3 reach 85% and L4, L5, L6 90% of the best fixed number within 120 s. In L6 at most 5% of the runs exceed 16. No older profile is more than 3% slower.

## TASK 3: rescue after a collapse (4)

**When:** the average of 5 s is below half of the best 5 s of the last 60 s, on the same network, not during a pause, a retry time of the server or the last 30 s of the file.

**What, in this order:**

1. **One new connection beside the old ones**, on another address if there is one. Do not close anything yet.
2. After 3–4 s compare it with the old connections at the same time.
   - **At least twice as fast:** the old connections are damaged or on a bad route. Replace them, the slowest first, one each second, up to the best number of the last 60 s.
   - **Not faster:** the signal is weak. Close the slowest half, keep at least 1. Do not open more.
3. If the speed is not at least 25% better after 10 s, wait 30 s before the next rescue, then 60, 120, 240.
4. If the speed returns by itself, end the rescue and keep the connections.

| Predicted problem | Answer |
|---|---|
| A short dip starts it | 5 s in a row, and one probe costs almost nothing |
| Rescue and Auto fight | One state in the search: while a rescue runs, no other test starts |
| The server refuses the extra connection | End the rescue, not an error of the download |
| Replacing loses data that is on its way | Give ranges back from `lease.written`; count it as repeated bytes |
| The probe is measured during its slow start | Leave out its first second |
| No range is left to give | Split one, as at the end of a file |

**Done when:** in L1 and L8 Flux is back at 80% of the good speed within 15 s after the collapse. In L7 it opens no more than 2 extra connections for each minute of the hole, and is back at 85% within 10 s after it.

## TASK 4: a choice of route that can be wrong and recover (6, 7)

Rewrite `FluxAddressChoice`. Remove the final choice.

- **Measure each address**, not each kind. Compare only connections that ran **at the same time** and are older than 2 s.
- **Start:** order of the system, first connection by RFC 8305 as now. The next connections are spread over up to 3 addresses while the file is larger than 256 MiB. With 1 connection there is no spreading.
- **Prefer** an address only if it was at least 1.5 times faster in **two** comparisons of 5 s, each with at least 2 connections or 10 connection-seconds. "Prefer" only decides where the **next** connections go. Working ones stay until their range ends.
- **Check again:** every 60 s, at every rescue and after every network change, one connection may use another address.
- **Dead address:** no connection or no first byte within 5 s means not used for 5 minutes, unless all are dead.
- **Memory:** only for Wi-Fi, 24 hours, and only as the first guess. Nothing for mobile data. Delete what 0.9.0 stored.

| Predicted problem | Answer |
|---|---|
| Uneven connections look like a better route | Two comparisons; compare the median, not the sum |
| Spreading puts connections on a bad address | At most a third of them, and the rescue corrects it |
| Addresses change during the download (TTL 60 s) | Look up again for new connections; unknown addresses start neutral |
| An IPv6-only network | Nothing to compare, no delay |
| OkHttp reuses an old connection | Choose in the DNS order **and** close idle connections of an avoided address |
| A redirect leads to another server | Measure for each server name separately |

**Done when:** L10 prefers an address in at most 5% of the runs. L8 leaves A within 15 s. L9 reaches 80% of the best address within 30 s.

## TASK 5: healthy connections (5, 8, 9, 10)

- **Silence:** with several connections also 10 s, but only while others receive data. If all are silent, the network is the reason: wait for 25 s as now.
- **First byte:** 10 s, connection 8 s for each address.
- **Closing:** end the slowest connection of the last 5 s, never one younger than 3 s.
- **After a pause:** open 2 first, the rest after their first data, up to the number before, at most 16. Then go on as before.
- **After a network change:** the remembered start of that network, otherwise 4. Never the old number.
- **Remembered start:** store it only if the download was complete, the speed was steady, no rescue happened and the best number had 10 s or more. Mobile data: valid for 24 hours. Wi-Fi: 30 days. Delete old entries once.

| Predicted problem | Answer |
|---|---|
| 10 s is too short on a bad signal | Only while others receive. The range continues where it stopped |
| Opening in steps makes short pauses slower | At most 1 s lost, measured |
| Start values of good servers are lost once | Accepted; one download relearns them |

**Done when:** one silent connection of 8 costs at most 11 s for its range. After a pause of 60 s with 32 connections, L4 is back at 80% within 6 s.

## TASK 6: two networks that never harm each other (11, 12, 13)

- **Two equal groups**, "Wi-Fi" and "mobile". Each has its own OkHttp client bound to its `Network`, its own addresses, its own number of connections and its own silence rule. The scheduler and the file are shared.
- **Joining:** when Wi-Fi arrives, running mobile connections **stay**. Request mobile data before that, so Android does not switch it off. Wi-Fi starts beside them with 2 connections.
- **Losing** one network gives back only its ranges. The download is held only if **no** network is left.
- **Share:** each group searches its own number. A slow group gets smaller ranges, so it never keeps large ones to the end.
- **Benefit check:** after 15 s measure 5 s together, 5 s without the slower group, 5 s together. If both are not at least 5% faster than the better one alone, the slower group stops. Check again after 2 minutes, then 5.
- **If Wi-Fi alone is as fast, mobile data stops**, because it costs the user's data.
- **Switch off:** as before 0.9.0. The phone's main network is used, and a change moves the download.

| Predicted problem | Answer |
|---|---|
| Wi-Fi without internet | Only a network that Android has confirmed may start |
| VPN | Never go around it: one group only |
| `holdForNetwork` stops everything | Hold each group separately |
| Mobile data is used without permission | Test I10: with the switch off, not one byte over the second network |
| Both groups use the same internet, for example a hotspot | L13: the benefit check stops one |
| A redirect belongs to one network | Each group starts from the original address |
| The file ends while a slow group holds the last range | Second request, as in 0.9.0, by the faster group |
| A report without permission to request a network | Fall back to one group and say so in the log |

**Done when:** L11 never falls below 90% of mobile data alone, also while Wi-Fi joins and leaves. L12 reaches 90% of the sum. L13 loses at most 5% against one network.

## TASK 7: everything together

1. Every profile with all changes, against 0.9.0, the fixed numbers and the imitation of aria2. Publish the whole table, also the bad rows.
2. Real engine on the local server: 6 GB with a break every 150 MB, a route that fails, a pause, a network change. Compare every byte.
3. Memory at most 10% and processor time at most 15% above 0.9.0.
4. Version 0.9.1, versionCode 16. Raise the minimum number of tests in `.github/workflows/build.yml`.
5. Update `FINAL-SPEED-REPORT.md` and `PHONE-TEST.md`.
6. Push without force. Watch the GitHub build until it is green. Update the text of the open pull request. **Do not merge.**

## LIMITS THAT DECIDE

| Rule | Limit |
|---|---|
| Any new profile against the best fixed number | at least 85% |
| Any new profile against the imitation of aria2 | never more than 10% slower |
| Any of the 32 older profiles against 0.9.0 | at most 3% slower |
| All older profiles together | not slower |
| Wrong byte, lost progress, unexpected restart | none |

If a task misses its limit after three attempts, switch that part off, keep the others, and say so first in the report.

## PHONE TEST for the user

Same place, same file, one app at a time, 60 s each: **aria2, Flux, DM Pro, Flux, aria2, Flux**. Note the size at the start and after 60 s. Weak signal first, then a good one. Then once with Wi-Fi and mobile together. **Copy speed log** after each Flux run.

The order matters: a good or bad minute then hits all apps.

## NEVER

- One connection as the fixed answer. It wins on weak networks and loses where a server limits each connection. Flux must find out.
- More than 32 connections, HTTP/3, native code: no evidence of a gain.
- Another rule that decides once and forever.
- "The cause was IPv6" or "Flux is the fastest" without proof from the phone.
- Force-push, merge, ask for keys or passwords.

## REPORT

Simple words, short. What was repaired, the table against aria2 and 0.9.0, what was only simulated, what is still slower, what the user should test.

# Flux: evidence and issues

The one list for everything. It contains **no repairs and no version plan**. Status: 25 Dec. The numbers come from 0.9.2 and older. The user then ordered 0.9.3 with repairs for issues 1, 3, 9, 10 and 12, see the last section.

## Rules

1. Collect first. No repair is planned while collecting.
2. An issue is **ready** when all three are known: it is real, its cause, and what it costs.
   - *Real*: certain from the code, or seen in at least two test sessions.
   - *Cause*: shown by the code or by a measurement. A guess does not count.
   - *Cost*: MB/s, seconds, or "wrong display only".
3. One run is a hint. A comparison needs the same file, place and network, in alternating order.
4. Evidence that speaks against an issue is written down too.
5. The plan is made from the finished list, with the most expensive issues first.

## Phone tests so far (decimal MB/s)

| Session | Flux | Others | Weakness of this evidence |
|---|---|---|---|
| 24 Dec, 10:20, weak 5G, 0.9.0 | 13.3, 26.0, 9.5 (parts of one run) | aria2 28.9, 22.1; DM Pro 15.9 | From screenshots, short parts |
| 24 Dec, 13:52, weak 5G, 0.9.1 | 4.9, 5.2 | aria2 14.0; DM Pro 3.1, 2.05 | aria2 only once |
| 24 Dec, 14:55, good 5G, 0.9.1 | 60.4 | aria2 about 41.9; DM Pro 31.7 | One run each |
| 24 Dec, evening, 5 GB file, 0.9.2 | 41.4 | aria2 35.3; DM Pro 36.6 | One run each |
| 25 Dec, 01:37, slow, 0.9.2 | 6.14 after 70 s | DM Pro 5.92 after 71 s | One run each, no aria2, `r2.dev` may slow downloads itself |

**What this supports:** on a fast network Flux was first twice. On weak 5G aria2 was ahead of Flux in both sessions, both with older versions. **0.9.2 against aria2 on a slow network has never been tested.**

## Issues

### A. The fault is certain from the code

| # | Issue | Cost | Still missing |
|---|---|---|---|
| **1** | Wi-Fi + mobile data never starts; Android forbids the request | The whole feature | Nothing for the fault. The code behind it has never run on a phone |
| **2** | Auto uses at most 4 connections below 64 MB and 8 below 1 GiB | Simulated, 0.3 MB/s for each connection: 2.4 instead of 9.6 | A phone test: test 3 |
| **3** | "This address is clearly faster" is mostly chance: six decisions, the speed was lower after all six. Simulated with equal addresses: wrong in 72–100% of the runs | Almost none in the simulation, unknown on the phone | Cost on the phone. 0.9.2 cannot switch it off for a comparison |
| **4** | After a failed repair Flux waits 30, 60, 120, 240 s. On 25 Dec 2 of 7 repairs helped | Unknown | More speed logs: test 1 |
| **5** | A download that is slow from its first second is not noticed | Unknown | More speed logs: test 1 |
| **6** | Two downloads on a weak evening can teach a wrong start number | Unknown | "Selection" and the first rows in later logs: daily use |

### B. Seen on the phone, cause unknown

| # | Issue | Seen | Still missing |
|---|---|---|---|
| **7** | Slower than aria2 on weak 5G | 2 sessions, 0.9.0 and 0.9.1 | 0.9.2: test 1 |
| **8** | Large drops, 32 to 1.3 MB/s. Against it: steady signal, storage writing 0% | Every version since 0.9.0 | Network, server or Flux? Partly test 1. A full answer needs more in the log |
| **9** | Almost nothing in the first 5 s (0.1 MB/s) | 4 of 4 downloads on 25 Dec, not with the 5 GB server | Test 3 |
| **10** | The last seconds of the transfer are slow: 1.8 after 8–12 | 1 session | Test 3 |
| **11** | Saving after 100% took about 7.3 s | 1 download of 5 GB | Test 3 |
| **12** | The number of connections changes often: 33 times in 423 s, some by hand | 1 session, 3 downloads | Does it cost speed? Test 2 |
| **13** | 0.4 MB/s with Wi-Fi + mobile data ticked | Once, 0.9.0 | Probably not the second network itself, see issue 1. Only a repeat would help |
| **14** | "Likely limit" said two opposite things for one file | 1 session | More speed logs: test 1 |

### C. Only seen in the simulation

| # | Issue | Simulated cost | Still missing |
|---|---|---|---|
| **15** | On an unknown server Auto needs 12–17 s to find the right number | First minute 8.1 or 6.4 of 9.6 | Test 3 |
| **16** | Too many connections when one is best | 19.5 of 25.0 | Test 2, if 8 connections are not better than Auto: also 1 |
| **17** | Can stay too long on a slow address | Worst run 7.7, average 22.4 | Daily use |

### D. Display and log (certain, no speed cost)

| # | Issue |
|---|---|
| **18** | Current speed jumps |
| **19** | Peak speed is too high and starts again when the screen is reopened |
| **20** | Time left is wrong |
| **21** | Two averages without explanation |
| **22** | Average is wrong after "Continue" |
| **23** | Average leaves out rows without data |
| **24** | "Downloading, 0.00 MB/s" after 100% |
| **25** | The log of a running download is lost if Android ends the app |
| **26** | Copying while downloading misses up to 5 s |
| **27** | Errors of the log itself are hidden |
| **28** | A very long log loses its end |
| **29** | The downloads list never shows a speed |
| **30** | Buttons look usable after the end |
| **31** | No result if the download ended while the screen was closed |
| **32** | The "Engine" line shows an old number of workers, and the log has no row for a change by hand |

**These also weaken the evidence.** Use the MB in the log rows and a stopwatch. Do not use Flux's peak or time left.

## Tests

**Use 0.9.3 for them.**

One app at a time, all others stopped. Note the clock, place and network.

| Test | What to do | Answers |
|---|---|---|
| **Daily use** | Normal downloads. Tap **Copy speed log** at least after every fifth one; Flux keeps only five | 6, 17 |
| **1. Slow network** | 5 GB link, 90 s each: **aria2, Flux, aria2, Flux**. Start each from zero. Flux on Auto | 4, 5, 7, 8, 14 |
| **2. Connections** | Same slow place and link, 90 s each: **Flux Auto, Flux 8, Flux Auto, Flux 8**. Choose the number before the start | 12, 16 |
| **3. Whole file** | A file of 500–900 MB, to the end: **Flux Auto, Flux 16, Flux Auto, Flux 16**. The log now contains the steps of the end | 2, 9, 10, 11, 15 |

- Send for each run: the speed log, and for aria2 a photo with stopwatch and MB.
- Tests 1 and 2 are needed **twice, on different days**. Test 3 once on a slow and once on a fast network.
- Do not change anything during a run.
- Data: at 6 MB/s about 0.5 GB for each run of 90 s, at 14 MB/s about 1.3 GB.

## What 0.9.2 cannot show

- **Issue 8:** whether the network, the server or the phone stopped the data. The log counts stored data in rows of 5 s.
- **Issue 3:** what the address changes cost, because they cannot be switched off.

If test 1 still shows these drops, only a version that **measures more and changes nothing else** can answer this. The user decides about it then.

## Results

| Date, clock | Test | App, setting | Network, place | MB | Seconds | MB/s | Changes for issue |
|---|---|---|---|---|---|---|---|
| | | | | | | | |

## State of the issues in 0.9.3

| Issue | State | How the next phone test decides |
|---|---|---|
| **1** | Repaired, tested without a phone | The log shows "mobile beside Wi-Fi" with MB, or the reason |
| **3** | Repaired, but still 19–31% wrong on very uneven lines (simulated) | Events "address … is clearly faster", and the rows after them |
| **8** | Not repaired. The log can now separate the causes | See the table below |
| **9** | Repaired for slow servers | "start" line: each second, and each step in ms |
| **10** | Repaired in the simulation, cause on the phone unproven | "end" line |
| **11** | Not repaired, now measured | "all received", "saved", "checked", "in Downloads" |
| **12** | 12% fewer changes (simulated) | Rows with another "conn" |
| **22, 23, 25, 26, 27, 28** | Repaired | - |
| **32** | The log now has an event for a change by hand. The "Engine" line is unchanged | - |
| **33** (new) | A mixed file without a version tag could be saved as sound, in about 4% of the runs of a test. Repaired | - |
| All others | Unchanged | - |

### Which cause a drop has (issue 8)

| The rows of the drop show | Most likely |
|---|---|
| "received" much higher than MB/s, or "write%" high | Phone storage |
| "other apps" high | Another app used the line |
| "1st byte ms" or "opened" times much higher than before | Network or server far away or busy |
| "silent" as high as the active connections, signal unchanged | Network or server stopped all of them |
| dBm or SINR clearly worse, or another network in the events | Mobile signal |
| One letter in "MB per address" stops, the others go on | That server address |

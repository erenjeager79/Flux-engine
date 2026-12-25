> **Parked, 25 Dec.** Evidence is collected first. The current list is `docs/speed-audit/EVIDENCE.md`; its numbers count, not the ones here.

# FLUX 0.9.3: true speed numbers, a complete speed log, and the signal on the main screen

Copy everything below the line into any capable coding agent that has this repository open.

---

## ROLE

You are the engineer who owns Flux, an Android download manager for files of 5–55 GB (Kotlin, OkHttp 4.12, minSdk 29, targetSdk 34). Version 0.9.2 is fast, but some of its numbers are wrong. Repair all 16 problems below in one version, then add the signal strength. Work alone and without questions: where a choice is open, take the option recommended here and write down why.

## ORDER OF PRIORITIES

1. **A finished file is correct.** Never trade this for anything below.
2. **Saved progress is never lost.** 64 MiB or more is only deleted by the user.
3. **A number on the screen is true, or it is not shown.**
4. **No download gets slower.** Except for task 8, the code that downloads stays as it is.
5. Small, readable changes. Removing a rule is better than adding one that corrects it.

## GROUND TRUTH: the user's phone, 24 Dec, one file

File: `(MMA)-5GB.zip`, 5,367,734,192 bytes. Decimal MB. One run each, not alternated.

| Photo taken | App | Shown | Whole time |
|---|---|---|---|
| 22:13:24 | Flux, "mobile data together with Wi-Fi" ticked | 29.57 MB/s, peak 70.96, no "Mobile data used" line | 181.5 s |
| 22:17:14 | Flux, mobile data | 27.21 MB/s, peak 63.60 | 197.3 s |
| 22:25:51 | aria2, mobile data | complete | 151.9 s = 35.3 MB/s |
| 22:29:04 | DM Pro, mobile data | complete | 146.7 s = 36.6 MB/s |
| 22:31:44 | Flux 0.9.2, mobile data, 16 connections | **41.39 MB/s, peak 223.38** | **129.7 s** |

Two photos taken during the last run:

| Stopwatch | Shown | True |
|---|---|---|
| 1:18.83 | 3373.13 MB; **194.45 MB/s**; "**10s left**"; average 42.09; Android's status bar 34.4 MB/s | the next 44.65 s brought 1994.6 MB = **44.7 MB/s**; about 45 s were left |
| 2:03.48 | 100%; "Downloading to Downloads/Flux"; **0.00 MB/s**; "--"; 0/16 workers; average 43.85 | the data was complete at 122.4 s at the latest; the file was ready at 129.7 s |

## CAUSE OF THE FALSE SPEED (reproduced)

`MainActivity.monitor` looks at `task.downloaded` every 0.5 s and shows the difference. That counter grows only when a block has been **stored** (`FluxEngine.persist()`). While the phone's storage is busy, up to 24 MB wait in `FluxWriteBehind`, and more in the receive buffers of 16 connections. When storage continues, all of it is counted in one moment.

`docs/speed-audit/simulator/speed-display/Sim.kt.txt` uses the real `FluxWriteBehind` and `FluxSessionSpeed`, 16 real sockets and a **constant 45 MB/s**:

| Storage stops for | Highest 0.5 s value (now) | Highest over 5 s | Highest over 10 s | Highest / lowest over 20 s |
|---|---|---|---|---|
| 0 s | 45 | 45 | – | – |
| 1.0 s | 93 | 50 | – | – |
| 1.7 s | **184** | 59 | 52 | 45 / 42 |
| 4.0 s | 364 | 77 | 61 | 48 / 37 |

Counting bytes when they are **read** does not help: 175 instead of 184. A longer window does.

Not proven: what stopped the counter on the phone. Storage is likely. A lost packet that holds back later data has the same effect. Task 11 makes the next log answer this. Do not claim a cause before that.

## THE 16 PROBLEMS

Proof: **P** seen on the phone, **C** certain from the code, **S** shown by a test with the real classes.

### A. Numbers on the screen (`MainActivity.kt`, `FluxSessionSpeed.kt`, `FluxSpeedLog.kt`)

| # | Problem | Proof |
|---|---|---|
| **1** | Current speed is the last 0.5 s of a counter that moves in jumps | P C S |
| **2** | Peak keeps the largest jump for the rest of the download. It also starts again at 0 when the screen is opened again, because it belongs to the screen (`show()`) | P C S |
| **3** | "Time left" divides by the same 0.5 s value: 10 s instead of about 45 s | P C |
| **4** | Two averages without explanation: 43.85 (downloading only) becomes 41.39 (with the 7.3 s at the end). The live one also changes only every 5 s | P C |
| **5** | **Wrong average after "Continue".** The first row of the log starts at 0 bytes, then the saved part is counted as downloaded in 5 s. With 3000 MB saved and a true 40 MB/s, the log shows a row of 640 MB/s and an average of **90** after one minute | C S |
| **6** | The average leaves out rows in which nothing arrived, although nobody had paused. True 20 MB/s became **40** | C S |

### B. The end of a download (`FluxEngine.kt`, `FluxTransferRunner.kt`)

| # | Problem | Proof |
|---|---|---|
| **7** | After 100% the screen still says "Downloading", 0.00 MB/s. `job.status` changes only after `task.download()` returns, which first saves everything that is not yet safely stored | P C |
| **8** | The end takes at least 7.3 s of 129.7 s (5.6%), and nothing records which step needs it. Likely the last flush: after a slow flush the next one waits 20 times as long, so much can be left | P C, cause open |

### C. "Copy speed log" (`FluxSpeedLog.kt`, `FluxTransferRunner.kt`, `MainActivity.kt`)

| # | Problem | Proof |
|---|---|---|
| **9** | The log of a running download is only in memory. If Android ends the app, everything up to then is lost | C |
| **10** | Copying during a download takes no new reading. Up to 5 s are missing; in the first 5 s there is no row at all | C S |
| **11** | Errors are hidden. A failed reading leaves no trace, and if the last reading fails, `logs.add()` is skipped and the whole log is lost. Rows of 5 s also cannot show whether the network or the storage stopped | C |
| **12** | Long logs lose their **end**. A full log has 72,659 of 75,000 allowed characters; longer rows push the events out. Copying puts up to 350,000 characters (about 700 KB) on the clipboard without catching Android's refusal | C S |

### D. Found on the way

| # | Problem | Proof |
|---|---|---|
| **13** | Wi-Fi together with mobile data never starts. `FluxSecondNetwork.start()` asks for `NET_CAPABILITY_NOT_ROAMING`, which Android forbids in `requestNetwork()`: `IllegalArgumentException`, from Android 10 to the newest source. Speed log, 25 Dec, 01:37:13: "Android does not allow a second network". The screen says nothing | P C |
| **14** | The "Downloads list" screen never shows a speed: `cardSnapshot()` always sends `null`, so it says "Calculating speed" until the end | C |
| **15** | After completion the screen still shows "Active workers: 0", and "Stop", "Pause" and "Change connections" look usable although they are off | P C |
| **16** | A download that ends while the screen is closed shows no result when the screen is opened again; only `onEnded()` shows it, and `MainActivity` never reads `runner.lastOutcome` | C |

## TASKS

Work in this order. One commit per task. Predict the errors named below, test them, then go on.

### 1. One place for speed: `FluxSpeedMeter` (repairs 1, 2, 3, 14)

A small class without Android imports. It gets `(elapsedMs, storedBytes, paused)` and keeps 25 s of readings.

- `current`: stored bytes of the last **5 s**. In the first 5 s: since the start. Before 1 s: unknown.
- `best`: the highest **10 s** average. Shown only after 10 s.
- `secondsLeft`: bytes left ÷ average of the last **20 s**, rounded up. Unknown if that average is 0.
- It lives in `Job`, and a timer of the runner feeds it every 0.5 s, with or without a screen. `MainActivity`, `cardSnapshot()` and the speed log all read it. Delete the calculations in `MainActivity`.
- Screen text: `Best 10 seconds: 52.10 MB/s` instead of `Peak:`. Time left as `45 s`, `12 min` or `3 h 20 min`.

Possible errors:
- Pause, waiting for network, continuing, a restart from zero (`generation`), and saved bytes that appear after the start: **clear the readings and never count the jump**. Keep `best` for a pause, delete it for a restart.
- Two readings at the same time: no division by zero.
- Timer late or phone asleep: always use the real time between readings.
- After an empty 5 s the speed must be 0, not the last value.
- Unknown is `null` and shown as `--`, never as 0.
- A row of 0.5 s readings must not start the speed log's own reading or signal request.

### 2. Two averages that explain themselves (repairs 4, 5, 6)

- `Reading` gets `resumedBytes`. Bytes that were already saved never count as speed, wherever in the log they appear.
- `averageWhileDownloading()` counts all time from the first data to the last, except pauses and waiting for network. Empty rows now count.
- After the last byte, time belongs to the end, not to downloading. Take the moment from the engine, not from a 5 s row.
- Result screen:

```
41.39 MB/s average
Downloads/Flux/(MMA)-5GB.zip
Downloading: 122.4 s at 43.85 MB/s
Checking and saving: 7.3 s
Best 10 seconds: 52.10 MB/s
```

- The large number stays the **whole** time. That is the fair one beside other apps.

Possible errors: a weak resume sets `resumedBytes` later or back to 0; a continued file has two sessions, so state "this session"; files without a known size.

### 3. Say what happens at the end (repairs 7, 8)

- The engine reports the moment of the last stored byte and then the phase "Saving". The screen shows `Checking and saving...`, no speed and no "0.00 MB/s". The notification says the same.
- "Stop" still works until `beginPublish()`. Do not use `publishing` for this phase, because it blocks stopping.
- Measure each step in ms: last checkpoint, last flush, `force(true)`, rest of the SHA-256, making visible. Write them in the log: `End: 7.3 s = saving 5.9, checking 0.8, other 0.6`.

### 4. Make the end shorter, safely (repairs 8)

- When about 10 s are left, start **one** additional checkpoint on the existing checkpoint thread, also if `nextFlush` is later. Then less is left for the last flush.
- Everything after that stays: the last flush, `force(true)`, size, SHA-256, publishing. Skipping one of them is not allowed.
- Keep it only if a test with slow storage shows a shorter **whole** time. Otherwise remove it and write that down.

Possible errors: files that end sooner than 10 s; a checkpoint that is still running (never two at once); storage that stops completely during the flush, which slows the last seconds of the download; restarts and pauses near the end.

### 5. A speed log that is never lost (repairs 9–12)

- Every 30 s and at each pause, write the running log to `running.log` through a temporary file and a rename. At the next start of the app, turn a leftover file into a saved log with the line `Android ended the app here.` Its write must not run on a thread that downloads.
- `speedLog()` takes a reading first. A download younger than 5 s then has a row.
- Build and save the last log even if the last reading fails. Count failed readings: `Readings that failed: 2 (SecurityException)`.
- New in each row: `network MB/s` from `TrafficStats.getUidRxBytes(Process.myUid())`, `best 0.5 s`, and `longest time without stored data`. If the network column goes on while the stored one stands still, storage was the cause. If both stop, it was the network.
- Remove rows in the **middle** when the text is too long. The summary, the events and the end always stay. Copy at most 120,000 characters, whole downloads only, newest first, and say how many were left out.
- Catch a refusal of the clipboard and say so. Then offer the text as a file through Android's share menu.
- A download that has just ended must not appear twice.

Possible errors: from Android 15, `getUidRxBytes` can repeat its value for 1 s, so use it only over 5 s or more; -1 means not supported and is shown as `-`; it includes network overhead and is a little higher than the useful data, so never use it for progress; `running.log` damaged or empty; two downloads one after another; never write a file name or an address into the log.

### 6. SIGNAL STRENGTH BESIDE THE FILE (the user's request)

On the main screen, at the end of the line with the place of the file:

```
Downloads/Flux/(MMA)-5GB.zip  •  -85 dBm, 55 asu
```

While downloading, at the end of the line with the size:

```
3373.13 MB / 5367.73 MB | 62% | 45 s left  •  -85 dBm, 55 asu
```

- Use `FluxSignal.read()`. No new permission. The runner reads it every 5 s with its normal reading and keeps the last value; the screen never asks Android itself.
- **After completion, show the value from the download, not a new one.** Below it: `Signal while downloading: -92 to -81 dBm, middle -85`.
- Colour only the signal part: from -90 dBm green, from -105 yellow, below that red. These limits are a help for the eye, not a promise about speed.
- Wi-Fi: `Wi-Fi -54 dBm` from `NetworkCapabilities.getSignalStrength()` of the network that is used. Both networks: show both.
- LTE: add `LTE`, as `FluxSignal.strength()` already does. No value: leave it out completely. Never show 0 or an invented value.
- The name can be long: allow a line break before the signal, never inside `-85 dBm`. Do not shorten the name.
- Keep the file name and the signal as separate fields in `Outcome`. The history, the notification and the "copy" text must not get a signal in the file name.
- Say once, in the speed log only (it is there already), that a strong signal does not always mean fast internet.

Possible errors: two SIMs (use the one for data, as now); `getSignalStrength()` can be null or some seconds old; phones without a SIM; Android's `SIGNAL_STRENGTH_UNSPECIFIED`; change from mobile to Wi-Fi during a download; VPN; the screen opened again after the end.

### 7. Second network, buttons, reopened screen (repairs 13, 15, 16)

- Remove `NET_CAPABILITY_NOT_ROAMING` from the request. Accept the network in `onCapabilitiesChanged()` only if it has `VALIDATED` **and** `NOT_ROAMING`. If Android still refuses, write the name and text of the error in the log. The code behind this has never run on a phone: test it there with a slow and a fast Wi-Fi, and with Wi-Fi switched off during the download. Without a good phone result, mark the box "experimental".
- If "mobile data together with Wi-Fi" is ticked, the result always has one line: `Mobile data helped: 412 MB`, or `Mobile data did not help: ` with the true reason (`no Wi-Fi was used`, `Android gave no mobile network`, `it was slower`, `the server refused it`, `switched on after the download`). Unknown reason: `unknown`.
- `secondBytes` is the network that **helps**. That can also be Wi-Fi. Name the right one.
- After completion hide "Active workers", and make buttons that are off look off.
- When the screen opens, nothing runs and `lastOutcome` exists, show that result. After Android has ended the app it is gone; the history still lists the file.

### 8. Does storage slow the download? Measure only

Do not change flushing, `FluxWriteBehind` or its 24 MB in this version. The new columns of task 5 decide. Write in the report what the next log must show before anything is changed.

## DO NOT CHANGE

- Number of connections, routes, repairs after a collapse, retries, resuming, `FluxScheduler`.
- `missing()` as the only proof of what is stored. The order: note, flush, save.
- `downloaded` stays the count of **stored** bytes. Progress never shows more than is stored.
- Android permissions. No location.
- Existing tests, unless one demands exactly the old, wrong display. Name each one that you change.
- The files `docs/prompts/FLUX-SPEED-CODE-A.md` and `-B.md` stay out of Git.

## TESTS

Unit tests without a phone, each of which must fail on 0.9.2:

1. Constant 45 MB/s, storage stops for 1.7 s: current never above 62, `best` never above 54, time left between 80% and 125% of the truth.
2. The same with a stop of 4 s: `best` never above 63.
3. Continue at 3000 MB with a true 40 MB/s: every row and the average between 39 and 41.
4. Every second row empty at a true 20 MB/s: average between 19 and 21.
5. The data of the photos: 5367.73 MB, last byte at 122.4 s, end at 129.7 s: 43.85, 41.39 and 7.3 s.
6. Pause for 10 minutes: no effect on current speed, `best` or the average.
7. Restart from zero, saved bytes that appear late, unknown size, a file under 1 MB, a download shorter than 1 s.
8. The log after a sudden end of the app: all rows up to 30 s before it. A damaged `running.log` does not stop the app from starting.
9. A log with 360 rows, four addresses, two networks and 200 events: the summary, the last row and the last event are there.
10. The last reading throws an error: the log is saved and names it.
11. Signal: mobile, Wi-Fi, both, LTE, none, changed during the download, screen opened again. No text contains `0 dBm`, `null` or `2147483647`.
12. The screen closed and opened in the middle: `best` is unchanged.

## ACCEPTANCE

- All existing tests and the new ones pass in the GitHub build. Raise the minimum number of tests in `build.yml` in both places.
- 6 GB with interrupted connections: no wrong byte, no lost progress, no unexpected restart.
- Speed on a fast local server: at most 1% slower than 0.9.2, the middle value of 5 alternating runs. Memory at most +2 MB, processor time at most +2%.
- With slow storage, the whole time is not longer than with 0.9.2.
- Version 0.9.3 (18) in `build.gradle` and `VERSION`; `FluxVersionTest` passes.
- `docs/speed-audit/FINAL-SPEED-REPORT.md` and `PHONE-TEST.md` updated. The phone test: three alternating runs each of Flux and aria2, the same link, then the copied log.
- Push once to the current branch and update the open pull request. **Do not merge.** That needs the user's word "merge".

## REPORT

For each of the 16 problems: repaired or not, by which commit, which test proves it. Then what a real phone still has to show. Do not claim that Flux beats another app: one run each, at different minutes, does not prove that.

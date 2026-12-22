# Large-file speed work: step 1

Baseline: `main` at `23c56c4`. One AI did both the review and the build, so this is **not an independent review**.

## Status

| Check | Result |
|---|---|
| Unit and local HTTP tests | 102 passed (73 existing, unchanged, and 29 new) |
| Compile against Android 34 API | Passed, using Kotlin 1.9.23 (project uses 1.9.24) |
| Gradle build, lint and APK | **NOT RUN** |
| Physical phone, real server, 1DM+ comparison | **NOT RUN** |

Tests ran outside Gradle with OkHttp 4.12.0 compiled from its official source, a newer Okio (3.18.1) and a small JUnit substitute.

## Simulated results

Local server on a 2-core machine. These show that the mechanisms work. They do not predict phone speeds.

| Scenario | Before | After |
|---|---|---|
| Auto, 3 GiB, 100 ms response delay, 20 MB/s per connection (3 runs each) | 43.3–43.5 s, 669–670 requests | 24.6–24.7 s, 89 requests |
| 8 workers, same server (3 runs each) | 25.2–25.3 s, 385 requests | 21.6 s, 91–92 requests |
| Network lost for 8 s | Download failed | Completed |
| Network lost for 60 s | Not run (fails at 8 s) | Completed |
| Server allows 4 connections, 8 requested | Download failed | Completed |
| 14 GiB file, process killed three times | No resume | Resumed each time, every byte correct |

`kill -9` tests a killed app, not sudden power loss.

## Leads

| Lead | Verdict | Action |
|---|---|---|
| L1 No resume | Confirmed | **Fixed.** Checksummed journal, saved every 10 s after flushing data |
| L2 Short outage ends the download | Confirmed by test | **Fixed.** Waits up to 10 minutes after the last useful byte |
| L3 Validator mismatch restarts everything | Confirmed | **Fixed.** Retries, then keeps progress once 64 MiB is stored |
| L4 Expiring links | Confirmed for redirects | **Partly fixed.** Redirects are renewed. A pasted link that expires still needs a new download |
| L5 Single stream has no recovery | Confirmed | **Partly fixed.** One-worker mode can resume for files of 64 MiB or more if the server supports it |
| L6 No background protection | Confirmed | **Partly fixed.** Rotation no longer stops a download. There is still no background service |
| L7 Range size shrinks by percentage | Confirmed | **Fixed** for files of 1 GiB or more |
| L8 Too many requests | Confirmed | **Fixed** for files of 1 GiB or more. A 50 GB fake-clock run needs 100–800 requests |
| L9 Whole-file copy and hash | Confirmed | Open. Still needs about twice the file size free |
| L10 Small reads | Confirmed: 8,192 bytes maximum | **Fixed** for parallel downloads. Writes are batched to 128 KiB |
| L11 Slow workers are left alone | Confirmed in code | Open |
| L12 Slow ramp | Confirmed | **Fixed.** Doubles, with rollback. 4 to 8 took 6 s in simulation |
| L13 Worker caps | Confirmed | **Changed.** Auto may reach 16 on HTTP/1.1 for files of 1 GiB or more. HTTP/2 caps are unchanged |
| L14 Learning saves the starting count | Confirmed | **Fixed.** Resumed and interrupted runs are not learned from |
| L15 Strong ETag required | Confirmed | **Fixed** when there is no ETag and `Last-Modified` is at least 60 s older than `Date` |
| L16 Tail splits drop connections | Not measured | Open |

## File-safety rules

- A journal lists only what is **missing**, and is written after the data is flushed. A stale journal repeats work but never skips it.
- Resume requires the same URL, size, validator and first 256 KiB. Every range is still checked with `If-Range`.
- If the server's answer is ambiguous, Flux stops and keeps the saved data.

## Next steps

1. Background download service, so Android does not stop multi-hour transfers.
2. Write directly to the final location, removing the second copy and half of the space needed.
3. Continue with a newly pasted link when the old one has expired.
4. Replace unusually slow connections.

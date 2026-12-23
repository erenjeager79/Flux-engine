# Work ledger: combining PR #4 and PR #5

One AI performed every role in sequence. These are **not independent reviews**. "Simulation" means a local server on a 2-core machine. "Stand-in" means real Flux code with small replacements for Android classes.

| Step | Main objection | Answer | Tests and result | Verdict |
|---|---|---|---|---|
| 1 Baseline | Counts could hide missing tests | Compared by name later | PR #4: 392 of 500 run locally, all pass. PR #5: 102 pass | Accepted |
| 2 Combine | Two owners of one download could write the same file | `FluxTransferRunner` is the only owner. Screen, service, boot and queue all use it | Every test from both versions is still present; one was renamed | Accepted |
| 3 File safety (M1–M3) | PR #4 could report holes as finished | `missing()` is the only source of coverage. One failed flush ends the attempt | `FluxFalseCoverageTest` fails on PR #4 and passes now. Power loss simulated 12 times | Accepted. The owner's damaged files remain unexplained |
| 4 Engine in the app (M4–M8) | Fast options could stay unused again | The runner starts the same engine that is measured | Runner tests with stand-ins. Speed equals PR #5 in simulation | Accepted |
| 5 Background (M9, M10) | Locks could drain the battery | Held only while data moves, during checking, or for 120 s without data. Released on pause, stop and lost network | Policy tests pass. Service test passes on simulated Android | Accepted, phone proof needed |
| 6 New link (M11) | A different file of equal size | Size, validators, start, end and 6 random samples must match | `FluxNewLinkTest` | Accepted. Differences outside the samples would need a checksum |
| 7 Slow connections (M12) | Replacing could cause a loop or harm HTTP/2 | Strict limits, never HTTP/2, stops after two unhelpful replacements | 84 s against 93 s in simulation, 3 runs each | Accepted |
| 8 Tail (M13) | Splitting closes reusable connections | Measured: a new plan saves about 0.1 s and changes nothing in total | 3 runs each at 3 GiB | **No change**, the plan stays off |
| 9 Updates (M14) | A key must never enter the repository | GitHub secrets, removed after the build. Steps in `SIGNING.md` | The build passes and warns about its temporary signature | Partly done: the owner must create the key |
| 10 Red-team pass | See below | | | |
| 11 GitHub build | It could find what this machine could not | It did: one engine fault and four test faults, all fixed | 590 of 590 pass | Accepted |

## Problems found beyond M1–M14

| Problem | Result |
|---|---|
| A server that closes a **single** connection in the middle ended the download at once | Fixed. It failed after 46 ms before, and now continues. `FluxUnprovenServerTest` |
| With a fixed connection count, a server's limit was hit about 45 times in one download | Fixed. After repeated refusals Flux uses fewer: 7–15 refusals and about 16–21 s instead of 32 s in simulation |
| A redirect that expired before the first block arrived ended the download | Found by the GitHub build and fixed. `redirectThatExpiresBeforeTheFirstBlockIsRenewed` |
| A queued download could be lost if its start was refused | Fixed. It returns to the queue. No automatic test |
| Android may delete unfinished items in Downloads after about 7 days | Flux renews them. Phone proof needed |
| Truncated answers were retried for the whole outage limit | Fixed. Repeated answers without new data end the attempt |

## Decisions that may be questioned

- **`WAKE_LOCK`** was forbidden by a PR #4 test. The assignment requires it, so that test changed. It is listed in the report.
- **Old PR #4 progress** is never continued, because it was not flushed before it was saved. The old file stays until the user deletes it.
- **A 6-hour service limit** applies to apps that target Android 15. Flux targets Android 14. The handler is a precaution.

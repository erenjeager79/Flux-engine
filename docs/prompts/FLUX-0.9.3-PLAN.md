# Flux 0.9.3: plan

One build. Written 25 Dec, before the code. The issue numbers are those of `docs/speed-audit/EVIDENCE.md`.

## A. "Copy speed log", made for analysis

| Step | What | Repairs |
|---|---|---|
| A1 | Take a reading **every second**. Expensive ones (signal, heat, link) every 5 s | 26 |
| A2 | New: network data beside stored data, traffic of other apps, time to connect and time to the first byte of new requests, longest silence, fastest second. Together they separate server, network and phone | 8 |
| A3 | New: every step of the start and of the end in ms | 9, 11 |
| A4 | New: data of each connection number and address, spread between connections, memory for writing | 12, 14 |
| A5 | **Concise by merging, not by cutting:** neighbouring rows with similar speed become one row. A change always keeps its own row. At most 40 rows and 40 events, short codes, columns that are always empty disappear. Goal: under 5,000 characters for each download | 28 |
| A6 | Downloads that were copied before become one line. A long press copies all of them completely | size |
| A7 | Saved data of a continued file is never counted as speed. Empty seconds count | 22, 23 |
| A8 | The running log is written to a file every 30 s. Errors of the log are named in the log | 25, 27 |

## B. Signal and SIM

| Step | What |
|---|---|
| B1 | Signal at the end of the line with the size, and after the end beside the place of the file, with its range |
| B2 | In the log: 5G type (SA or beside LTE), operator, SIM slot, roaming, SINR, RSRQ, Android's own estimate of the line, Wi-Fi signal, band and link speed |
| B3 | `READ_BASIC_PHONE_STATE`: Android grants it without a question. **No** location, number, IMEI or IMSI |

## C. The five points of the picture

| Step | What | Rule before it stays in |
|---|---|---|
| C1 | Wi-Fi + mobile data: a request that Android allows. Roaming is checked in the answer. The reason of a refusal is shown | Test of the request without the forbidden part |
| C2 | "Address is clearly faster" needs real proof: each connection is one vote, and the difference must be larger than chance | Wrong decision with equal addresses in at most 10% of the runs (now 72–100%). An address that is really 3 times slower is still left |
| C3 | Fewer changes of the number of connections while the speed jumps | Clearly fewer changes on the traces of the phone, and no slower than 0.9.2 in the 32 old profiles |
| C4 | Start: connections begin as soon as the server has confirmed the file, not after the first 256 KB | Tests of file safety pass, faster with a slow server |
| C5 | End: slow last pieces are divided and requested again earlier; one save shortly before the end | Shorter end in the test, never a wrong byte |

If a step does not fulfil its rule, it stays out and the report says so.

## D. Safety and delivery

- `missing()` stays the only proof of what is stored. Order: note, flush, save.
- Version 0.9.3 (18). All old tests and the new ones pass on GitHub. Pushed to the open pull request, **not merged**.
- Not in this build: jumping speed, peak, time left (18–21), the downloads list (29) and the buttons (30–32).

## Result

- Done: A1–A8, B1–B3, C1, C4, C5 without the extra save.
- **C2 misses its rule on very uneven lines** (19–31% instead of at most 10%). It stays in, because 0.9.2 was wrong in 97–100% of the same runs.
- **C3 is a small gain** (12% fewer changes).
- Left out: the save shortly before the end. Nothing shows yet that saving is slow. The log now measures it.
- Added: a repair of file safety that a test showed, see the report.


# Debate: speed of 15–55 GB downloads

One AI played every role (A–J) in sequence. These are **not independent reviews**. Simulation means the real scheduler with a simulated network, 30 GB, 10 seeds. Nothing here was measured on a phone.

"Cost" is the simulated median loss of the old version on 15 / 30 / 55 GB in the case where the fault matters. The W costs were measured with at most 16 connections in both versions, so W11 is not mixed in.

## Connections (main subject)

| Lead | Verdict | Cost and reason | Alternatives judged | What could disprove it | Strongest objection |
|---|---|---|---|---|---|
| W1 Several refusals at once collapse Auto | **BUILD** | 162 / 161 / 159 s. A burst is one event, and Auto returns to the count that is really served | Do nothing. Halve once per burst: slower | A server that punishes a quick return | Fewer is more polite. Answer: refusals fall from 92 to 23 where 8 are allowed |
| W2 Slow climb back | **BUILD** | Included in W1. Doubling again, not +1 every 12 s | +2 steps: broke 10 tests earlier | More refusals than before | Large steps overshoot. The trial is undone within seconds |
| W3 One broken connection lowers the target | **BUILD** | 38 / 73 / 123 s with one break per GB, 401 / 766 / 1,234 s with five | Lower after three breaks: still loses | A server that breaks connections as its limit | A break can be a limit. Repeated breaks without any data still count as one |
| W4 6% rule | **BUILD** 1% up to 16, 5% above | Part of W13 | 3%, 0%, -3%: under 2% difference | Extra connections that do quiet harm | Noise can pass 1%. A later comparison removes counts that were faster when lower |
| W5, W6 Judged early, mixed baseline | **BUILD** | Part of W13. Setup time is not judged; median against median | Longer windows only: slower | Trials that never settle | Longer trials cost more if bad. They end after 8 s |
| W7 Needs a "stable" network | **BUILD** (rule removed) | 88 / 88 / 87 s without a limit per connection | Wider band: same fault, later | Wrong choices on very noisy lines | See worst cases below |
| W8 Slower network removes workers | **BUILD** (rule removed) | 22 / 33 / 60 s with Wi-Fi dips | Keep below 30% | A line that is overloaded by Flux itself | Real overload is found by comparing counts |
| W9 Best count never checked again | **BUILD** | 61 / 72 / 72 s after a network change | Fixed timer only | Too many trials | Pauses grow to 60 s, or 240 s above 16 |
| W10 Start and memory | **Partly.** Learning now skips resumed and interrupted runs only | Starting at 16: about 1%, but more refusals and a worse worst case. **REJECT** | Start at the learned count: already so, up to 16 | Phone log with a slow first minute | Every second counts. But the start costs only seconds |
| W11 Limit of 16 | **BUILD: up to 32 in Auto** | Largest gain where each connection is slow, see the report | 24: between both. A switch: most users would never find it | A phone log where 32 is slower, or a site that blocks | Unfair, and some sites may ban. Only HTTP/1.1 files over 1 GB, only for a gain of 5%, back at the first refusals |
| W12 HTTP/2 | **REJECT** more streams | All streams share one TCP connection. A new download starts with HTTP/1.1 | Several HTTP/2 connections | A log that shows HTTP/2 with a low speed | Some servers may only be fast over HTTP/2 |
| W13 Controller | **BUILD** `FluxWorkerSearch` | Won against the old one, a repaired old one, a gradient method and a start at 16 | All four in the same simulator | Phone log with a poor choice | Tuned on the author's own scenarios. True, so only phone logs can confirm it |

**W11 was first rejected.** Role E (server fairness) wanted 16 without evidence. Two facts changed it: 1DM+ publicly offers [32 parts](https://play.google.com/store/apps/details?id=idm.internet.download.manager.plus), and the simulation is 20–50% faster if a connection is slow. Role E won the 5% rule, the longer pauses and the immediate retreat.

## Network

| Lead | Verdict | Reason | Best alternative |
|---|---|---|---|
| N1 One address | **NEEDS PHONE DATA** | Another address can have another ETag, which would end the download, and a broken IPv6 path costs 10 s or more. The log now counts offered and used addresses | Spread new connections if the log shows "1 used of 4" with slow connections |
| N2 Slow connections | **REJECT** a change | With 20% slow servers, 32 connections gain far more (35%) than faster replacement could | A limit of 50% |
| N3 Longer ranges | **REJECT** | 40 s: 0.3% faster on average, 60 s: 0.4%, but 1.9% slower on a lossy line, and more is repeated after a break | 40 s |
| N4 Server habits | **REJECT** a new rule | Existing ranges already restart a speed limit per request. Closed connections are covered by W3 | Shorter ranges if a log shows slowing |
| N5 One connection without a safe identity | **REJECT, veto by the integrity role** | Without a strong ETag or safe date, parts of two versions could be mixed, and samples cannot exclude it. **This may be the largest speed loss that remains**: the only long phone download was such a file | A switch with samples at every border and a checksum from the user |
| N6 Sockets and TLS | **REJECT** | No measured cost. Android sizes receive buffers itself | Profile on the phone |
| N7 HTTP/3, mirrors, Wi-Fi plus mobile | **REJECT** | HTTP/3 needs Cronet (+10.9 MB, speed never measured). Mirrors need the same proven identity. Joining both networks uses mobile data | Mirrors with a checksum |

## Phone

| Lead | Verdict | Reason | Best alternative |
|---|---|---|---|
| P1 Separate writer | **NEEDS PHONE DATA** | Adds a second place where "written" can be wrong. The log now shows the share of time spent writing | One writer with bounded buffers |
| P2 Flushing | **NEEDS PHONE DATA** | 1–3% of the time on the local machine. Logged | Flush by bytes |
| P3 Reserving space | **REJECT** | It can take minutes on 55 GB and shows no gain here | Neighboring ranges |
| P4 Direct or private saving | **Already done** | Direct saving is used where the phone supports it | None |
| P5 Final check | **BUILD** | The beginning is hashed during the download, so only the rest is read afterwards. ARITHMETIC: at 500 MB/s this saves up to 30 / 60 / 110 s of waiting | Publish first, check later: veto by the integrity role |
| P6 Screen off and heat | **NEEDS PHONE DATA** | The log records temperature where Android gives it | Thread priority |
| P7 Work per read | **REJECT** | 32 connections used no more processor time than 16 for the same file on the local machine | Fewer clock reads |
| R1 Internet gone for over 10 minutes | **BUILD** | Continues for up to 24 h. The phone may sleep after 2 minutes | An alarm: not needed, Android reports the network |
| R2 Wi-Fi only | **REJECT, removed by the owner** | It was built, but the owner always chooses Wi-Fi himself. It adds no speed, and its app test had never run | Turn mobile data off |
| R3 Dead connections after a network change | **BUILD** | Closed within 3 s instead of up to 25 s, and the search starts again | None |

## New leads

| Lead | Verdict | Reason |
|---|---|---|
| X1 HTTP 403 as a connection limit ended the download | **BUILD** | Found with the local server. Now it lowers the count while others still download |
| X2 Speed log with a likely limit | **BUILD** | It is the only way to answer the open questions |
| X3 Comparison of 8 and 16 in one download (A-B-B-A) | **BUILD AS A SWITCH, off** | It costs speed on purpose |

## Competitors (public statements only)

- 1DM+: up to [32 parts](https://play.google.com/store/apps/details?id=idm.internet.download.manager.plus). ADM: [16 parts](https://play.google.com/store/apps/details?id=com.dv.adm&hl=en_US).
- IDM: [divides the largest remaining part in half and reuses connections](https://www.internetdownloadmanager.com/support/segmentation.html). Flux does the same near the end.
- aria2: [one connection per server unless told otherwise](https://aria2.github.io/manual/en/html/aria2c.html).
- How 1DM+ chooses or changes its connection count: **UNKNOWN**.

## Disagreements

1. **Speed against fairness (W11).** Speed won, with the limits above.
2. **Speed against file safety (N5).** Safety won. A wrong 26 GB file costs more than a slow one.
3. **Simple repair against a new controller (W13).** The repaired old version was slower in simulation, for example 3,371 s against 2,696 s on a lossy line, so the new one won.

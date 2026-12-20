# Import note — V6.0/V6.1 packages from Google Drive (2026-12-20)

Agent-added record (not a Drive file). The Drive originals in `docs/engineering-v6/`
are left byte-unchanged; this note records how they got here.

## Source

- Folder: https://drive.google.com/drive/folders/1lC02PDP8BxQTeBq7i0CiMHSwW26l6_Ro
- Folder ID: `1lC02PDP8BxQTeBq7i0CiMHSwW26l6_Ro` (21 files)
- Accessed 2026-12-20 via the connected Google Drive connector, at the owner's
  request to access packages "P001 to P20 .txt".
- Destination: `docs/engineering-v6/packages/` for the `.txt` packages (the
  location suggested by the Drive `README.md` and P00 §08), with the canonical
  machine forms at `docs/engineering-v6/` as named in `MANIFEST.txt`.

## Naming: "P001–P20" vs what the folder actually contains

The archive uses two-digit names. There is **no P001/P002… series**; the
correspondence is P001 → `P01.txt`, …, P020 → `P20.txt`, plus `P00.txt`
(the master directive, before P01).

Present in the folder and imported (16 package texts):

| File | Title (short) | Bytes |
|---|---|---:|
| P00.txt | Master Engineering Continuation Directive V6.0 | 11895 |
| P01.txt | Project Memory and Continuation Dossier V6.0 | 17477 |
| P02.txt | Master Engineering Intelligence Protocol V6.0 | 12933 |
| P03.txt | FLUX BURST — startup critical path (T01) | 17552 |
| P04.txt | FLUX ADAPTIVE V2 — discovery/saturation (T02–T04) | 19694 |
| P05.txt | FLUX RANGE V2 — duration-targeted segmentation (T05) | 15144 |
| P06.txt | FLUX FINISH — slow-tail redistribution (T06) | 19325 |
| P07.txt | FLUX TRANSPORT — connection/HTTP/network (T07) | 11339 |
| P08.txt | FLUX BUFFER — memory/storage/backpressure (T08) | 12029 |
| P09.txt | FLUX LEARN V2 — local performance intelligence (T09) | 11769 |
| P10.txt | FLUX BENCH — scientific measurement (T10) | 11534 |
| P11.txt | FLUX LAB — simulation and fault injection (T11) | 17845 |
| P12.txt | FLUX CONTROLLER — lifecycle/concurrency (T12) | 18003 |
| P13.txt | FLUX RECOVERY — persistence/crash recovery (T13–T14) | 18688 |
| P14.txt | FLUX BACKGROUND — Android execution (T15) | 13242 |
| P16.txt | FLUX INTERFACE — professional Android UX (T17–T18) | 17210 |
| P17.txt | FLUX ADVANCED TRANSPORT — Cronet/HTTP-3/native (T19) | 12344 |
| P15.txt | FLUX STORAGE — recoverable publication & integrity (T16) | 18706 |
| P18.txt | FLUX ENGINEERING GUARDIAN — verification/debugging (automation) | 17448 |
| P19.txt | MASTER INTEGRATION & DELIVERY CONTRACT (T20) | 19283 |
| P20.txt | Integration Amendment V6.1 — cross-system corrections | 20456 |

Post-import supplements: **P15.txt**, **P16.txt**, **P17.txt**, **P18.txt**,
and **P19.txt** were not in the Drive folder. The owner delivered their full
texts in chat on 2026-12-20 (after `MANIFEST.txt` was written); they are
archived here as supplied, with only the chat client's markup normalized
(auto-links `[x](http://…)` back to plain names/URLs, code fences removed).
They are the supplements beyond the 21 Drive files — everything else in
this folder is byte-identical to the Drive archive. P17 was delivered
twice in chat; the two copies are token-identical (verified by
whitespace/numbering-normalized diff), so per the P03/P11 duplicate
precedent a single canonical copy is kept — the second, cleaner-formatted
delivery (12,344 bytes). P19's delivered text ends at §20 ("Continue
through the roadmap") with no END marker in the delivery; archived
exactly as supplied — if a trailing line/marker was lost in transit it
can be appended on re-delivery.

Archive complete (2026-12-20): with P15 delivered in chat, all 21 package
texts (P00–P20) are now present in this folder — 16 byte-exact Drive files
(P00–P14, P20) plus 5 owner-supplied chat supplements (P15–P19). Nothing
was fabricated; P15's publication design remains additionally corrected by
P20 (§01–§07) where they conflict.

Historical note: at Drive-import time P15–P19 were NOT ARCHIVED per
`MANIFEST.txt` (their delivered text was no longer present in the archiving
session's context). They were re-delivered by the owner in chat on
2026-12-20 and archived as supplements, one per commit.

## Also imported (canonical machine forms + archive records)

| File | Bytes |
|---|---:|
| MANIFEST.txt | 4529 |
| README.md (Drive folder readme, now docs/engineering-v6/README.md) | 1988 |
| SPEC-DIGEST.md | 22480 |
| backlog.yaml | 20414 |
| packages.index.yaml | 9559 |

Total: 21 files, matching the 21 files in the Drive folder. Nothing added,
nothing omitted, nothing edited. `CHECKSUMS.md5` (same folder) lists the MD5
of every imported file; `md5sum -c CHECKSUMS.md5` from `docs/engineering-v6/`
verifies all 21 — plus the post-import P15–P19 supplements (26 entries).

## One stale statement in the Drive files, left untouched on purpose

Drive `README.md` and `packages.index.yaml` (`verbatim_archived: false`) say
verbatim package text is not stored in the repository. Those files were
created 2026-12-20 20:34Z; the `P00.txt`–`P20.txt` archive files were uploaded
20:36–20:44Z, after them. The owner's 2026-12-20 request to access/import the
txt packages therefore post-dates that decision, and this import supersedes
it in this repo only. The Drive files themselves were not rewritten.

## Fidelity

The package `.txt` files are, by their own notices and `MANIFEST.txt`,
RECONSTRUCTIONS from the delivered conversation messages (whitespace
normalized; P03 duplicate and P11 double delivery collapsed to one canonical
copy each) — not original bytes. The authoritative text remains the original
delivered messages. This import preserves the archived Drive bytes exactly;
it does not upgrade their fidelity.

## Verification performed

- Every import's byte size matches the Drive listing size exactly.
- Transcribed copies of the 19 text/markdown files were MD5-compared against
  `download_file`-staged Drive copies: all 19 identical, byte for byte.
- `backlog.yaml` and `packages.index.yaml` were installed directly from the
  staged Drive bytes (no text extraction exists for YAML).
- `md5sum -c CHECKSUMS.md5`: all 21 files OK.
- YAML parse-check: UNVERIFIED in this sandbox (no YAML parser/JDK present);
  files are byte-exact Drive copies, so this is a tooling gap, not a content gap.

Nothing here is evidence of implementation (per MANIFEST/README/`SPEC-DIGEST.md` §6):
implementation status lives in `backlog.yaml` and advances only with CI runs,
named test suites, or owner device reports.

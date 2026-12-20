# FLUX — Engineering V6 working memory

Derived from the 20 received engineering packages (P00–P19). Read in this order:

1. **`SPEC-DIGEST.md`** — the rules: invariants, component map, policy contracts, lifecycle,
   measurement, evidence ladder, delivery sequence, known conflicts, blockers.
2. **`backlog.yaml`** — the work: tasks `F0.1 … F8.5` with dependencies, deliverables, evidence
   class (`CI` / `L1` / `L2` / `L3`) and status.
3. **`packages.index.yaml`** — the trace: package → digest sections → backlog tasks, plus
   reference-code inventory.

## What is *not* here

The verbatim text of Packages 00–19 is **not** stored in this repository. Storing it would mean
re-transcribing ~35 000 words from the conversation, which is neither reliable (transcription
risk) nor useful (the digest is the working form). If verbatim archival is required, the safest
path is to drop the original package files into `docs/engineering-v6/packages/` from the source
they were authored in, and add a checksum per file to `packages.index.yaml`.

## Rules for keeping this memory honest

- Nothing in this folder is evidence of implementation. Status lives in `backlog.yaml` and must
  match the CI run / test report / artifact it cites.
- A task moves to `COMPILED` only with a green run id; to `INTEGRATION TESTED` only with the named
  L2 suite; to `DEVICE VERIFIED` only with an owner report. `UNVERIFIED` is never softened.
- When a package requirement is contradicted by measured evidence, record the contradiction in
  `SPEC-DIGEST.md` §8 and change the backlog — do not silently edit the digest to match code.

## Location note

These files currently live on the session branch `arena/272ac981-flux` of `erenjeager79/Flux`,
pending the repository decision. If the engineering target is confirmed as
`erenjeager79/Flux-engine`, they move to `docs/engineering-v6/` there unchanged
(plus `AGENTS.md` pointer) and this copy is removed to avoid two competing memories.

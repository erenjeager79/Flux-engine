# FLUX — Recovery & Troubleshooting (F0.4)

Consolidated pointer doc. Operational detail lives in the
records cited; this file exists so the path is findable.

## CI / build recovery

- **Run queued >15 min (public-repo backlog):** `gh run
  cancel <id>` then `gh workflow run build.yml --ref
  arena/66a6870b-flux-engine`. Used successfully many times.
- **~15 s failure:** treat as transient once — re-dispatch
  before diagnosing. (Example: run `50776820571` failed in
  31 s at Gradle start with no code defect; immediate
  re-dispatch at `e8cc79f` went fully green.)
- **Test failure diagnosis:** the regression step emits
  each JUnit failure as a `::error::` annotation (Checks
  API readable); tables also land in the step summary and
  the `FLUX-Engineering-Report` artifact.
- **Compile/config failure diagnosis:** the diagnostics
  step emits `^e:` lines and the "* What went wrong" block
  as annotations — failure runs only.
- **Sandbox egress:** artifact/log blob hosts are NOT
  reachable from the agent environment. Evidence channel =
  GitHub API (check-runs, annotations, artifact metadata).
  The owner downloads artifacts from the Actions run page.

## Repository recovery (agent-side lesson)

- After a workspace restore, uncommitted restored files
  can reappear over committed state. Recovery used once:
  fetch remote tip, `git reset --soft` + `git reset
  --mixed` to the known-good commit, then re-apply only
  intended changes. Do NOT re-add/recommit restored files.
  Evidence: F4.7-era repair; final green run `50715688046`.

## Data-integrity recovery (product behaviour)

- Room schema is fail-closed: no destructive-migration
  fallback is ever configured. A schema change requires an
  explicit tested migration.
- Pause with checkpoint failure stays PAUSING (never lies
  PAUSED) and preserves the last proven checkpoint
  (`FluxTaskProtocol`).
- Crash-injection invariants are proven at 15 termination
  points (`FluxCrashInjectionTest`, F4.10).
- Learned profiles/history are clearable in-app
  (Clear learning / Clear history). Uninstall wipes
  app-private Room/DataStore state and is final
  (`allowBackup=false`).

## Signing recovery

- Debug-signed engineering builds only. Across CI runs the
  runner debug keystore differs, so `adb install -r` over
  an older build can fail with signature mismatch →
  uninstall then install. A stable release identity is an
  owner-held F8.5 decision; its fingerprint will be
  recorded in `F8.4-DELIVERABLES.md` when it exists.

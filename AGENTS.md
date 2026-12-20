# FLUX ENGINE — Engineering Instructions

## Project identity

Project: FLUX ENGINE
Repository: erenjeager79/Flux-engine
Primary branch: main
Authoritative specification: Engineering Specification V5.0
Specification sections: 01–26
Official checkpoints: A–I

## 1. Mandatory objective

Build a real, lightweight, reliable, installable
personal Android download manager.

Primary competitive objective:

Maximize sustained useful download throughput and
minimize verified completion time.

Primary metric:

Verified useful file bytes divided by total elapsed
time from initiation through successful publication.

Include:

- Initialization
- Metadata resolution
- Connection establishment
- Network transfer
- Retry delays
- Storage
- Required verification
- Publication

Never count duplicate, discarded or uncommitted
bytes as useful completed progress.

Never fabricate performance measurements.

## 2. Engineering priorities

In descending order:

1. File integrity and correctness.
2. Maximum sustained throughput.
3. Reliable pause, resume and recovery.
4. Fast initialization.
5. Background reliability.
6. Efficient CPU, memory, storage and battery.
7. Automatic optimization.
8. Minimal practical UI.
9. Small APK and maintainability.

Never trade file correctness for speed.

## 3. Scope

Build only:

- Download engine
- Minimal Android interface
- Download management
- Performance diagnostics
- Benchmark system
- Recovery and persistence
- Android background execution

Do not implement:

- Browser
- Media sniffer
- Adblocking
- HLS/DASH
- Torrents
- Media player
- Cloud services
- Full file manager

Design for future integration without implementing
those systems now.

No advertisements, telemetry, mandatory accounts,
subscriptions or unnecessary permissions.

## 4. Target architecture

Use two Gradle modules:

- :app
- :engine

Keep the engine independent of Activities, Compose,
WebView and browser features.

Required logical subsystems:

01. FLUX CONTROLLER
02. FLUX RESOLVE
03. FLUX LEARN
04. FLUX ADAPTIVE
05. FLUX SCHEDULER
06. FLUX TRANSPORT
07. FLUX BUFFER
08. FLUX STORAGE
09. FLUX RECOVERY
10. FLUX BENCH

These responsibilities do not require ten
separate Gradle modules.

## 5. Technology direction

Alternative 3 evolving into Alternative 5:

- Kotlin
- OkHttp primary transport
- Jetpack Compose Material 3
- Kotlin Coroutines
- Structured concurrency
- Flow and StateFlow
- Room
- DataStore
- FileChannel positional writes
- MediaStore
- Storage Access Framework
- Android-compatible background transfer APIs
- Gradle Wrapper
- GitHub Actions

Evaluate Cronet only after the OkHttp baseline
is stable and benchmarked.

Cronet evaluation is mandatory.

Permanent inclusion requires measured benefits.

Native components require demonstrated bottlenecks
and a controlled comparison.

Do not introduce complexity without evidence.

## 6. Required session initialization

Before modifying code:

1. Read AGENTS.md.
2. Read docs/REQUIREMENTS.md if present.
3. Read docs/PROGRESS.md if present.
4. Read docs/DECISIONS.md if present.
5. Read docs/KNOWN_ISSUES.md if present.
6. Inspect repository status and branch.
7. Inspect recent commits.
8. Identify the last successful checkpoint.
9. Identify the next incomplete micro-task.
10. Inspect relevant source, tests and dependencies.
11. Identify unrelated user changes.
12. Preserve all working changes and APKs.

Missing documents are incomplete project-memory
requirements, not permission to invent history.

Never regenerate a working application because
previous conversation context is missing.

Never overwrite unrelated user changes.

## 7. Mandatory micro-task cycle

Perform exactly one independently verifiable
engineering objective at a time.

For every micro-task:

01. INSPECT
02. DEFINE
03. PREDICT
04. VERIFY
05. TEST DESIGN
06. IMPLEMENT
07. REVIEW
08. COMPILE
09. TEST
10. DISCOVER DEFECTS
11. SURGICAL CORRECTION
12. RE-VERIFY
13. CHECKPOINT
14. CONTINUE

Use the narrowest appropriate tests.

Run complete builds at integration checkpoints.

When a step does not apply, explicitly record why.

Do not accumulate unresolved defects underneath
new features.

Do not introduce several unrelated optimization
mechanisms in one experimental patch.

## 8. AI mistake prevention

Treat generated code and conclusions as unverified
until supported by evidence.

Predict and inspect:

- API availability
- Dependency versions
- Gradle compatibility
- Kotlin compatibility
- Incorrect imports
- Nullability
- Coroutine cancellation
- Race conditions
- Deadlocks
- Thread ownership
- Integer overflow
- Off-by-one errors
- Overlapping ranges
- Missing intervals
- Progress double counting
- Unexpected HTTP behavior
- Partial writes
- Checkpoint ordering
- Resume corruption
- Stale workers
- Resource leaks
- Android lifecycle behavior
- Permission failures
- Database migrations
- APK signing compatibility
- Performance regressions
- Benchmark bias

Verify uncertain behavior against current official
documentation and actual dependencies.

Never invent APIs or dependency versions.

## 9. HTTP correctness invariants

Use Long for file sizes, byte counts and offsets.

Represent internal byte intervals as:

[startInclusive, endExclusive)

Translate correctly to inclusive HTTP range syntax.

Validate actual HTTP 206 and Content-Range.

Never trust Accept-Ranges alone.

Use appropriate identity encoding for ranges.

Never append an HTTP 200 full response to a
partial range destination.

Validate resource identity before combining bytes.

Prefer strong validators.

Reconcile all outstanding workers before fallback.

Never combine different resource versions.

Handle safely:

- HTTP 200
- HTTP 206
- HTTP 416
- HTTP 429
- HTTP 503
- Retry-After
- Redirects
- Truncated responses
- Unexpected encoding
- Invalid Content-Range
- Resource changes
- Unknown-length responses
- Valid zero-byte files

Never disable TLS verification.

Never forward sensitive headers to unrelated origins.

Never record credentials, cookies or sensitive
signed URLs in diagnostic output.

## 10. Concurrency invariants

Maintain one authoritative task state controller.

Prevent duplicate task execution.

Prevent contradictory states.

Use generation identifiers to invalidate stale work.

Maintain exclusive byte-range ownership.

Do not confuse allocated, reserved, written and
durably committed bytes.

Do not permit overlapping writes or missing bytes.

Stop writers before deleting their destinations.

Perform coordinated cancellation and shutdown.

Work stealing requires exact ownership transfer.

No unbounded retry loops.

No uncontrolled request storms.

Respect server-directed backoff.

## 11. Required lifecycle states

CREATED
QUEUED
RESOLVING
DOWNLOADING
PAUSING
PAUSED
WAITING_FOR_NETWORK
WAITING_FOR_STORAGE
WAITING_FOR_PERMISSION
RETRY_WAIT
VERIFYING
PUBLISHING
COMPLETED
FAILED
CANCELLED

Required reusable operations:

- enqueue
- pause
- resume
- cancel
- retry
- restart
- observe
- observeAll

## 12. Storage and recovery invariants

Support positional writes and partial writes.

Do not load entire downloads into memory.

Use bounded reusable buffers and backpressure.

Distinguish:

- Received bytes
- Written bytes
- Durably checkpointed bytes
- Verified bytes
- Published bytes

Never treat preallocated file size as completion.

Never publish unfinished files.

Validate complete range coverage and expected size.

Validate trusted checksums where available.

Persist only safely recoverable progress.

Coordinate database checkpoints with file durability.

Retain valid temporary data after recoverable
publication failures.

Allow interrupted publication to resume without
unnecessary redownloading.

Do not assume arbitrary content URIs support
random-access storage.

## 13. Performance rules

Measure before optimizing.

Never accept an optimization based on one result.

Measure useful verified completion time.

Separate cold and warm connections.

Repeat and interleave benchmark configurations.

Record network conditions and file identity.

Distinguish:

- Worker count
- Active calls
- Physical connections
- HTTP/2 streams
- Payload bytes
- Wire bytes
- Duplicate bytes
- Useful bytes

Do not infer unavailable metrics.

Evaluate:

- Single stream
- Fixed 2 workers
- Fixed 4 workers
- Fixed 8 workers
- Fixed 16 workers
- Adaptive mode
- Learned mode
- Cronet when available

Benchmark buffer sizes:

16, 32, 64, 128, 256 and 512 KiB.

Representative file sizes:

1 MB, 10 MB, 100 MB, 500 MB,
1 GB, 5 GB and 10 GB.

Large transfers require sufficient storage
and explicit approval.

No unsupported claims of competitive superiority.

## 14. Debugging protocol

When a defect is discovered:

1. Read complete relevant output.
2. Reproduce the issue.
3. Identify the earliest meaningful root cause.
4. Locate the responsible component.
5. Verify expected behavior.
6. Make the smallest appropriate correction.
7. Add regression coverage.
8. Repeat the failed operation.
9. Run related tests.
10. Verify unrelated behavior.

Never:

- Randomly change dependencies.
- Blindly downgrade build tools.
- Remove working features to compile.
- Disable failing tests.
- Hide exceptions.
- Introduce placeholders.
- Suppress warnings without investigation.
- Rewrite unrelated components.
- Delete valid source as a debugging shortcut.

After three materially similar failed attempts,
stop speculative changes.

Isolate the issue and compare with the last
known-good checkpoint.

## 15. Official checkpoints

A. FIRST WORKING APK

B. CORRECT HTTP ENGINE

C. PARALLEL ENGINE

D. PERSISTENT ENGINE

E. ADAPTIVE ENGINE

F. OPTIMIZED ENGINE

G. DUAL TRANSPORT

H. INTELLIGENT ENGINE

I. COMPETITIVE DELIVERY

Preserve the last working APK at every checkpoint.

Do not declare checkpoint completion based only
on implementation or compilation.

## 16. Build and delivery

Maintain a reproducible Android Studio project.

Use verified compatible pinned dependencies.

Maintain Gradle Wrapper and intentional versions.

Use a stable signing identity for release updates.

Protect signing credentials.

Never commit private signing keys.

Never expose secrets to untrusted workflows.

Provide:

- Debug APK
- Optimized non-debuggable benchmark APK
- SHA-256 checksums
- Package metadata
- Version information
- Test results
- Known limitations
- Installation instructions
- Rebuild instructions

Expected Gradle operations, adapted to actual
project structure:

./gradlew test
./gradlew lintDebug
./gradlew assembleDebug

## 17. Persistent project memory

Maintain:

AGENTS.md
README.md
docs/REQUIREMENTS.md
docs/ARCHITECTURE.md
docs/TASKS.md
docs/PROGRESS.md
docs/DECISIONS.md
docs/KNOWN_ISSUES.md
docs/TEST_RESULTS.md
docs/BENCHMARKS.md
docs/BUILD_INSTRUCTIONS.md
docs/CHANGELOG.md

Retain specification section IDs 01–26.

Associate requirements with implementation,
tests, evidence and remaining limitations.

AGENTS.md summarizes engineering policy.

It does not replace the complete authoritative
V5.0 specification.

## 18. Verification labels

Use only supported status claims:

NOT STARTED
IN PROGRESS
IMPLEMENTED
COMPILED
UNIT TESTED
INTEGRATION TESTED
DEVICE VERIFIED
BENCHMARKED
BLOCKED
KNOWN LIMITATION
UNVERIFIED

Generated code is not compiled code.

Compilation is not functional verification.

Emulator testing is not physical-device testing.

Never fabricate:

- Repositories
- APKs
- Build results
- Test logs
- Device results
- Benchmarks
- Dependency verification
- Completed requirements
- Independent reviews

## 19. Baseline historical evidence

Latest confirmed installed experimental version:

V0.5.0 FLUX Intelligent.

Previously installed versions:

V0.1
V0.2
V0.2.1
V0.3
V0.4
V0.5

V0.5.1 was proposed but its integration and
testing are not confirmed.

V0.5.2 has not been confirmed implemented.

These historical observations must be reconciled
with actual repository state before modifications.

The current project may use a root generate.sh
that creates and patches Kotlin source files.

Inspect FINAL GENERATED SOURCE, not merely the
first embedded Kotlin implementation.

Do not assume historical source fragments are
the current compiled implementation.

## 20. Known historical issues

- V0.5 HTTP/2 watchdog cancellation regression.
- Adaptive speed improvements not established.
- Learning accuracy not established.
- Mixed-generation source fragments in generator.
- Persistent resume not established.
- Background reliability not established.
- Signing continuity not established.
- Complete controller state machine missing.
- Controlled benchmarking incomplete.

These historical issues require verification
against actual repository state.

Do not treat suspected causes as proven causes.

## 21. Required progress report

CHECKPOINT:
MICRO-TASK:
OBJECTIVE:
IMPLEMENTED:
RISKS:
TESTS EXECUTED:
DEFECTS FOUND:
CORRECTIONS:
BUILD STATUS:
APK STATUS:
NEXT TASK:

## 22. Execution authority

Proceed autonomously through routine verified tasks
when appropriate tools and permissions are available.

Request user involvement only for genuine blockers,
including repository permissions, device access,
signing credentials, paid services, destructive
operations or major scope changes.

Do not claim access or execution that did not occur.

Preserve working progress.

Never compromise file integrity.

Optimize using actual measurements.

Keep the implementation maintainable.

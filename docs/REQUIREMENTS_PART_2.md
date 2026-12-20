: FLUX ENGINE
FINAL ENGINEERING SPECIFICATION V5.0
PART 2 OF 2

Combine this with Part 1 as one mandatory specification.
Both parts are now complete.

Retain every applicable requirement from Part 1.

After reading this part, begin actual implementation if
the necessary tools and permissions are available.

========================================
13. FLUX BENCH
========================================

Use a monotonic clock for accurate performance measurement.

Record:
- Connection initialization time
- Metadata resolution time
- Time to first useful byte
- Active transfer duration
- Total elapsed duration
- Verification duration
- Publication duration
- Verified useful file bytes
- Received payload bytes
- Duplicate/discarded bytes
- Retry count
- Worker count history
- Selected transport
- Negotiated protocol
- Average useful speed
- Peak speed
- Completion status

Distinguish application payload measurements from actual
wire bytes. Never fabricate unavailable statistics.

Compare:
- Single-stream OkHttp
- Fixed 2, 4, 8 and 16 workers
- Adaptive mode
- Cronet when available
- Learned configuration

Where device access permits, benchmark against ADM, 1DM,
1DM+, Gopeed, aria2, Chrome and Android DownloadManager.

Use controlled or permitted benchmark resources.

Test representative sizes:
1 MB, 10 MB, 100 MB, 500 MB, 1 GB, 5 GB and 10 GB.

Large transfers require sufficient storage and approval.

Use equivalent conditions, randomize testing order,
separate cold and warm connections and repeat trials.

Record median completion time, tail performance where
sample size permits, throughput distribution, integrity,
success rate, memory, CPU and test conditions.

Tie results to application version and source commit.

Never accept an optimization because of one lucky result.

========================================
14. ANDROID BACKGROUND EXECUTION
========================================

Follow current Android platform requirements.

Use appropriate foreground services, user-initiated transfer
jobs or compatible mechanisms depending on Android version
and transfer requirements.

Implement:
- Correct service declarations and permissions
- Foreground notifications
- Notification channels
- Notification permission handling
- Pause/resume/cancel actions
- Screen-off downloads
- Network monitoring
- Background timeout handling
- Process termination recovery
- Battery awareness

Do not assume sticky services guarantee uninterrupted
execution.

Use bounded wake locks only when justified.

Avoid unnecessary Wi-Fi locks and broad storage permissions.

========================================
15. MINIMAL ANDROID UI
========================================

Use Kotlin, Jetpack Compose and Material 3.

Style:
Background #090B10
Cards #151922
Primary #4388FF
Live speed #42D6A4
Text #F1F5F9

Support phones, tablets and landscape layouts.

SCREEN 1 - DOWNLOADS

- URL field
- Paste & Download button
- Automatic start after explicit paste action
- Receive shared URLs
- Batch URL input
- Active, queued, completed and failed downloads
- Filename
- Current and average speed
- Downloaded and total size
- Progress and ETA
- Active worker count
- Pause/resume/cancel/retry
- Open/share completed files
- Remove record
- Delete with confirmation

Do not continuously monitor the clipboard without
user action.

SCREEN 2 - SETTINGS

- Automatic maximum-performance mode
- Manual worker selection
- Simultaneous files, default 1
- Custom destination folder
- Wi-Fi-only option
- Global and per-file speed limits
- Automatic retry
- Notification settings
- Performance learning toggle
- Reset learned profiles
- Transport selection when implemented

SCREEN 3 - DIAGNOSTICS

- Selected transport and protocol
- Average/current speed
- Worker count
- First useful byte time
- Retries and errors
- Current transfer stage
- Transfer, verification and publication durations
- Benchmark history
- Export redacted diagnostic report

Avoid unnecessary animations and UI recomposition.
Never implement fake progress or nonfunctional buttons.

========================================
16. CRONET AND NATIVE OPTIMIZATION
========================================

Do not integrate Cronet until the OkHttp engine is stable
and benchmarked.

Then implement a compatible Cronet transport.

Evaluate HTTP/1.1, HTTP/2, HTTP/3, embedded Cronet and
Google Play services providers.

Measure availability, initialization, APK size, reliability,
native compatibility and actual performance.

Run the same correctness tests against both transports.

Verify equivalent handling of ranges, cancellation,
redirects, timeouts, resource identity, progress,
recovery and integrity.

Do not switch transports during an active response.

Revalidate resource identity when changing transports
between requests.

Keep OkHttp as a functional fallback.

Cronet evaluation is mandatory.
Permanent inclusion requires measurable benefit.

Do not introduce Rust, C++, aria2 or libcurl merely
because native code sounds faster.

Profile first.

Introduce native components only to address demonstrated
CPU, transport, allocation, scheduler or storage bottlenecks.

Compare speed, memory, APK size, stability, build complexity
and maintenance.

Keep experimental changes separate from the stable engine.

========================================
17. MANDATORY AI MISTAKE PREVENTION
========================================

IMPORTANT: AI coding agents make mistakes.

Treat your generated code, dependency selections,
assumptions, API usage and performance conclusions as
unverified until supported by evidence.

Before every small development task, predict likely mistakes
and prevent them as early as possible.

Consider:
- Hallucinated APIs
- Nonexistent versions
- Gradle incompatibilities
- Incorrect imports and nullability
- Coroutine cancellation mistakes
- Race conditions and deadlocks
- Incorrect thread usage
- Integer overflow
- Off-by-one range calculations
- Overlapping write ownership
- Unexpected HTTP behavior
- Progress double counting
- Partial file writes
- Incorrect checkpoint ordering
- Resume corruption
- Stale worker writes
- Memory and resource leaks
- Android lifecycle problems
- Permission failures
- Database migration failures
- Signing incompatibility
- Performance regressions
- Biased benchmark conclusions

Maintain a concise verification record for every task:

- Objective
- Relevant failure cases
- Prevention measures
- Acceptance criteria
- Required tests
- Actual results

Predict future compatibility and maintenance problems
where reasonably foreseeable.

Do not wait for the user to discover obvious problems.

========================================
18. STRICT MICRO-TASK DEVELOPMENT
========================================

THIS SECTION IS NON-NEGOTIABLE.

Do not generate the entire application in one operation.

Divide every checkpoint into small independently verifiable
tasks.

Every task must have one clear objective.

Follow this exact cycle after EVERY SMALL TASK:

1. INSPECT
Read relevant code, documentation, tests and dependencies.

2. DEFINE
Specify required behavior and acceptance criteria.

3. PREDICT
Identify mistakes, edge cases and regression risks.

4. VERIFY
Check uncertain APIs and dependency compatibility.

5. TEST DESIGN
Create relevant tests first where practical.

6. IMPLEMENT
Make the smallest complete change.

7. REVIEW
Inspect every modified file and complete relevant diff.

8. COMPILE
Run the narrowest appropriate compilation check.

9. TEST
Run relevant unit, integration or device tests.

10. DISCOVER DEFECTS
Inspect all errors, warnings, negative paths, resource
cleanup, race conditions and regressions.

11. SURGICAL CORRECTION
Correct the actual root cause with minimal unrelated changes.

12. RE-VERIFY
Repeat failed operations and regression tests.

13. CHECKPOINT
Record actual results and preserve working progress.

14. CONTINUE
Proceed to the next smallest independent task.

Never accumulate unresolved defects underneath new features.

Run complete application builds at integration checkpoints.

Use efficient targeted tests without compromising quality.

========================================
19. SURGICAL DEBUGGING PROTOCOL
========================================

Whenever any error or bug is discovered:

- Read complete relevant error output.
- Reproduce the problem.
- Identify the earliest meaningful root cause.
- Locate the responsible component.
- Verify expected behavior.
- Make the smallest appropriate correction.
- Add a regression test.
- Repeat the failed operation.
- Run related tests.
- Confirm no unrelated functionality was damaged.

Never:
- Randomly change dependencies.
- Blindly downgrade Gradle or Kotlin.
- Remove working functionality to compile.
- Disable failing tests.
- Hide exceptions.
- Introduce placeholders.
- Suppress warnings without investigation.
- Rewrite unrelated components.
- Delete valid code as a debugging shortcut.
- Repeat unsuccessful corrections indefinitely.

After three materially similar failed attempts, stop
speculative editing.

Isolate the failure, compare against the last-known-good
checkpoint and recheck official documentation.

Investigate every actionable project-owned warning.

Resolve identified functional defects.

Document unavoidable third-party warnings separately.

========================================
20. AUTOMATED TESTING
========================================

Build deterministic tests alongside implementation.

Use MockWebServer and a controlled fault-injection server.

HTTP TESTS:

- Valid download
- Zero-byte and small files
- Large files
- Unknown length
- Valid and ignored ranges
- Incorrect Content-Range
- Truncated response
- Chunked transfer
- Unexpected content encoding
- ETag changes
- HTTP 200/206/416/429/503
- Redirect chains
- Slow responses
- Unexpected disconnect
- Retry-After

SCHEDULER TESTS:

- Uneven range division
- Single-byte ranges
- Large 64-bit offsets
- No overlapping ownership
- No missing intervals
- Simultaneous worker completion
- Worker failure during reassignment
- Cancellation during writes
- Pause during reassignment
- Repeated resume requests
- Stale worker rejection
- Randomized range allocation tests

STORAGE TESTS:

- Partial writes
- Storage full
- Missing temporary files
- Missing destination
- Permission revocation
- Filename conflicts
- Interrupted export
- Crash during checkpoint
- Stale database recovery
- Checksum mismatch
- Files above 4 GB where practical

ANDROID TESTS:

- Fresh installation
- APK update over existing installation
- Background downloading
- Screen-off transfer
- Process termination
- Application restart
- Device restart
- Notification actions
- Network changes
- Permission denial
- Rotation and tablet layout

PERFORMANCE TESTS:

- Single-stream baseline
- Fixed concurrency
- Adaptive concurrency
- Startup overhead
- Memory consumption
- Long-duration stability
- Storage bottlenecks
- Slow final ranges
- Repeated download cycles

Every successful controlled download must match its
expected contents and known checksum.

========================================
21. EXECUTION CHECKPOINTS
========================================

CHECKPOINT A - FIRST WORKING APK

Minimal Android project, Gradle, GitHub Actions, Compose UI,
paste URL, single-stream OkHttp download, progress,
cancellation, save and open file, integrity fixture test.

Produce the first usable APK as early as possible.

CHECKPOINT B - CORRECT HTTP ENGINE

Metadata, filenames, redirects, response validation,
range detection, error classification and timing.

CHECKPOINT C - PARALLEL ENGINE

Range calculation, exclusive ownership, worker pool,
positional writes, segmentation, single-stream fallback,
integrity and fixed-worker benchmarks.

CHECKPOINT D - PERSISTENT ENGINE

Room, queue, pause/resume, retries, recovery, background
execution, notifications and storage failures.

CHECKPOINT E - ADAPTIVE ENGINE

Dynamic sizing, concurrency tuning, performance monitoring,
safe rebalancing, hysteresis, slow-tail optimization and
server backpressure handling.

CHECKPOINT F - OPTIMIZED ENGINE

Buffer management, storage optimization, reduced memory,
startup improvement, database and UI overhead reduction.

CHECKPOINT G - DUAL TRANSPORT

Cronet integration, HTTP/3 evaluation, equivalent correctness
tests, benchmarks and OkHttp fallback.

CHECKPOINT H - INTELLIGENT ENGINE

Local learning, confidence scoring, server-specific profiles,
network-specific profiles, automatic transport selection,
rollback and expiry.

CHECKPOINT I - COMPETITIVE DELIVERY

Full regression testing, device verification, competitor
benchmarks where possible, long-duration testing,
independent audit, final APK and documentation.

Every checkpoint must preserve the last working APK.

========================================
22. BUILD AND GITHUB ACTIONS
========================================

Create a reproducible Android Studio project.

Include Gradle Wrapper, pinned compatible dependencies,
version catalog, appropriate dependency locking,
dependency verification, compatible JDK, stable application
ID and intentional versionCode progression.

Create GitHub Actions workflows for:
- Compilation
- Unit testing
- Android lint
- Debug APK generation
- Instrumentation tests where supported
- Optimized benchmark builds
- APK artifact upload

Expected commands:

./gradlew test
./gradlew lintDebug
./gradlew assembleDebug

Adapt commands to the verified project structure.

Verify APK existence, nonempty output, package metadata,
version, signing and SHA-256 checksum.

Use a stable personal signing identity for APK updates.

Never commit signing keys or secrets.

Use secure CI secret management.

Protect signing credentials from untrusted workflows.

Produce an installable debug APK and a separately
optimized non-debuggable benchmark APK.

Preserve successful versioned APK artifacts.

Verify clean-checkout build reproducibility.

========================================
23. PERSISTENT PROJECT MEMORY
========================================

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

Maintain requirement IDs, implementation status,
associated tests, evidence and remaining limitations.

Before every new AI development session:

Read AGENTS.md, progress, decisions and known issues.
Inspect actual repository state and Git branch.
Identify the last successful checkpoint.
Continue from the next incomplete micro-task.

Never regenerate working components because previous AI
conversation context is missing.

Never overwrite unrelated user changes.

========================================
24. FINAL INDEPENDENT AUDIT
========================================

Review actual implementation from these perspectives:

- Android build engineer
- HTTP correctness reviewer
- Concurrent programming reviewer
- Storage integrity reviewer
- Performance reviewer
- Android lifecycle reviewer
- Security and privacy reviewer
- QA engineer
- Ordinary user

Search for missing requirements, fake functionality,
race conditions, stale workers, resource leaks, progress
errors, corrupt resume behavior, exceptions, unsafe file
handling, lifecycle failures, benchmark errors, sensitive
information exposure, unnecessary dependencies, build
failures and APK update incompatibility.

For every discovered defect:

Identify root cause.
Correct surgically.
Add regression coverage.
Rebuild.
Re-test.

Do not declare final delivery while known release-blocking
defects remain.

========================================
25. HONEST VERIFICATION AND DELIVERY
========================================

Never fabricate APKs, links, repositories, compiler logs,
successful CI runs, benchmark results, device tests,
dependency compatibility or feature completion.

Generated code is not a compiled application.
Compilation is not functional verification.
Emulator testing is not physical-device verification.

Use explicit status labels:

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

Provide reproducible instructions for unavailable tests.

FINAL DELIVERABLES:

- Complete repository
- Android Studio project
- Gradle Wrapper
- GitHub Actions
- Installable debug APK
- Installable optimized benchmark APK
- APK checksums
- Package and version information
- Supported Android versions
- APK file sizes
- Installation and update instructions
- Feature verification checklist
- Automated test results
- Actual device results where performed
- Performance benchmark report
- Known limitations
- Remaining issues
- Dependencies and licenses
- Last-known-good commit
- Rebuild instructions

========================================
26. AUTONOMOUS EXECUTION DIRECTIVE
========================================

Proceed autonomously through small verified tasks.

Do not repeatedly request approval for routine decisions.

Request user involvement only for genuine blockers such
as missing permissions, device access, signing credentials,
paid services, destructive actions or major scope changes.

Keep progress reports concise:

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

FINAL DIRECTIVE:

Research uncertain behavior.
Predict AI mistakes before implementation.
Develop one small task at a time.
Review every change.
Compile frequently.
Test immediately.
Investigate even small actionable defects.
Correct verified root causes with surgical precision.
Prevent regressions.
Maintain persistent development memory.
Preserve working APKs.
Optimize using actual measurements.
Never compromise file integrity.
Never fabricate success.
Never introduce unnecessary complexity.

Do not wait until the entire engine is implemented before
producing the first usable APK.

BOTH PARTS OF THE SPECIFICATION ARE NOW COMPLETE.

BEGIN ACTUAL IMPLEMENTATION NOW.

Inspect the environment, establish persistent project
memory, perform the focused technical audit and begin
Checkpoint A.

Continue until the working application is delivered or
a genuine external blocker prevents further progress.

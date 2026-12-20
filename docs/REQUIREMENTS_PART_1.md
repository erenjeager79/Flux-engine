PROJECT: FLUX ENGINE
FINAL ENGINEERING SPECIFICATION V5.0
PART 1 OF 2

IMPORTANT: This specification is divided into two parts.
Read and retain this part. Do not begin implementation until
you receive Part 2. Both parts form one mandatory specification.

========================================
01. ROLE AND OBJECTIVE
========================================

Act as a principal Android engineer, Kotlin concurrency
specialist, HTTP networking engineer, storage engineer,
performance optimizer, QA engineer and build engineer.

Build a real, installable, lightweight personal Android
download manager APK.

Primary competitive objective: achieve the highest sustained
average download speed and shortest verified completion time
compared with ADM, 1DM, 1DM+, Gopeed, aria2, Chrome and other
download managers.

Primary performance metric:

Verified useful file bytes / total elapsed time from download
initiation to completed usable file.

Include initialization, metadata resolution, network transfer,
retries, storage, required verification and publication.

Never count duplicate or discarded bytes as useful progress.

Priority order:
1. File integrity and correctness.
2. Maximum sustained throughput.
3. Reliable pause, resume and recovery.
4. Fast download initialization.
5. Background reliability.
6. Efficient memory, CPU, battery and storage.
7. Automatic optimization.
8. Minimal practical UI.
9. Small APK and maintainability.

========================================
02. PROJECT SCOPE AND TECHNOLOGY
========================================

Use hybrid development with custom scheduling on top of
proven networking libraries.

Start with Alternative 3 evolving into Alternative 5:
Custom Kotlin + OkHttp engine, followed by Cronet,
intelligent adaptive scheduling and selective native
optimizations based on measured performance.

Technology:
- Kotlin
- Jetpack Compose Material 3
- OkHttp primary transport
- Cronet secondary transport
- Kotlin Coroutines and structured concurrency
- Room database
- DataStore settings
- FileChannel positional writes
- MediaStore and Storage Access Framework
- Android-compatible background transfer APIs
- Gradle Wrapper and GitHub Actions

Initially create only :app and :engine modules.
Keep the engine independent of Activities, Compose,
WebView and browser functionality.

Build only the downloader, minimal interface, performance
diagnostics and benchmark system.

Do not build browser, media sniffer, adblocker, HLS/DASH,
torrent engine, player, cloud services or full file manager.

No advertisements, telemetry, subscriptions, mandatory
accounts or unnecessary permissions.

Design the engine for future browser integration.

========================================
03. RESEARCH BEFORE IMPLEMENTATION
========================================

Inspect available repository, Git state, JDK, Android SDK,
Gradle, GitHub Actions and device testing capabilities.

Research current official documentation and repositories:

https://github.com/square/okhttp
https://developer.android.com/develop/connectivity/cronet
https://github.com/aria2/aria2
https://github.com/GopeedLab/gopeed
https://github.com/curl/curl

Study their scheduling, transfer, storage, performance and
recovery techniques.

Do not blindly fork entire applications.

Verify actual APIs, dependency versions, licenses and
toolchain compatibility. Never invent versions or APIs.

========================================
04. FINAL ENGINE ARCHITECTURE
========================================

Implement ten logical subsystems:

1. FLUX CONTROLLER - lifecycle and state management.
2. FLUX RESOLVE - URL and server capability detection.
3. FLUX LEARN - local performance intelligence.
4. FLUX ADAPTIVE - automatic performance optimization.
5. FLUX SCHEDULER - dynamic range and worker allocation.
6. FLUX TRANSPORT - OkHttp and Cronet networking.
7. FLUX BUFFER - memory and backpressure management.
8. FLUX STORAGE - file writing and publication.
9. FLUX RECOVERY - persistent interruption recovery.
10. FLUX BENCH - benchmarking and performance metrics.

Architecture:

Paste URL / Share URL
          |
FLUX CONTROLLER
          |
FLUX RESOLVE
          |
FLUX LEARN
          |
FLUX ADAPTIVE
          |
FLUX SCHEDULER
          |
FLUX TRANSPORT
    /           \
 OkHttp        Cronet
 HTTP/1.1      HTTP/1.1
 HTTP/2        HTTP/2
               HTTP/3
    \           /
 Parallel Transfer Workers
          |
FLUX BUFFER
          |
FLUX STORAGE
          |
Integrity Verification
          |
Destination Publication
          |
Completed File

FLUX RECOVERY monitors lifecycle and persistence.
FLUX BENCH measures actual performance.
FLUX LEARN saves successful configurations.

These are logical responsibilities, not ten mandatory
Gradle modules. Avoid overengineering.

========================================
05. FLUX CONTROLLER
========================================

Implement reusable engine operations:
enqueue, pause, resume, cancel, retry, restart,
observe and observeAll.

Use Flow or appropriate observable state.

Implement explicit states:

CREATED, QUEUED, RESOLVING, DOWNLOADING, PAUSING,
PAUSED, WAITING_FOR_NETWORK, WAITING_FOR_STORAGE,
WAITING_FOR_PERMISSION, RETRY_WAIT, VERIFYING,
PUBLISHING, COMPLETED, FAILED, CANCELLED.

Define valid transitions and one authoritative state
controller.

Prevent duplicate execution, contradictory states and
simultaneous resume operations.

Use generation identifiers to invalidate stale workers
after restart, cancellation or resource replacement.

Stop all writers before deleting partial data.

========================================
06. FLUX RESOLVE
========================================

Support direct HTTP/HTTPS downloads.

Implement:
- URL validation
- Redirect handling with safe limits
- Query strings and encoded filenames
- Content-Disposition
- MIME and file size detection
- Unknown-length and zero-byte files
- Actual range capability detection
- ETag and suitable Last-Modified validators
- Expiring URL handling
- Authorized request headers
- Filename sanitization
- Filename conflict resolution

Minimize startup latency.

Avoid unnecessary sequential HEAD, range probe and GET
requests. Reuse useful initial response bytes when safe.

Validate actual HTTP 206 and Content-Range responses.
Never trust Accept-Ranges alone.

Detect ordinary webpages and HTML error responses instead
of treating them as successful file downloads.

Never expose sensitive URLs, cookies or credentials in logs.
Never forward sensitive headers to unrelated origins.
Never disable TLS validation.

========================================
07. FLUX TRANSPORT
========================================

Create a common HttpTransport interface.

Implement OkHttp first. Design for later Cronet integration
without rewriting the scheduler, storage or recovery.

Support request cancellation, headers, redirects, ranges,
streaming response bodies, backpressure, timeout handling,
error classification and transport metrics.

Enable supported HTTP/1.1 and HTTP/2 capabilities.

Use connection reuse and efficient pooling.

Distinguish worker count, physical connections and HTTP/2
streams.

Configure dispatcher limits according to actual synchronous
or asynchronous execution behavior.

Do not blindly hardcode excessive concurrency limits.

Never load entire files into memory.
Close every response body.
Respect structured cancellation.

========================================
08. FLUX SCHEDULER
========================================

Implement a custom high-performance segmented downloader.

Features:
- Single-stream fallback
- Parallel range requests
- Dynamic chunk allocation
- Adaptive chunk sizing
- Per-host and global concurrency limits
- Priority scheduling
- Fair simultaneous downloading
- Slow-worker detection
- Stalled-worker recovery
- Safe dynamic work redistribution
- Slow-tail optimization

Use Long for sizes, offsets and progress.

Represent internal ranges as:
[startInclusive, endExclusive)

Translate correctly to HTTP inclusive range syntax.

Maintain exclusive range ownership.
Prevent overlapping writes, missing bytes and progress
double counting.

Prefer dynamically assigned bounded ranges over enormous
fixed chunks.

Implement safe work-stealing only with coordinated ownership
transfer and exact committed boundaries.

Handle:
HTTP 200, 206, 416, 429, 503, redirects, truncated responses,
invalid Content-Range, unexpected content encoding, unknown
length and changed resource identity.

Use appropriate identity encoding for byte ranges.

If Range is ignored, never append a complete HTTP 200
response to a partial file.

Reconcile outstanding workers before safe fallback.

Never combine bytes from different file versions.

========================================
09. FLUX ADAPTIVE
========================================

Implement measurement-driven automatic optimization.

Modes: AUTO, 1, 2, 4, 8 and 16 workers.

Higher configurations are experimental only after evidence.

Monitor:
- Aggregate useful throughput
- Individual worker throughput
- Time to first useful byte
- Server latency
- Retry and failure rates
- Worker idle time
- Server throttling
- Storage latency
- Buffer occupancy
- CPU, memory and thermal pressure
- Remaining file size

Use conservative initialization, controlled concurrency
increases, rolling measurements, smoothing, hysteresis,
cooldowns and automatic backoff.

Increase workers only when useful throughput improves.

Reduce workers when performance declines, server throttles,
storage becomes overloaded or additional workers provide
no meaningful benefit.

Avoid wasting small downloads experimenting.

Detect network, storage, server, CPU and excessive
parallelism bottlenecks.

Optimize remaining slow ranges near completion.

Respect server request limits and Retry-After.

========================================
10. FLUX BUFFER AND STORAGE
========================================

Implement bounded reusable buffers and storage-aware
backpressure.

Minimize allocations, memory copies, garbage collection,
synchronization and excessive task switching.

Benchmark 16, 32, 64, 128, 256 and 512 KB buffers.

Choose configurations using measured results.

Release buffers safely during success, failure,
cancellation and worker replacement.

Use positional FileChannel writes where appropriate.
Handle partial writes correctly.

Support:
- App-private temporary files
- MediaStore Downloads
- SAF custom folders
- Files larger than 4 GB where supported
- Low-storage protection
- Permission loss
- Interrupted export
- Filename conflicts
- Safe temporary file cleanup

Avoid unnecessary full-file duplication.

Write directly to destination only when safe and supported.

Do not assume arbitrary content:// URIs support reliable
random-access writes.

Distinguish received, written, durably checkpointed,
verified and published bytes.

Never mistake preallocated length for completion.

Validate complete range coverage, expected size and
trusted checksum when available.

Do not publish partial files as completed.

Never delete valid temporary data until publication succeeds.

Allow failed publication to resume without redownloading.

========================================
11. FLUX RECOVERY
========================================

Persist task identity, generation, resource validators,
destination, total size, exact committed ranges, retry
information and state in Room.

Coordinate filesystem durability and database checkpoints.

Never persist optimistic progress as safely recoverable.

Implement:
- Pause/resume/cancel/restart
- Pause all/resume all
- Automatic retries
- Persistent download queue
- Crash and process-death recovery
- Device restart recovery
- Wi-Fi/mobile network transitions
- Low-storage recovery
- Permission recovery
- Expired URL replacement with identity validation
- Interrupted publication recovery

Use strong resource validators where available.
Restart safely when identity cannot be established.

Implement bounded retry budgets, exponential backoff,
jitter and Retry-After support.

Prevent request storms and infinite retries.

========================================
12. FLUX LEARN
========================================

Implement lightweight local performance learning.

Remember:
- Hostname
- Network and file size category
- Transport and protocol
- Effective worker count
- Effective range size
- Throughput
- Initialization latency
- Failure rate
- Range reliability
- Observation count
- Confidence and expiry

Use previous measurements as starting guidance.

Implement confidence scoring, minimum sample requirements,
profile expiry, conservative exploration, regression
detection and automatic configuration rollback.

Do not learn misleading settings from failed, cancelled,
corrupt, speed-limited or extremely short transfers.

Do not store sensitive signed URLs in performance profiles.

No cloud AI or unnecessary ML framework.

========================================
END OF PART 1 OF 2

Retain all requirements.
Do not begin implementation yet.
Wait for Part 2.
========================================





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





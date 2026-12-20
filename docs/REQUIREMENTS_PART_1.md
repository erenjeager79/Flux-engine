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

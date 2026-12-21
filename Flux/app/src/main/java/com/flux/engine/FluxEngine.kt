package com.flux.engine

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class Segment(
    val start: Long,
    val endExclusive: Long
) {
    val length: Long
        get() = endExclusive - start
}

object FluxSplitter {

    fun split(
        start: Long,
        endExclusive: Long,
        workers: Int
    ): List<Segment> {

        require(start >= 0)
        require(endExclusive > start)
        require(workers in 1..16)

        val length = endExclusive - start
        val count = minOf(workers.toLong(), length).toInt()

        val base = length / count
        val remainder = length % count

        var cursor = start

        return List(count) { index ->

            val extra = if (index.toLong() < remainder) 1L else 0L
            val next = cursor + base + extra

            Segment(cursor, next).also {
                cursor = next
            }
        }
    }
}

data class FluxResult(
    val bytes: Long,
    val workers: Int,
    val mode: String,
    // F1.2 (P09 SS04): dominant productive workers by attributed
    // byte share, and that share (0.0..1.0). Learning credits
    // these, never the requested/target/peak counts above.
    val dominantWorkers: Int = 1,
    val dominantShare: Double = 1.0,
    // F1.3: protocol actually negotiated on the wire for this
    // transfer (OkHttp Protocol name), "" when unattributable.
    val negotiatedProtocol: String = "",
    // F2.4 (P03, N-15): startup critical-path trace, elapsed ms
    // from download initiation. -1 = milestone not reached
    // (single-stream transfers never go parallel).
    val startupProbeMs: Long = -1L,
    val startupFirstWorkerMs: Long = -1L,
    val startupEightWorkersMs: Long = -1L
)

private data class ChunkTask(
    val start: Long,
    val endExclusive: Long,
    val attempts: Int = 0
) {
    val length: Long
        get() = endExclusive - start
}

private class RangeRejected(message: String) :
    IOException(message)

private class StorageWriteException(message: String) :
    IOException(message)

/**
 * F4.11 owner-device feedback: cooperative pause signal.
 * Deliberately NOT an IOException: the worker retry path
 * must never classify a pause as a transfer failure.
 * Lease progress already committed to the scheduler is
 * retained, so resume re-requests only the remainder.
 */
private class PausedSignal : Exception("Paused")

/**
 * F4.11 durable resume identity + coverage, persisted by
 * the UI layer across process death (see
 * FluxTransferSessionStore). [etag] must be the strong
 * validator captured from the original response; coverage
 * must lie within [0, totalBytes]. Both are revalidated
 * against the server before any staged byte is trusted.
 */
data class ResumeState(
    val coverage: List<FluxCoverageInterval>,
    val etag: String?,
    val totalBytes: Long,

    // Round 10: companion validator for servers that send
    // no strong ETag (common for 20-50 GB files). Resume
    // identity then rests on exact weak-ETag match and/or
    // Last-Modified match + total size + honored range,
    // and is restricted to a sequential prefix (single
    // stream). Parallel resume still requires strong ETag.
    val lastModified: String? = null
)

/**
 * Resume identity/range validation failed (validator or
 * size changed, range not honored). The caller discards
 * staged bytes and restarts the download fresh — staged
 * bytes are never silently reinterpreted.
 */
class ResumeMismatchException(message: String) :
    IOException(message)

class FluxEngine(
    private val client: OkHttpClient,
    private val learnedWorkers: Int = 4,
    // F3.2 (P03): experimental header-gated parallel activation.
    // OFF by default: sequential probe-then-parallel behavior is
    // unchanged unless a caller explicitly opts in.
    private val headerGatedActivation: Boolean = false,
    // F3.3 (P04): Adaptive V2 multiphase controller. OFF by
    // default: legacy scheduler trial logic is unchanged
    // unless a caller explicitly opts in.
    private val adaptiveV2: Boolean = false,
    // F3.4 (P05): Range V2 duration-targeted allocation. OFF
    // by default: legacy chunk sizing is unchanged unless a
    // caller explicitly opts in.
    private val rangeV2: Boolean = false,
    // F3.5 (P06): predictive tail planning, single helper.
    // OFF by default: legacy midpoint split is unchanged
    // unless a caller explicitly opts in (active mode).
    private val tailPlanV2: Boolean = false,
    // F3.6 (P08): storage-pressure gate on write latency.
    // OFF by default: positional-write timing is sampled but
    // never throttles assignments unless opted in.
    private val storageGate: Boolean = false
) {

    val controller = FluxController()

    val metrics = FluxMetrics()

    /** F3.8 (P16 SS13): redacted textual diagnostics snapshot. */
    fun diagnosticsText(): String =
        FluxDiagnostics.render(
            FluxDiagnostics.snapshot(
                metrics,
                scheduler,
                workerHistogram.dominant()
            )
        )

    // F1.2: per-transfer productive-concurrency histogram.
    // Engine instances are single-use (startedOnce), so this is
    // naturally scoped to one transfer.
    private val workerHistogram = FluxWorkerHistogram()

    private val watchdog = FluxWatchdog(metrics)

    private val workerCall =
        ThreadLocal<Call>()

    @Volatile
    var rollbacks = 0
        private set

    @Volatile
    var finalTarget = 1
        private set

    @Volatile
    var finalChunk = 0L
        private set

    val tailSplits = AtomicInteger(0)

    @Volatile
    private var scheduler: FluxScheduler? = null

    private val startedOnce = AtomicBoolean(false)

    fun beginPublish() {
        controller.beginPublish()
    }

    fun finish() {
        controller.finish()
    }

    companion object {
        private const val BUFFER = 131072
        private const val PROBE = 262144L
        private const val MIN_SEGMENT = 1048576L
        private const val CHUNK_MEDIUM = 2097152L
        private const val CHUNK_LARGE = 4194304L
        private const val MAX_CHUNK_RETRIES = 3

        private val RANGE_PATTERN =
            Regex("""bytes (\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)

        private val STRONG_ETAG =
            Regex("""\x22[\x21\x23-\x7E\x80-\xFF]*\x22""")
    }

    val downloaded = AtomicLong(0)
    val activeWorkers = AtomicInteger(0)
    val retries = AtomicInteger(0)

    @Volatile
    var total = -1L
        private set

    @Volatile
    var mode = "Connecting"
        private set

    // F1.3: actual negotiated protocol name (e.g. "HTTP_2")
    // captured from processed responses; "" until one is seen.
    @Volatile
    var negotiatedProtocol: String = ""
        private set

    @Volatile
    var workerLimit = 1
        private set

    @Volatile
    var generation = 0
        private set

    private val cancelled = AtomicBoolean(false)

    private val lock = Any()
    private val calls = mutableSetOf<Call>()

    private var abortGroup = false

    fun isCancelled(): Boolean = cancelled.get()

    // F4.11: cooperative transport-level pause/resume for
    // the live generation. Parallel workers abort the
    // in-flight lease transfer (PausedSignal) and park in
    // awaitResume(); scheduler lease bounds already reflect
    // committed bytes, so resume re-requests only the
    // remainder. Single-stream copies park in place with
    // the stage channel open. Process-death durability
    // remains the Room protocol layer (F4.x), unchanged.
    private val pauseGate = Object()

    @Volatile
    private var pauseRequested = false

    // F4.11: scheduler start offset (probe prefix length)
    // for coverage snapshots; -1 until parallel() runs.
    @Volatile
    private var parallelStart = -1L

    fun pause() {
        synchronized(pauseGate) {
            pauseRequested = true
        }
    }

    fun resume() {
        synchronized(pauseGate) {
            pauseRequested = false
            pauseGate.notifyAll()
        }
    }

    fun isPaused(): Boolean = pauseRequested

    private fun awaitResume() {
        synchronized(pauseGate) {
            while (pauseRequested && !cancelled.get()) {
                try {
                    pauseGate.wait(200L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        checkRunning()
    }

    private fun throwIfPaused() {
        if (pauseRequested) {
            throw PausedSignal()
        }
    }

    /**
     * F4.11: durable coverage snapshot for session
     * persistence. Conservative: never claims bytes that
     * are merely reserved (see FluxScheduler
     * .coverageSnapshot). Parallel coverage comes from the
     * scheduler plus the completed probe prefix; before
     * parallel starts (or in single-stream mode) coverage
     * is the sequential downloaded prefix.
     */
    fun snapshotCoverage(): List<FluxCoverageInterval> {

        val schedule = scheduler

        if (schedule != null && parallelStart >= 0L) {

            val parts = schedule.coverageSnapshot()
                .toMutableList()

            // Non-gated: the probe prefix was fully copied
            // before parallel work started. Gated mode keeps
            // the prefix in flight concurrently, so it is
            // conservatively re-downloaded on resume.
            if (!headerGatedActivation && parallelStart > 0L) {

                parts.add(
                    0,
                    FluxCoverageInterval(0L, parallelStart)
                )
            }

            return FluxCoverage.normalize(parts)
        }

        val done = downloaded.get()

        return if (done > 0L) {

            listOf(FluxCoverageInterval(0L, done))

        } else {

            emptyList()
        }
    }

    fun cancel() {

        if (!controller.cancel()) return

        cancelled.set(true)

        // Wake parked workers so cancellation is prompt
        // even while paused (F4.11 pause support).
        synchronized(pauseGate) {
            pauseGate.notifyAll()
        }

        scheduler?.stop()

        val current = synchronized(lock) {
            calls.toList()
        }

        current.forEach { it.cancel() }
    }

    private fun stopGroup() {

        val current = synchronized(lock) {
            abortGroup = true
            calls.toList()
        }

        current.forEach { it.cancel() }
    }

    private fun checkRunning() {
        if (cancelled.get()) {
            throw CancellationException("Cancelled")
        }
    }

    private fun <T> execute(
        request: Request,
        block: (Response) -> T
    ): T {

        checkRunning()

        val call = client.newCall(request)

        synchronized(lock) {
            checkRunning()

            if (abortGroup) {
                throw CancellationException("Worker group stopped")
            }

            calls.add(call)
        }

        val active = activeWorkers.incrementAndGet()

        metrics.observeWorkers(active)

        workerHistogram.onSample(
            active,
            metrics.elapsed(),
            downloaded.get()
        )

        val rangeRequest =
            request.header("Range") != null

        val parallelRequest =
            request.header("If-Range") != null

        // F2.4: 8th concurrently-active parallel worker.
        if (parallelRequest && active >= 8) {
            metrics.markEighthActive()
        }

        if (rangeRequest) {
            metrics.rangeRequests.incrementAndGet()
        }

        if (parallelRequest) {
            workerCall.set(call)
            watchdog.register(call)
        }

        try {
            return call.execute().use { response ->
                checkRunning()
                block(response)
            }
        } finally {
            if (parallelRequest) {

                watchdog.remove(call)

                workerCall.remove()
            }

            val stopped = activeWorkers.decrementAndGet()

            workerHistogram.onSample(
                stopped,
                metrics.elapsed(),
                downloaded.get()
            )

            synchronized(lock) {
                calls.remove(call)
            }
        }
    }

    private fun httpError(response: Response): Nothing {

        // F1.7: every HTTP status is the same typed exception;
        // retryable() alone decides by status. (Splitting
        // non-retryable statuses into plain IOException made
        // retryable() blind-retry them: it returns true for
        // otherwise-unclassified IOExceptions.)
        val host = response.request.url.host

        val reason = when (response.code) {
            400 -> "Invalid request"
            401 -> "Authentication required"
            403 -> "Server denied access"
            404 -> "File not found"
            405 -> "Method not permitted"
            408 -> "Request timeout"
            410 -> "File no longer available"
            416 -> "Requested range unavailable"
            429 -> "Server rate limit"
            500 -> "Server internal error"
            502 -> "Bad gateway"
            503 -> "Server temporarily unavailable"
            504 -> "Gateway timeout"
            in 300..399 -> "Redirect not completed"
            else -> "Unexpected HTTP response"
        }

        val retry = response.header("Retry-After")

        val suffix = if (retry != null) {
            " | Retry-After: $retry"
        } else {
            ""
        }

        throw FluxHttpException(
            response.code,
            retry,
            "HTTP ${response.code}: $reason | $host$suffix"
        )
    }

    private fun validateType(response: Response) {

        val mime = response.body
            ?.contentType()
            ?.toString()
            ?.substringBefore(';')
            ?.trim()

        if (
            mime.equals("text/html", true) ||
            mime.equals("application/xhtml+xml", true)
        ) {
            throw IOException(
                "Webpage returned instead of file | ${response.request.url.host} | $mime"
            )
        }

        val encoding = response.header("Content-Encoding")

        if (
            encoding != null &&
            !encoding.equals("identity", true)
        ) {
            error("Unexpected content encoding")
        }
    }

    private fun parseRange(
        response: Response
    ): Triple<Long, Long, Long>? {

        val value = response.header("Content-Range")
            ?.trim()
            ?: return null

        val match = RANGE_PATTERN.matchEntire(value)
            ?: return null

        val first = match.groupValues[1].toLongOrNull()
            ?: return null

        val last = match.groupValues[2].toLongOrNull()
            ?: return null

        val size = match.groupValues[3].toLongOrNull()
            ?: return null

        if (first > last || last >= size) return null

        return Triple(first, last, size)
    }

    private fun write(
        channel: FileChannel,
        buffer: ByteArray,
        count: Int,
        offset: Long
    ) {

        // F3.1 (P08 SS05): reject invalid parameters and any
        // offset/length overflow before touching storage.
        if (offset < 0L || count < 0) {
            throw StorageWriteException(
                "Invalid write parameters"
            )
        }

        if (offset > Long.MAX_VALUE - count) {
            throw StorageWriteException(
                "Write offset overflow"
            )
        }

        val data = ByteBuffer.wrap(buffer, 0, count)

        var position = offset

        // Zero-progress writes are tolerated briefly (some
        // channels return 0 transiently), then fail closed:
        // spinning forever on a stuck channel is not progress.
        var zeroWrites = 0

        while (data.hasRemaining()) {

            checkRunning()

            val written = try {
                channel.write(data, position)
            } catch (e: IOException) {
                throw StorageWriteException(e.message ?: "Storage write failed")
            }

            if (written < 0) {
                throw StorageWriteException(
                    "Invalid positional write result"
                )
            }

            if (written == 0) {

                zeroWrites++

                if (zeroWrites >= 3) {
                    throw StorageWriteException(
                        "Storage made no write progress"
                    )
                }

                continue
            }

            zeroWrites = 0

            position += written
        }
    }

    private fun copy(
        response: Response,
        channel: FileChannel,
        offset: Long,
        expected: Long,
        onProgress: ((Long) -> Unit)? = null
    ): Long {

        val body = response.body
            ?: error("Missing response body")

        val declared = body.contentLength()

        if (
            expected >= 0 &&
            declared >= 0 &&
            declared != expected
        ) {
            throw IOException("Incorrect response length")
        }

        val buffer = FluxBuffers.acquire()

        var received = 0L

        try {

        body.byteStream().use { source ->

            while (true) {

                checkRunning()

                // F4.11: single-stream pause parks in place;
                // the stage channel and stream position are
                // preserved exactly across resume.
                if (pauseRequested) {
                    awaitResume()
                }

                val count = source.read(buffer)

                if (count == -1) break
                if (count == 0) continue

                if (
                    expected >= 0 &&
                    count.toLong() > expected - received
                ) {
                    throw IOException("Excess segment data")
                }

                write(
                    channel,
                    buffer,
                    count,
                    offset + received
                )

                received += count

                metrics.payloadBytes.addAndGet(
                    count.toLong()
                )

                val successful =
                    downloaded.addAndGet(count.toLong())

                metrics.progress(successful, total)

                onProgress?.invoke(received)
            }
        }

        if (expected >= 0 && received != expected) {
            throw IOException("Incomplete segment")
        }

        checkRunning()

        return received

        } finally {
            FluxBuffers.release(buffer)
        }
    }

    private fun singleResponse(
        response: Response,
        open: (Response, Long) -> FileChannel,
        reason: String
    ): FluxResult {

        if (response.code != 200) {
            httpError(response)
        }

        validateType(response)

        negotiatedProtocol = response.protocol.name

        val length = response.body
            ?.contentLength()
            ?: error("Missing response body")

        total = length
        workerLimit = 1
        mode = reason

        val channel = open(response, length)

        val bytes = copy(response, channel, 0L, length)

        if (channel.size() != bytes) {
            throw IOException("Stored size mismatch")
        }

        channel.force(false)

        checkRunning()

        val dominant = dominantWorkers()

        return FluxResult(
            bytes,
            1,
            reason,
            dominant.first,
            dominant.second,
            negotiatedProtocol
        )
    }

    /**
     * F1.2: flushes the histogram and resolves attribution.
     * No samples at all means the transfer ran outside the
     * parallel machinery (single-stream by construction):
     * dominant 1 at full share. Samples with zero attributed
     * bytes (e.g. zero-byte resource) report absent dominance.
     */
    private fun dominantWorkers(): Pair<Int, Double> {

        workerHistogram.finish(
            metrics.elapsed(),
            downloaded.get()
        )

        workerHistogram.dominant()?.let { return it }

        return if (workerHistogram.sampled) {
            1 to 0.0
        } else {
            1 to 1.0
        }
    }

    private fun single(
        request: Request,
        open: (Response, Long) -> FileChannel,
        reason: String
    ): FluxResult {

        return withHttpRetry {
            execute(request) { response ->
                singleResponse(response, open, reason)
            }
        }
    }


    private fun transferLease(
        request: Request,
        lease: FluxLease,
        size: Long,
        etag: String,
        channel: FileChannel,
        schedule: FluxScheduler,
        buffer: ByteArray
    ) {

        checkRunning()

        // F4.11: abort before opening a request while
        // paused; the lease is re-transferred on resume.
        throwIfPaused()

        val bounds = schedule.bounds(lease)

        val start = bounds.first
        val end = bounds.second

        if (start >= end) return

        val rangeRequest = request.newBuilder()
            .header(
                "Range",
                "bytes=$start-${end - 1}"
            )
            .header("If-Range", etag)
            .build()

        execute(rangeRequest) { response ->

            when (response.code) {

                200, 416 ->
                    throw RangeRejected(
                        "Resource or range changed"
                    )

                206 -> Unit

                else ->
                    // F1.7: route through the central classifier.
                    // Retryable statuses become FluxHttpException
                    // (with Retry-After); 401/403/404/... become
                    // typed non-retryable reasons instead of a
                    // bare FluxHttpException saved only by the
                    // retryable() recheck.
                    httpError(response)
            }

            validateType(response)

            if (response.request.url != request.url) {
                throw RangeRejected(
                    "Worker URL changed"
                )
            }

            if (response.header("ETag") != etag) {
                throw RangeRejected(
                    "Resource validator changed"
                )
            }

            val range = parseRange(response)
                ?: throw RangeRejected(
                    "Invalid Content-Range"
                )

            if (
                range.first != start ||
                range.second != end - 1 ||
                range.third != size
            ) {
                throw RangeRejected(
                    "Unexpected range boundaries"
                )
            }

            val body = response.body
                ?: throw IOException(
                    "Missing response body"
                )

            val declared = body.contentLength()

            if (
                declared >= 0 &&
                declared != end - start
            ) {
                throw java.io.EOFException(
                    "Incorrect response length"
                )
            }

            body.byteStream().use { source ->

                while (true) {

                    checkRunning()

                    // F4.11: committed bytes already advanced
                    // the lease bounds; aborting here keeps
                    // the remainder for resume re-request.
                    throwIfPaused()

                    val current = schedule.bounds(lease)

                    val remaining =
                        current.second - current.first

                    if (remaining <= 0L) break

                    val wanted = minOf(
                        remaining,
                        buffer.size.toLong()
                    ).toInt()

                    val count = source.read(
                        buffer,
                        0,
                        wanted
                    )

                    if (count == -1) {
                        throw java.io.EOFException(
                            "Incomplete range response"
                        )
                    }

                    if (count == 0) continue

                    metrics.payloadBytes.addAndGet(
                        count.toLong()
                    )

                    workerCall.get()?.let {
                        watchdog.progress(it)
                    }

                    val reservation =
                        schedule.reserve(lease, count)

                    val amount = reservation.second

                    // F3.5 (P06 SS10): bytes read beyond the
                    // (possibly shortened) ownership boundary
                    // are discarded payload, never useful bytes.
                    if (count > amount) {

                        metrics.discardedPayloadBytes
                            .addAndGet(
                                (count - amount).toLong()
                            )
                    }

                    if (amount <= 0) break

                    // F3.6 (P08 SS07): time the positional
                    // write; the scheduler turns sustained
                    // latency into an assignment throttle.
                    // No-op cost when the gate is off.
                    val writeStartNs = System.nanoTime()

                    try {

                        write(
                            channel,
                            buffer,
                            amount,
                            reservation.first
                        )

                    } catch (e: IOException) {
                        throw FluxStorageException(e)
                    }

                    schedule.storageWriteSample(
                        System.nanoTime() - writeStartNs,
                        amount
                    )

                    val successful =
                        downloaded.addAndGet(
                            amount.toLong()
                        )

                    metrics.progress(
                        successful,
                        size
                    )

                    schedule.committed(
                        lease,
                        amount,
                        successful
                    )

                    // F2.4: first parallel bytes committed.
                    metrics.markFirstProductive()

                    workerLimit = schedule.workerTarget()

                    tailSplits.set(
                        schedule.splits.get()
                    )

                    if (amount < count) break
                }
            }
        }
    }

    private fun retryable(e: IOException): Boolean {

        if (
            e is RangeRejected ||
            e is FluxStorageException ||
            e is StorageWriteException
        ) return false

        if (e is FluxHttpException) {
            return e.status in setOf(
                408, 429, 500, 502, 503, 504
            )
        }

        if (
            e is javax.net.ssl.SSLHandshakeException ||
            e is javax.net.ssl.SSLPeerUnverifiedException
        ) return false

        return true
    }

    private fun parallel(
        request: Request,
        firstLength: Long,
        size: Long,
        etag: String,
        channel: FileChannel,
        initialWorkers: Int,
        maxWorkers: Int,
        adaptive: Boolean,
        // F3.2: true when the prefix stream is still transferring
        // concurrently (header-gated). The final coverage check
        // below must then be skipped: downloaded lags size until
        // the prefix completes. download() re-checks coverage
        // after joining both phases, so safety is unchanged.
        gatedPrefixPending: Boolean = false,
        // F4.11 durable resume: seed the scheduler with
        // exactly the missing intervals of a previous
        // generation. Null (default) = fresh start.
        seedGaps: List<FluxCoverageInterval>? = null
    ): Int {

        val schedule = FluxScheduler(
            firstLength,
            size,
            initialWorkers,
            maxWorkers,
            adaptive,
            adaptiveV2 = adaptiveV2,
            rangeV2 = rangeV2,
            tailPlanMode = if (tailPlanV2) 2 else 0,
            storageGate = storageGate
        )

        scheduler = schedule

        parallelStart = firstLength

        if (seedGaps != null) {
            schedule.seedPendingGaps(seedGaps)
        }

        if (isCancelled()) {
            schedule.stop()
            checkRunning()
        }

        val failure =
            java.util.concurrent.atomic.AtomicReference<Throwable?>(
                null
            )

        val pool = Executors.newFixedThreadPool(
            maxWorkers
        )

        val futures =
            mutableListOf<java.util.concurrent.Future<Unit>>()

        val monitor =
            Executors.newSingleThreadScheduledExecutor()

        monitor.scheduleWithFixedDelay(
            {
                // F4.11: a user pause is not a stall; the
                // watchdog stays silent while paused.
                if (!isCancelled() && !pauseRequested) {

                    watchdog.inspect(
                        downloaded.get(),
                        size
                    )
                }
            },
            500L,
            500L,
            TimeUnit.MILLISECONDS
        )

        try {

            for (worker in 0 until maxWorkers) {

                val future = pool.submit(Callable<Unit> {

                    val buffer = FluxBuffers.acquire()

                    try {

                        while (true) {

                            checkRunning()

                            // F4.11: park idle workers before
                            // claiming new leases while paused.
                            if (pauseRequested) {
                                awaitResume()
                            }

                            if (failure.get() != null) break

                            val lease =
                                schedule.acquire(worker)
                                    ?: break

                            // Round 12: network-loss parks
                            // for THIS lease; attempts (the
                            // bounded retry budget) are not
                            // consumed while the radio/DNS
                            // is down.
                            var networkWaits = 0
                            var networkWaitMs = 0L

                            while (true) {

                                checkRunning()

                                schedule.awaitPermission()

                                try {

                                    transferLease(
                                        request,
                                        lease,
                                        size,
                                        etag,
                                        channel,
                                        schedule,
                                        buffer
                                    )

                                    schedule.complete(lease)

                                    break

                                } catch (e: PausedSignal) {

                                    // F4.11: park until resume
                                    // (or cancellation, which
                                    // awaitResume rethrows as
                                    // CancellationException).
                                    // The inner loop then
                                    // re-transfers the same
                                    // lease; bounds reflect
                                    // only uncommitted bytes.
                                    awaitResume()

                                } catch (e: IOException) {

                                    checkRunning()

                                    if (failure.get() != null) {
                                        return@Callable Unit
                                    }

                                    if (
                                        FluxNetworkLoss
                                            .isNetworkLoss(e) &&
                                        !FluxNetworkLoss
                                            .parkBudgetExceeded(
                                                networkWaitMs
                                            )
                                    ) {

                                        // Round 12 (owner
                                        // airplane-mode
                                        // report): radio off
                                        // / DNS down / route
                                        // lost must PARK,
                                        // not burn the
                                        // 3-attempt retry
                                        // budget and die.
                                        // Backoff escalates
                                        // to a 30 s cap;
                                        // pause/cancel still
                                        // break out via
                                        // awaitResume and
                                        // waitRetry's
                                        // checkRunning. The
                                        // same lease is then
                                        // re-transferred
                                        // (positional writes
                                        // make this safe).
                                        mode =
                                            "Waiting for network..."

                                        awaitResume()

                                        val parkMs =
                                            FluxNetworkLoss
                                                .backoffMs(
                                                    networkWaits
                                                )

                                        waitRetry(parkMs)

                                        networkWaits++
                                        networkWaitMs += parkMs

                                        awaitResume()

                                        continue
                                    }

                                    if (
                                        !retryable(e) ||
                                        lease.attempts >=
                                            MAX_CHUNK_RETRIES
                                    ) {
                                        throw e
                                    }

                                    val delay = FluxRetry.delay(
                                        (e as? FluxHttpException)
                                            ?.retryAfter,
                                        lease.attempts
                                    )

                                    lease.attempts++

                                    retries.incrementAndGet()

                                    mode =
                                        "Recovery: retry ${lease.attempts}"

                                    if (
                                        e is FluxHttpException &&
                                        (
                                            e.status == 429 ||
                                            e.status == 503 ||
                                            e.retryAfter != null
                                        )
                                    ) {

                                        schedule.backoff(delay)

                                    } else {

                                        schedule.individualFailure()

                                        waitRetry(delay)
                                    }
                                }
                            }

                            mode = if (adaptive) {
                                "Adaptive: ${schedule.workerTarget()} workers"
                            } else {
                                "Parallel: ${schedule.workerTarget()} workers"
                            }
                        }

                    } catch (t: Throwable) {

                        if (
                            failure.compareAndSet(
                                null,
                                t
                            )
                        ) {
                            schedule.stop()
                            stopGroup()
                        }

                    } finally {
                        FluxBuffers.release(buffer)
                    }

                    Unit
                })

                futures.add(future)
            }

            futures.forEach { it.get() }

            checkRunning()

            failure.get()?.let { throw it }

            if (!gatedPrefixPending && downloaded.get() != size) {
                throw IOException(
                    "Incomplete range coverage"
                )
            }

            tailSplits.set(schedule.splits.get())

            rollbacks = schedule.rollbacks()

            finalTarget = schedule.workerTarget()

            finalChunk = schedule.currentChunk()

            return schedule.peakTarget()

        } finally {

            monitor.shutdownNow()

            schedule.stop()

            // F3.2: in gated mode the prefix stream is still
            // transferring on the calling thread when workers
            // finish; stopGroup() would cancel its call.
            if (!gatedPrefixPending) {
                stopGroup()
            }

            pool.shutdown()

            var interrupted = false

            while (!pool.isTerminated) {

                try {

                    pool.awaitTermination(
                        1,
                        TimeUnit.SECONDS
                    )

                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }

            scheduler = null

            if (interrupted) {

                Thread.currentThread().interrupt()

                throw CancellationException(
                    "Interrupted"
                )
            }
        }
    }

    private fun waitRetry(delay: Long) {

        val deadline =
            System.nanoTime() + delay * 1_000_000L

        while (true) {

            checkRunning()

            val left = deadline - System.nanoTime()

            if (left <= 0) return

            Thread.sleep(
                minOf(
                    50L,
                    (left / 1_000_000L)
                        .coerceAtLeast(1L)
                )
            )
        }
    }

    private fun <T> withHttpRetry(
        operation: () -> T
    ): T {

        var attempt = 0
        var networkWaits = 0
        var networkWaitMs = 0L

        while (true) {

            checkRunning()

            try {
                return operation()
            } catch (e: IOException) {

                if (FluxNetworkLoss.isNetworkLoss(e) &&
                    !FluxNetworkLoss.parkBudgetExceeded(
                        networkWaitMs
                    )
                ) {

                    // Round 12: opening/probing while the
                    // radio or DNS is down parks with
                    // backoff instead of failing the whole
                    // transfer (attempts not consumed).
                    mode = "Waiting for network..."

                    awaitResume()

                    val parkMs = FluxNetworkLoss.backoffMs(
                        networkWaits
                    )

                    waitRetry(parkMs)

                    networkWaits++
                    networkWaitMs += parkMs

                    awaitResume()

                } else if (e is FluxHttpException &&
                    retryable(e) && attempt < 3
                ) {

                    val delay = FluxRetry.delay(
                        e.retryAfter,
                        attempt
                    )

                    retries.incrementAndGet()

                    mode = "Server retry: ${attempt + 1}"

                    attempt++

                    waitRetry(delay)

                } else {

                    throw e
                }
            }
        }
    }

    /**
     * F4.11: complement of normalized coverage within
     * [0, total). Input must be sorted/merged (normalize
     * first) and clamped to total by the caller.
     */
    private fun gapsOf(
        covered: List<FluxCoverageInterval>,
        total: Long
    ): List<FluxCoverageInterval> {

        val gaps = mutableListOf<FluxCoverageInterval>()
        var current = 0L

        for (interval in covered) {

            if (interval.start > current) {

                gaps.add(
                    FluxCoverageInterval(current, interval.start)
                )
            }

            current = maxOf(current, interval.endExclusive)

            if (current >= total) break
        }

        if (current < total) {

            gaps.add(FluxCoverageInterval(current, total))
        }

        return gaps
    }

    /**
     * F4.11 durable resume (parallel + single-stream):
     * revalidate identity (strong ETag + total size) with a
     * probe, then transfer ONLY the missing intervals onto
     * the existing stage channel. Any drift raises
     * [ResumeMismatchException]; staged bytes are never
     * silently reinterpreted as another resource.
     */
    private fun resumeDownload(
        baseRequest: Request,
        requestedWorkers: Int,
        open: (Response, Long) -> FileChannel,
        resume: ResumeState
    ): FluxResult {

        val weakEtag = resume.etag
        val strongEtag = weakEtag?.takeIf {
            STRONG_ETAG.matches(it)
        }
        val lastModified = resume.lastModified

        if (strongEtag == null &&
            weakEtag == null &&
            lastModified == null
        ) {

            throw ResumeMismatchException(
                "No persisted validator"
            )
        }

        val covered = try {

            FluxCoverage.normalize(resume.coverage)

        } catch (e: Exception) {

            throw ResumeMismatchException(
                "Invalid persisted coverage"
            )
        }

        for (interval in covered) {

            if (interval.endExclusive > resume.totalBytes) {

                throw ResumeMismatchException(
                    "Persisted coverage exceeds size"
                )
            }
        }

        if (strongEtag == null) {

            // Round 10: without a strong validator only a
            // sequential prefix may continue (single-stream
            // semantics). Gaps would require parallel range
            // assembly whose identity cannot be proven.
            val isPrefix = covered.isEmpty() ||
                (covered.size == 1 &&
                    covered[0].start == 0L)

            if (!isPrefix) {

                throw ResumeMismatchException(
                    "Validator-free resume requires " +
                    "sequential prefix"
                )
            }
        }

        mode = "Checking server capabilities"

        val probe = baseRequest.newBuilder()
            .header("Range", "bytes=0-${PROBE - 1}")
            .build()

        var size = -1L
        var resolved = baseRequest
        var channel: FileChannel? = null

        withHttpRetry {

            execute<FluxResult?>(probe) { response ->

                if (response.code == 200) {

                    throw ResumeMismatchException(
                        "Server ignored resume range"
                    )
                }

                if (response.code != 206) {
                    httpError(response)
                }

                validateType(response)

                negotiatedProtocol = response.protocol.name

                val range = parseRange(response)
                    ?: throw ResumeMismatchException(
                        "Invalid resume probe"
                    )

                size = range.third

                val responseEtag =
                    response.header("ETag")

                if (strongEtag != null) {

                    if (responseEtag != strongEtag) {

                        throw ResumeMismatchException(
                            "Resource validator changed"
                        )
                    }

                } else if (weakEtag != null) {

                    if (responseEtag != weakEtag) {

                        throw ResumeMismatchException(
                            "Resource validator changed"
                        )
                    }
                }

                val responseModified =
                    response.header("Last-Modified")

                if (lastModified != null &&
                    responseModified != null &&
                    responseModified != lastModified
                ) {

                    throw ResumeMismatchException(
                        "Resource timestamp changed"
                    )
                }

                if (size != resume.totalBytes) {

                    throw ResumeMismatchException(
                        "Resource size changed"
                    )
                }

                total = size

                resolved = baseRequest.newBuilder()
                    .url(response.request.url)
                    .build()

                // Open once for caller metadata capture;
                // the probe body is discarded — covered
                // bytes already exist in the stage file.
                channel = open(response, size)

                null
            }
        }

        val destination = channel
            ?: throw IOException("Resume channel missing")

        val coveredBytes = covered.sumOf { it.length }
        val gaps = gapsOf(covered, size)

        downloaded.set(coveredBytes)
        metrics.progress(coveredBytes, size)

        // Round 10: validator-free resume is single-stream
        // only (sequential prefix continuation).
        val singleMode = strongEtag == null ||
            requestedWorkers == 1 ||
            (
                requestedWorkers == 0 &&
                    learnedWorkers == 1
                )

        if (singleMode) {

            return singleResume(
                resolved,
                open,
                strongEtag,
                weakEtag,
                lastModified,
                size,
                coveredBytes,
                destination
            )
        }

        val maxWorkers = if (requestedWorkers == 0) {

            learnedWorkers.coerceIn(2, 8)

        } else {

            requestedWorkers.coerceIn(1, 16)
        }

        workerLimit = maxWorkers
        mode = "Parallel: $maxWorkers workers (resuming)"

        val usedWorkers = try {

            parallel(
                resolved,
                0L,
                size,
                // Non-null: singleMode==false implies a
                // strong validator (see singleMode above).
                strongEtag!!,
                destination,
                maxWorkers,
                maxWorkers,
                false,
                seedGaps = gaps
            )

        } catch (e: RangeRejected) {

            throw ResumeMismatchException(
                "Range rejected on resume"
            )
        }

        checkRunning()

        if (downloaded.get() != size) {

            throw IOException("Incomplete resume coverage")
        }

        if (destination.size() != size) {

            throw IOException("Final storage mismatch")
        }

        destination.force(false)

        checkRunning()

        val dominant = dominantWorkers()

        return FluxResult(
            size,
            usedWorkers,
            "Parallel (resumed)",
            dominant.first,
            dominant.second,
            negotiatedProtocol,
            metrics.probeCompleteMs(),
            metrics.firstProductiveMs(),
            metrics.eighthActiveMs()
        )
    }

    /**
     * F4.11 single-stream resume: continue the sequential
     * prefix with Range + If-Range; any identity drift is a
     * [ResumeMismatchException] for the caller's fresh
     * restart. Full coverage returns immediately through
     * the already-opened probe channel.
     */
    private fun singleResume(
        request: Request,
        open: (Response, Long) -> FileChannel,
        strongEtag: String?,
        weakEtag: String?,
        lastModified: String?,
        size: Long,
        offset: Long,
        probeChannel: FileChannel
    ): FluxResult {

        val reason = "Single stream (resumed)"

        if (offset >= size) {

            if (probeChannel.size() != size) {

                throw IOException("Stored size mismatch")
            }

            probeChannel.force(false)

            checkRunning()

            val dominant = dominantWorkers()

            return FluxResult(
                size,
                1,
                reason,
                dominant.first,
                dominant.second,
                negotiatedProtocol
            )
        }

        val rangeBuilder = request.newBuilder()
            .header("Range", "bytes=$offset-")

        // If-Range requires a strong-comparison validator:
        // strong ETag preferred, Last-Modified fallback.
        // Weak ETags are never sent (servers must ignore
        // them for If-Range); identity is still checked
        // against the response below.
        val ifRangeValue = strongEtag ?: lastModified

        if (ifRangeValue != null) {

            rangeBuilder.header("If-Range", ifRangeValue)
        }

        val rangeRequest = rangeBuilder.build()

        return execute(rangeRequest) { response ->

            when (response.code) {

                206 -> Unit

                200, 412, 416 -> throw ResumeMismatchException(
                    "Range not honored on resume"
                )

                else -> httpError(response)
            }

            validateType(response)

            negotiatedProtocol = response.protocol.name

            val responseEtag = response.header("ETag")

            if (strongEtag != null) {

                if (responseEtag != strongEtag) {

                    throw ResumeMismatchException(
                        "Resource validator changed"
                    )
                }

            } else if (weakEtag != null) {

                if (responseEtag != weakEtag) {

                    throw ResumeMismatchException(
                        "Resource validator changed"
                    )
                }
            }

            val responseModified =
                response.header("Last-Modified")

            if (lastModified != null &&
                responseModified != null &&
                responseModified != lastModified
            ) {

                throw ResumeMismatchException(
                    "Resource timestamp changed"
                )
            }

            val range = parseRange(response)
                ?: throw ResumeMismatchException(
                    "Invalid resume range"
                )

            if (range.first != offset || range.third != size) {

                throw ResumeMismatchException(
                    "Unexpected resume range"
                )
            }

            val channel = open(response, size)

            copy(
                response,
                channel,
                offset,
                size - offset
            )

            if (channel.size() != size) {

                throw IOException("Stored size mismatch")
            }

            channel.force(false)

            checkRunning()

            val dominant = dominantWorkers()

            FluxResult(
                size,
                1,
                reason,
                dominant.first,
                dominant.second,
                negotiatedProtocol
            )
        }
    }

    fun download(
        request: Request,
        requestedWorkers: Int,
        // F4.11 durable resume state; null = fresh download.
        // Kept before `open` so trailing-lambda call sites
        // are unchanged.
        resume: ResumeState? = null,
        open: (Response, Long) -> FileChannel
    ): FluxResult {

        require(requestedWorkers in setOf(0, 1, 2, 4, 8, 16))

        check(startedOnce.compareAndSet(false, true)) {
            "Engine generation already used"
        }

        checkRunning()

        val baseRequest = request.newBuilder()
            .removeHeader("Range")
            .removeHeader("If-Range")
            .header("Accept-Encoding", "identity")
            .build()

        // F4.11 durable resume: identity is revalidated
        // against the persisted session before any staged
        // byte is trusted (see resumeDownload).
        if (resume != null) {

            return resumeDownload(
                baseRequest,
                requestedWorkers,
                open,
                resume
            )
        }

        if (
            requestedWorkers == 1 ||
            (
                requestedWorkers == 0 &&
                learnedWorkers == 1
            )
        ) {
            return single(
                baseRequest,
                open,
                "Single stream"
            )
        }

        mode = "Checking server capabilities"

        val probe = baseRequest.newBuilder()
            .header("Range", "bytes=0-${PROBE - 1}")
            .build()

        var channel: FileChannel? = null

        var resolved = baseRequest
        var validator = ""
        var size = -1L
        var firstLength = 0L
        var initialWorkers = 1
        var maxWorkers = 1
        var isAdaptive = false

        var fallbackReason = "Single stream fallback"

        // F3.2: header-gated parallel phase started from inside
        // the probe block (after headers validate, before the
        // prefix body finishes). Null when the flag is off or
        // the planner grants no additional workers.
        var gatedThread: Thread? = null

        val gatedOutcome =
            java.util.concurrent.atomic.AtomicReference<
                Result<Int>?
            >(null)

        val immediate = withHttpRetry {
            execute<FluxResult?>(probe) { response ->

            if (response.code == 200) {
                return@execute singleResponse(
                    response,
                    open,
                    "Single: range ignored"
                )
            }

            if (response.code in listOf(400, 403, 405, 416, 501)) {
                fallbackReason = "Single: range rejected"
                metrics.discardMilestones()
                return@execute null
            }

            if (response.code != 206) {
                httpError(response)
            }

            validateType(response)

            negotiatedProtocol = response.protocol.name

            val range = parseRange(response)
                ?: return@execute null

            size = range.third
            firstLength = minOf(PROBE, size)

            if (
                range.first != 0L ||
                range.second != firstLength - 1
            ) {
                return@execute null
            }

            total = size

            if (size == firstLength) {

                mode = "Single: small file"

                val destination = open(response, size)

                val bytes = copy(
                    response,
                    destination,
                    0L,
                    size
                )

                destination.force(false)

                if (destination.size() != size) {
                    throw IOException("Storage mismatch")
                }

                val dominant = dominantWorkers()

                return@execute FluxResult(
                    bytes,
                    1,
                    mode,
                    dominant.first,
                    dominant.second,
                    negotiatedProtocol
                )
            }

            val tag = response.header("ETag")

            if (
                tag == null ||
                !STRONG_ETAG.matches(tag)
            ) {
                fallbackReason = "Single: no strong ETag"
                metrics.discardMilestones()
                return@execute null
            }

            val available = (size - firstLength) / MIN_SEGMENT
            val isH2 = response.protocol == Protocol.HTTP_2

            if (requestedWorkers == 0) {
                isAdaptive = true
                val autoCap = when {
                    size < 16_000_000L -> 4L
                    isH2 -> 4L
                    size < 64_000_000L -> 4L
                    else -> 8L
                }

                maxWorkers = minOf(
                    autoCap,
                    available
                ).toInt()

                initialWorkers = minOf(
                    learnedWorkers.coerceIn(2, 8),
                    maxWorkers
                )
            } else {
                val cap = if (isH2 && requestedWorkers > 6) 6L else requestedWorkers.toLong()
                maxWorkers = minOf(cap, available).toInt()
                initialWorkers = maxWorkers
            }

            if (maxWorkers < 2) {
                fallbackReason = "Single: small file"
                return@execute null
            }

            validator = tag

            resolved = baseRequest.newBuilder()
                .url(response.request.url)
                .build()

            workerLimit = initialWorkers
            mode = if (isAdaptive) {
                "Adaptive: $initialWorkers workers"
            } else {
                "Parallel: $initialWorkers workers"
            }

            val destination = open(response, size)

            channel = destination

            // F3.2: headers are validated (206, Content-Range,
            // strong ETag, total size). The prefix stays
            // exclusively owned by this probe stream; additional
            // workers may start on the remaining interval now
            // instead of after the prefix body completes.
            if (headerGatedActivation) {

                val plan = BurstActivationPlanner.plan(
                    size,
                    firstLength,
                    maxWorkers,
                    MIN_SEGMENT
                )

                if (plan.additionalWorkerBudget >= 1) {

                    val thread = Thread {

                        try {

                            gatedOutcome.set(
                                Result.success(
                                    parallel(
                                        resolved,
                                        firstLength,
                                        size,
                                        validator,
                                        destination,
                                        initialWorkers,
                                        maxWorkers,
                                        isAdaptive,
                                        gatedPrefixPending = true
                                    )
                                )
                            )

                        } catch (t: Throwable) {

                            gatedOutcome.set(
                                Result.failure(t)
                            )
                        }
                    }

                    gatedThread = thread
                    thread.start()
                }
            }

            var prefixSwallowed = false

            try {

                copy(
                    response,
                    destination,
                    0L,
                    firstLength
                )

            } catch (t: Throwable) {

                // Prefix failed: stop gated workers WITHOUT
                // cancelling the whole engine (the tail fallback
                // must stay viable), wait for their cleanup.
                // A collateral "Canceled" prefix failure caused
                // by a gated worker's RangeRejected is swallowed
                // so the tail's single-stream fallback handles
                // it; other worker failures surface as root cause.
                // A genuine prefix failure propagates as before.
                gatedThread?.let { thread ->

                    scheduler?.stop()
                    stopGroup()
                    thread.join()

                    val failure = gatedOutcome.get()
                        ?.exceptionOrNull()

                    if (
                        failure is RangeRejected &&
                        t.message != "Cancelled"
                    ) {

                        // Collateral prefix failure from the
                        // workers' rejection: let the tail's
                        // single-stream fallback handle it.
                        metrics.discardMilestones()
                        prefixSwallowed = true

                    } else if (isCancelled()) {

                        // User cancellation surfaces as
                        // CancellationException (F1.7 contract),
                        // whatever the collateral symptom was
                        // ("Canceled", short read, or worker error).
                        throw CancellationException("Cancelled")

                    } else if (
                        failure != null &&
                        t.message == "Canceled"
                    ) {

                        throw failure
                    }
                }

                if (!prefixSwallowed) throw t
            }

            // F2.4: probe body fully transferred (or, when
            // swallowed, discarded with the abandoned attempt).
            if (!prefixSwallowed) {
                metrics.markProbeComplete()
            }

            null
        }

        }

        if (immediate != null) return immediate

        val destination = channel

        if (destination == null) {
            checkRunning()
            return single(
                baseRequest,
                open,
                fallbackReason
            )
        }

        checkRunning()

        val usedWorkers = try {

            val thread = gatedThread

            if (thread != null) {

                // F3.2: prefix already transferred concurrently;
                // join the gated parallel phase and surface its
                // outcome (RangeRejected handled below exactly
                // like the sequential path).
                thread.join()

                val outcome = gatedOutcome.get()
                    ?: throw IOException(
                        "Parallel activation lost"
                    )

                outcome.getOrThrow()

            } else {

                parallel(
                    resolved,
                    firstLength,
                    size,
                    validator,
                    destination,
                    initialWorkers,
                    maxWorkers,
                    isAdaptive
                )
            }

        } catch (e: RangeRejected) {

            checkRunning()

            synchronized(lock) {
                abortGroup = false
            }

            downloaded.set(0)
            generation++

            return single(
                baseRequest,
                open,
                "Single: parallel safety fallback"
            )
        }

        checkRunning()

        if (downloaded.get() != size) {
            throw IOException("Incomplete parallel download")
        }

        if (destination.size() != size) {
            throw IOException("Final storage mismatch")
        }

        destination.force(false)

        checkRunning()

        val dominant = dominantWorkers()

        return FluxResult(
            size,
            usedWorkers,
            if (isAdaptive) "Adaptive" else "Parallel",
            dominant.first,
            dominant.second,
            negotiatedProtocol,
            metrics.probeCompleteMs(),
            metrics.firstProductiveMs(),
            metrics.eighthActiveMs()
        )
    }
}

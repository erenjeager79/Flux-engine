package com.flux.engine

import okhttp3.Call
import okhttp3.HttpUrl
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

private class AnotherFile : RangeRejected("The server sent another file")

private open class RangeRejected(message: String) :
    IOException(message)

/** Bytes of different versions were stored in one file. */
private class MixedContent :
    RangeRejected("The server sent different versions of this file")

/** Marks one of several requests at the same time. */
private object ParallelRange

private class StorageWriteException(message: String) :
    IOException(message)

/** Shared download address. Signed redirects may expire mid-transfer. */
private class Link(
    val original: HttpUrl,
    resolved: HttpUrl
) {

    @Volatile
    var current: HttpUrl = resolved
        private set

    @Synchronized
    fun expire(used: HttpUrl) {
        if (current == used) current = original
    }

    @Synchronized
    fun renew(resolved: HttpUrl) {
        if (current == original) current = resolved
    }
}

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
class ResumeMismatchException(
    message: String,
    // The server cannot continue any file, whatever it contains.
    val unsupported: Boolean = false
) : IOException(message)

class FluxEngine(
    private val client: OkHttpClient,
    private val learnedWorkers: Int = 4,
    // Experiments. The app leaves them off: none has shown a gain.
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
    private val storageGate: Boolean = false,

    // Saved progress. The app always supplies this.
    private val recovery: FluxRecovery? = null,
    private val outageLimitMs: Long = FluxNetworkLoss.MAX_NETWORK_WAIT_MS,
    private val checkpointMs: Long = 10_000L,
    private val maximumAuto: Int = 16,

    // How long a download with progress outlives an outage.
    private val patientOutageMs: Long = outageLimitMs,

    // Optional: compares 8 and 16 workers once in a large download.
    private val compareWorkers: Boolean = false,
    // From this size on, the number of workers may change during the
    // download. Smaller files end before that could matter.
    private val adjustableFrom: Long = Long.MAX_VALUE,
    // From this size on, a file without a reliable version is also
    // downloaded over several connections. Smaller ones are not worth
    // the comparison.
    private val unprovenFrom: Long = UNPROVEN_FROM,
    // Connections over a second network, once one is given to
    // [useSecondNetwork].
    private val secondConnections: Int = 0,
    private val secondFrom: Long = VALUABLE_BYTES,
    // Memory for received data while the storage is busy. 0 means that
    // each connection writes for itself.
    private val writeBehind: Long = 0L,

    // The addresses of the server, if [client] uses them.
    private val routes: FluxRoutes? = null
) {
    init {
        // The journal cannot describe a prefix that is still
        // arriving beside the parallel ranges.
        require(!headerGatedActivation || recovery == null)
    }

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

    /** Time that all workers together spent writing. */
    val writeNanos = AtomicLong(0)

    /** Speeds that Auto has measured with different counts. */
    val measured: List<FluxWorkerSearch.Measured>
        get() = lastSchedule?.measuredWorkers().orEmpty()

    val refusals: Int
        get() = lastSchedule?.refusals() ?: 0

    val comparison: String?
        get() = lastSchedule?.comparisonResult()

    // What the user chose: 0 is Auto, -1 is not known yet.
    private val chosenWorkers = AtomicInteger(-1)

    /** True once the user has changed the number by hand. */
    @Volatile
    var changedByHand = false
        private set

    /** The number that the user chose, or 0 while Auto decides. */
    val choice: Int
        get() = chosenWorkers.get().coerceAtLeast(0)

    /**
     * Uses [count] connections from now on, or Auto if it is 0. Before
     * the size is known, the choice is only remembered. False if this
     * file does not allow a change.
     */
    fun chooseWorkers(count: Int): Boolean {

        require(count in 0..FluxWorkerSearch.MOST)

        chosenWorkers.set(count)
        changedByHand = true
        choiceChanged = true
        applyChoice()

        // Without parallel ranges there is only one connection.
        return total <= 0L || total >= adjustableFrom &&
            (scheduler != null || downloaded.get() <= PROBE)
    }

    private fun applyChoice() {

        val schedule = scheduler ?: return

        if (total < adjustableFrom) return

        synchronized(chosenWorkers) {
            schedule.choose(
                chosenWorkers.get().takeIf { it > 0 }
                    ?.coerceAtMost(schedule.maximumWorkers)
            )

            workerLimit = schedule.workerTarget()
        }
    }

    // Why requests had to be repeated. Never contains an address.
    private val reasons =
        java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()

    val retryReasons: Map<String, Int>
        get() = reasons.mapValues { it.value.get() }

    /** Answers with which the server itself refused a connection. */
    val serverRefusals: Int
        get() = LIMITING.sumOf {
            reasons[FluxRetryReason.http(it)]?.get() ?: 0
        }

    private fun countRetry(e: IOException) {
        retries.incrementAndGet()
        reasons.getOrPut(FluxRetryReason.of(e)) { AtomicInteger() }
            .incrementAndGet()
    }
    /**
     * Length of the beginning that parallel workers have completely
     * written. It is never written again.
     */
    fun finishedPrefix(): Long {
        val missing = lastSchedule?.missing() ?: return 0L
        return missing.firstOrNull()?.start ?: total.coerceAtLeast(0L)
    }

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

        const val UNPROVEN_FROM = 64L * 1024 * 1024
        private const val BUFFER = 131072
        private const val PROBE = 262144L

        // Arrives at once with the headers of the answer.
        private const val START_PROBE = 8192L
        private const val MIN_SEGMENT = 1048576L
        private const val CHUNK_MEDIUM = 2097152L
        private const val CHUNK_LARGE = 4194304L
        private const val MAX_CHUNK_RETRIES = 3

        // Limits once the server has proven it can serve the file.
        private const val MAX_SERVER_RETRIES = 10
        private const val SERVER_BACKOFF_LIMIT = 30_000L
        private const val NETWORK_BACKOFF_LIMIT = 5_000L
        private const val LONG_OUTAGE_MS = 600_000L
        private const val LONG_OUTAGE_BACKOFF = 60_000L

        // In an outage all workers together try about this often.
        private const val OUTAGE_PROBE_MS = 2_000L
        private const val SETTLED_OUTAGE_MS = 30_000L
        private const val OUTAGE_MS = 3_000L

        // Saved progress worth protecting from an automatic restart.
        private const val VALUABLE_BYTES = 67108864L
        private const val BATCH_NANOS = 200_000_000L

        // Checks before a pasted link may continue a file.
        private const val SAMPLE = 65536
        private const val RANDOM_SAMPLES = 6

        // The bytes were received a moment ago by the same session.
        private const val RECONNECT_SAMPLES = 1

        // A connection that has delivered data and is silent for this
        // long is replaced, if the server can continue the file.
        private const val SILENCE_MS = 10_000L

        // Journal prefix for downloads over one connection. The tag
        // and the date follow, or "-" if the server sends none.
        private const val WEAK = "weak "

        // Journal entry of a file with parts of different versions. It
        // is never continued.
        private const val MIXED = "mixed"

        // Each part of such a file starts this much early. The bytes
        // must equal those that another connection has received.
        private const val OVERLAP = 8192

        private const val SECOND_BUFFER = 131072

        // The second network is given up after this many refusals of
        // one connection.
        private const val SECOND_ATTEMPTS = 6

        // Answers of servers that cannot send a part of a file.
        private val NO_RANGES = setOf(200, 400, 405, 416, 501)

        private const val NO_TAG = "Single: no strong ETag"

        private const val DIFFERENT_VERSIONS =
            "The server sent different versions of this file"

        private const val START_AGAIN =
            "To start again, delete the unfinished file first; " +
                "progress kept"

        private val EXPIRED_LINK = setOf(401, 403, 404, 410)

        // Servers use these when there are too many connections.
        private val LIMITING = setOf(403, 429, 503)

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

    /** Bytes that an earlier session had already stored. */
    @Volatile
    var resumedBytes = 0L
        private set

    /** True if every worker lost the network at some point. */
    @Volatile
    var interrupted = false
        private set

    @Volatile
    var generation = 0
        private set

    private val cancelled = AtomicBoolean(false)

    private val lock = Any()
    private val calls = mutableSetOf<Call>()

    private var abortGroup = false

    @Volatile
    private var adaptiveRun = false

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
    private var pausedByUser = false

    // The phone has no network at all: wait without a time limit.
    @Volatile
    private var held = false

    private val pauseRequested: Boolean
        get() = pausedByUser || held

    /** True while the finished file is checked and published. */
    @Volatile
    var publishing = false
        private set

    @Volatile
    private var saveSoon: (() -> Unit)? = null

    // F4.11: scheduler start offset (probe prefix length)
    // for coverage snapshots; -1 until parallel() runs.
    @Volatile
    private var parallelStart = -1L

    // Kept after parallel() ends, unlike [scheduler].
    @Volatile
    private var lastSchedule: FluxScheduler? = null

    fun pause() {

        // Speed measurements from this run are no longer fair.
        interrupted = true

        pausedByUser = true

        saveSoon?.invoke()
    }

    fun resume() {

        pausedByUser = false

        released()
    }

    fun isPaused(): Boolean = pausedByUser

    /**
     * Follows the phone's network. While there is none, workers wait
     * like in a pause, so an outage of many hours needs no retries.
     */
    fun holdForNetwork(waiting: Boolean) {

        if (held == waiting) return

        held = waiting

        if (waiting) {
            interrupted = true
            dropConnections()
            saveSoon?.invoke()
        } else {
            wakes.incrementAndGet()
            released()
        }
    }

    fun isHeld(): Boolean = held

    /** Most connections that may download this file. */
    val maximumWorkers: Int
        get() = lastSchedule?.maximumWorkers ?: 1
    /**
     * The phone uses another network now. Connections of the old one
     * would only end after a long timeout, so they are closed, and the
     * best number of connections is searched again from [start] on.
     */
    fun networkChanged(start: Int = 4) {

        interrupted = true
        forgetSpeeds = true
        moved = true

        scheduler?.networkChanged(start)

        dropConnections()
    }

    /** Ends a wait before the next attempt. */
    fun retryNow() {
        wakes.incrementAndGet()
    }

    /** Time without any data while a connection was wanted. */
    fun idleMillis(): Long = scheduler?.quietMillis() ?: 0L

    /** Closes connections. The cause is known, so none of them counts
     * as a failure of the server. */
    private fun dropConnections() {

        // Before the calls end, so every one of them is recognized.
        drops.incrementAndGet()
        wakes.incrementAndGet()

        val current = synchronized(lock) { calls - secondCalls }

        current.forEach { it.cancel() }

        client.connectionPool.evictAll()
    }

    // A client whose connections use another network than the phone's
    // normal one. Null while there is none.
    @Volatile
    private var second: OkHttpClient? = null

    private val secondCalls = mutableSetOf<Call>()

    /** What the second network has delivered. */
    val secondBytes: Long
        get() = lastSchedule?.extraBytes() ?: 0L

    // It rests, because it does not help or is being compared.
    @Volatile
    private var secondRests = false

    /** The second network is much faster than the normal one. */
    @Volatile
    var onSecondFaster: (() -> Unit)? = null

    /** What happened, for the speed log. It never names an address. */
    @Volatile
    var onEvent: ((String) -> Unit)? = null

    /** Repairs after a collapse of the speed. */
    @Volatile
    var rescues = 0
        private set

    @Volatile
    var rescuesHelped = 0
        private set

    /** Connections without data while others receive some. */
    val silentConnections: Int
        get() = scheduler?.silent() ?: 0

    /** Data of each connection number, also after the end. */
    val connectionBytes: List<Long>
        get() = lastSchedule?.delivered().orEmpty()

    // Old speeds mean nothing after a pause.
    @Volatile
    private var forgetSpeeds = false

    // The user has just chosen another number of connections.
    @Volatile
    private var choiceChanged = false

    @Volatile
    private var moved = false

    // Why the second network is no longer used for this file.
    @Volatile
    var secondProblem: String? = null
        private set

    /** Also downloads over [client], or stops doing so if it is null. */
    fun useSecondNetwork(client: OkHttpClient?) {

        val before = second

        if (before === client) return

        second = client
        secondRests = false
        forgetSpeeds = true

        val current = synchronized(lock) { secondCalls.toList() }

        current.forEach { it.cancel() }

        before?.connectionPool?.evictAll()

        scheduler?.wake()
    }

    private val drops = AtomicInteger(0)
    private val wakes = AtomicInteger(0)

    // Workers wait for the end of an outage.
    @Volatile
    private var outageWaits = false

    private fun released() {

        if (pauseRequested) return

        forgetSpeeds = true

        // Before the workers wake, so the wait is not an outage.
        scheduler?.resumed()

        synchronized(pauseGate) { pauseGate.notifyAll() }
    }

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
     * Ranges that were really written. It stays exact after the
     * transfer stops: a failed parallel download has holes, so the
     * byte counter alone must never be read as "0 to N is present".
     */
    fun snapshotCoverage(): List<FluxCoverageInterval> {

        val schedule = lastSchedule

        if (schedule == null) {

            val done = downloaded.get()

            return if (done > 0L) {
                listOf(FluxCoverageInterval(0L, done))
            } else {
                emptyList()
            }
        }

        val covered = mutableListOf<FluxCoverageInterval>()

        // In gated mode the prefix is still arriving.
        var from = if (headerGatedActivation) parallelStart else 0L

        for (gap in schedule.missing()) {

            if (gap.start > from) {
                covered.add(FluxCoverageInterval(from, gap.start))
            }

            from = gap.endExclusive
        }

        if (from < total) {
            covered.add(FluxCoverageInterval(from, total))
        }

        return covered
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
        over: OkHttpClient = client,
        lease: FluxLease? = null,
        block: (Response) -> T
    ): T {

        checkRunning()

        val call = over.newCall(request)

        synchronized(lock) {
            checkRunning()

            if (abortGroup) {
                throw CancellationException("Worker group stopped")
            }

            calls.add(call)

            if (over !== client) secondCalls.add(call)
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
            request.header("If-Range") != null ||
                request.tag(ParallelRange::class.java) != null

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

        lease?.running = call

        try {

            // The range may have ended just before this was known.
            if (
                lease?.copyOf != null &&
                scheduler?.isUseful(lease) != true
            ) throw IOException("No longer needed")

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
                secondCalls.remove(call)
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

    /**
     * Returns a value that is safe to send as If-Range, or null.
     *
     * A date is only trusted when the server sends no ETag at all
     * and the file is clearly older than the response (RFC 9110).
     */
    private fun strongValidator(response: Response): String? {

        val tag = response.header("ETag")

        if (tag != null) {
            return tag.takeIf { STRONG_ETAG.matches(it) }
        }

        val modified =
            response.headers.getDate("Last-Modified")
                ?: return null

        val served =
            response.headers.getDate("Date")
                ?: return null

        if (served.time - modified.time < 60_000L) return null

        return response.header("Last-Modified")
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

                val writing = System.nanoTime()

                write(
                    channel,
                    buffer,
                    count,
                    offset + received
                )

                writeNanos.addAndGet(System.nanoTime() - writing)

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
        reason: String,
        continuable: Boolean = false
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

        // A repeated attempt overwrites the file from the start.
        downloaded.set(0L)

        val identity = weakIdentity(response)

        if (continuable) limitSilence(response)

        val bytes = saving(channel, length, identity, 0L) { saved ->
            copy(response, channel, 0L, length, saved)
        }

        if (channel.size() != bytes) {
            throw IOException("Stored size mismatch")
        }

        flush(channel)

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

    /**
     * Describes a file that arrives over one connection. Even without
     * a tag and a date the progress is saved: the size and samples of
     * the content are compared before it is continued.
     */
    private fun weakIdentity(response: Response): String =
        WEAK + (response.header("ETag") ?: "-") + "\t" +
            // The time of the answer says nothing about the file.
            (response.header("Last-Modified")
                ?.takeIf { it != response.header("Date") } ?: "-")

    /** The tag and the date of a file without a reliable version. */
    private fun weakParts(validator: String): List<String?> =
        validator.removePrefix(WEAK).split('\t')
            .map { value -> value.takeIf { it != "-" } }

    /** True if [response] is not clearly another version. */
    private fun sameVersion(
        response: Response,
        validator: String
    ): Boolean {

        if (!validator.startsWith(WEAK)) {
            return strongValidator(response) == validator
        }

        val (tag, modified) = weakParts(validator)
        val date = response.header("Last-Modified")

        return (tag == null || response.header("ETag") == tag) &&
            (modified == null || date == null || date == modified)
    }

    /** Notices a dead connection sooner than the usual timeout. */
    private fun limitSilence(response: Response) {

        val usual = client.readTimeoutMillis.toLong()

        response.body?.source()?.timeout()?.timeout(
            if (usual > 0L) minOf(usual, SILENCE_MS) else SILENCE_MS,
            TimeUnit.MILLISECONDS
        )
    }

    /**
     * Saves the progress of a sequential copy while it runs, beside
     * the copy, so that a slow flush does not hold up the download.
     */
    private fun <T> saving(
        channel: FileChannel,
        size: Long,
        identity: String?,
        offset: Long,
        block: ((Long) -> Unit) -> T
    ): T {

        if (recovery == null || identity == null || size <= 0L) {
            return block {}
        }

        // Only grows after the bytes before it were written.
        val written = AtomicLong(offset)

        val failure =
            java.util.concurrent.atomic.AtomicReference<IOException?>(
                null
            )

        fun save(): IOException? {

            val position = written.get()

            return checkpoint(
                channel,
                size,
                identity,
                if (position < size) {
                    listOf(Segment(position, size))
                } else {
                    emptyList()
                }
            )
        }

        // Never interrupted: that would close the file.
        val saver = Executors.newSingleThreadScheduledExecutor()

        saver.scheduleWithFixedDelay(
            {
                if (System.nanoTime() - nextFlush >= 0L) {
                    save()?.let { failure.compareAndSet(null, it) }
                }
            },
            checkpointMs,
            checkpointMs,
            TimeUnit.MILLISECONDS
        )

        try {
            return block { received ->
                written.set(offset + received)
                failure.get()?.let { throw it }
            }
        } finally {

            saver.shutdown()

            var interruptedHere = false

            while (!saver.isTerminated) {
                try {
                    saver.awaitTermination(1, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    interruptedHere = true
                }
            }

            // Nobody writes any more. Save the exact final state.
            save()

            if (interruptedHere) Thread.currentThread().interrupt()
        }
    }

    /**
     * Continues a sequential download. The size, the server's tag or
     * date if there is one, the start, the end of the saved part and
     * [samples] random places must all match. Otherwise the saved
     * bytes are left alone.
     */
    private fun continueWeak(
        request: Request,
        saved: FluxSnapshot,
        samples: Int,
        onCompared: () -> Unit
    ): FluxResult {

        val (tag, modified) = weakParts(saved.validator)

        var opened: FileChannel? = null

        return resumeDownload(
            request,
            1,
            { response, size ->
                opened ?: checkNotNull(recovery)
                    .reopen(response, size)
                    .also { opened = it }
            },
            ResumeState(
                listOf(
                    FluxCoverageInterval(0L, saved.completed)
                ).filter { it.length > 0L },
                tag,
                saved.size,
                modified
            ),
            saved.validator
        ) { resolved, channel ->

            // A strong tag already proves the version.
            val proven = tag != null && STRONG_ETAG.matches(tag) &&
                recovery?.relinked != true

            // The comparison of the start has covered shorter parts.
            if (!proven && saved.completed > PROBE) {
                compareSamples(resolved, channel, saved, samples) {
                    sameVersion(it, saved.validator)
                }
            }

            onCompared()
        }
    }

    /**
     * Downloads over one connection. After an interruption it goes on
     * where it stopped. [earlier] is the progress of an older session.
     */
    private fun single(
        request: Request,
        open: (Response, Long) -> FileChannel,
        reason: String,
        earlier: FluxSnapshot? = null,
        continuable: Boolean = false
    ): FluxResult {

        var restarted = earlier != null
        var samples = RANDOM_SAMPLES

        if (earlier == null) {
            samples = RECONNECT_SAMPLES
        } else {
            resumedBytes = earlier.completed
        }

        return withHttpRetry {

            val saved = if (restarted) {
                recovery?.load()?.takeIf {
                    it.validator.startsWith(WEAK) &&
                        it.completed > 0L
                }
            } else {
                null
            }

            // Hours of work are never thrown away without a question.
            if (
                saved == null && restarted && recovery != null &&
                total > 0L && downloaded.get() >= VALUABLE_BYTES
            ) {
                throw IOException("The saved part cannot be opened now")
            }

            restarted = true

            if (saved != null) {

                try {

                    return@withHttpRetry continueWeak(
                        request, saved, samples
                    ) {
                        samples = RECONNECT_SAMPLES
                    }

                } catch (e: IOException) {

                    if (!mayStartAgain(e, saved)) {

                        if (e !is ResumeMismatchException) throw e

                        throw IOException(
                            if (e.unsupported) {
                                "${e.message}. $START_AGAIN"
                            } else {
                                "${e.message}; progress kept"
                            },
                            e
                        )
                    }
                }

                downloaded.set(0L)
                resumedBytes = 0L
            }

            execute(request) { response ->
                singleResponse(response, open, reason, continuable)
            }
        }
    }

    /**
     * True if the server cannot continue and so little is saved that
     * downloading it again is no loss.
     */
    private fun mayStartAgain(
        e: IOException,
        saved: FluxSnapshot
    ): Boolean =
        saved.completed < VALUABLE_BYTES &&
            recovery?.relinked != true &&
            (
                e is ResumeMismatchException && e.unsupported ||
                    e is FluxHttpException && e.status == 403
                )


    private fun transferLease(
        request: Request,
        link: Link,
        address: HttpUrl,
        lease: FluxLease,
        size: Long,
        validator: String,
        channel: FileChannel,
        schedule: FluxScheduler,
        buffer: ByteArray,
        over: OkHttpClient = client
    ) {
        try {
            receive(
                request, link, address, lease, size, validator,
                channel, schedule, buffer, over
            )
        } finally {
            // Whatever happens to the range now, its bytes are stored.
            // A storage error is more important than any other.
            behind?.await(lease)
        }
    }

    private fun receive(
        request: Request,
        link: Link,
        address: HttpUrl,
        lease: FluxLease,
        size: Long,
        validator: String,
        channel: FileChannel,
        schedule: FluxScheduler,
        buffer: ByteArray,
        over: OkHttpClient
    ) {

        checkRunning()

        // F4.11: abort before opening a request while
        // paused; the lease is re-transferred on resume.
        throwIfPaused()

        val bounds = schedule.bounds(lease)

        val start = bounds.first
        val end = bounds.second

        if (start >= end) return

        lease.call = null

        val overlaps = proof

        // Bytes before and after the range, only for the comparison.
        val lead = if (overlaps == null) {
            0
        } else {
            minOf(OVERLAP.toLong(), start).toInt()
        }
        val trail = overlaps?.writtenFrom(end, size) ?: 0

        val first = start - lead
        val last = end + trail - 1

        val rangeRequest = request.newBuilder()
            .url(address)
            .header("Range", "bytes=$first-$last")
            .also {
                if (overlaps == null) {
                    it.header("If-Range", validator)
                } else {
                    // Without a strong tag If-Range is not allowed.
                    it.tag(ParallelRange::class.java, ParallelRange)
                }
            }
            .build()

        execute(rangeRequest, over, lease) { response ->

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

            // Only the original address may redirect to a new one.
            if (
                response.request.url != address &&
                address != link.original
            ) {
                throw RangeRejected(
                    "Worker URL changed"
                )
            }

            if (!sameVersion(response, validator)) {
                throw RangeRejected(
                    "Resource validator changed"
                )
            }

            val range = parseRange(response)
                ?: throw RangeRejected(
                    "Invalid Content-Range"
                )

            if (
                range.first != first ||
                range.second != last ||
                range.third != size
            ) {
                throw RangeRejected(
                    "Unexpected range boundaries"
                )
            }

            link.renew(response.request.url)

            mode = describe(schedule)

            val body = response.body
                ?: throw IOException(
                    "Missing response body"
                )

            val declared = body.contentLength()

            if (
                declared >= 0 &&
                declared != last - first + 1
            ) {
                throw java.io.EOFException(
                    "Incorrect response length"
                )
            }

            // HTTP/2 streams share one connection, so ending one of
            // them cannot improve anything.
            if (response.protocol != Protocol.HTTP_2) {
                lease.call = workerCall.get()
            }

            body.byteStream().use { source ->

                if (lead > 0) {
                    overlaps?.before(first, readFully(source, lead))
                }

                // The source returns about 8 KiB per read, so
                // reads are combined before taking locks and
                // writing to storage.
                var filled = 0

                fun commit(): Boolean {

                    if (filled == 0) return true

                    val count = filled

                    filled = 0

                    return store(
                        lease,
                        size,
                        channel,
                        schedule,
                        buffer,
                        count
                    )
                }

                while (true) {

                    checkRunning()

                    // F4.11: committed bytes already advanced
                    // the lease bounds; aborting here keeps
                    // the remainder for resume re-request.
                    throwIfPaused()

                    val current = schedule.bounds(lease)

                    val limit = minOf(
                        current.second - current.first,
                        buffer.size.toLong()
                    ).toInt()

                    if (limit <= 0) break

                    var started = 0L

                    try {

                        while (filled < limit) {

                            checkRunning()

                            val count = source.read(
                                buffer,
                                filled,
                                limit - filled
                            )

                            if (count == -1) {
                                throw java.io.EOFException(
                                    "Incomplete range response"
                                )
                            }

                            metrics.payloadBytes.addAndGet(
                                count.toLong()
                            )

                            workerCall.get()?.let {
                                watchdog.progress(it)
                            }

                            filled += count

                            // Slow connections still report
                            // progress promptly.
                            val now = System.nanoTime()

                            if (started == 0L) {
                                started = now
                            } else if (
                                now - started >= BATCH_NANOS
                            ) {
                                break
                            }
                        }

                    } catch (e: IOException) {

                        // Keep what arrived before the fault.
                        checkRunning()
                        commit()

                        throw e
                    }

                    // False means the end of this range now
                    // belongs to another worker.
                    if (!commit()) break
                }

                if (trail > 0 && schedule.bounds(lease).first == end) {
                    overlaps?.after(end, readFully(source, trail))
                }

                lease.call = null
            }
        }
    }

    private fun readFully(
        source: java.io.InputStream,
        count: Int
    ): ByteArray {

        val bytes = ByteArray(count)
        var filled = 0

        while (filled < count) {

            checkRunning()

            val read = source.read(bytes, filled, count - filled)

            if (read == -1) {
                throw java.io.EOFException("Incomplete range response")
            }

            filled += read
            metrics.payloadBytes.addAndGet(read.toLong())
            metrics.discardedPayloadBytes.addAndGet(read.toLong())

            workerCall.get()?.let { watchdog.progress(it) }
        }

        return bytes
    }

    // Set while a file without a reliable version is downloaded over
    // several connections.
    @Volatile
    private var proof: OverlapProof? = null

    /** The server sent different files without a tag. */
    @Volatile
    var differentVersions = false
        private set

    // The file has parts that do not belong together.
    @Volatile
    private var mixed = false

    /** Places where two connections have delivered the same bytes. */
    val comparedPlaces: Int
        get() = proof?.compared?.get() ?: 0

    /**
     * Shows that all connections receive the same file: neighboring
     * parts overlap, and both must have the same bytes there.
     */
    private inner class OverlapProof(
        private val channel: FileChannel,
        private val schedule: FluxScheduler
    ) {
        val compared = AtomicInteger(0)

        // Overlaps whose other side has not been written yet.
        private val waiting = ArrayList<Pair<Long, ByteArray>>()

        /** How many bytes from [position] on can be compared. */
        fun writtenFrom(position: Long, size: Long): Int {

            val gap = schedule.missing()
                .firstOrNull { it.endExclusive > position }

            return ((gap?.start ?: size) - position)
                .coerceIn(0L, OVERLAP.toLong())
                .toInt()
        }

        private fun isWritten(from: Long, length: Int): Boolean =
            schedule.missing().none {
                it.start < from + length && it.endExclusive > from
            }

        private fun equal(from: Long, bytes: ByteArray): Boolean {
            compared.incrementAndGet()
            return bytes.contentEquals(
                readStored(channel, from, bytes.size)
            )
        }

        /** True if [bytes] are what other connections wrote. */
        fun matches(from: Long, bytes: ByteArray): Boolean =
            bytes.isEmpty() ||
                isWritten(from, bytes.size) && equal(from, bytes)

        /**
         * [bytes] lie before a part of which nothing was accepted yet.
         * So a difference has not damaged the file.
         */
        fun before(from: Long, bytes: ByteArray) {

            if (!isWritten(from, bytes.size)) {
                synchronized(waiting) { waiting.add(from to bytes) }
                return
            }

            if (!equal(from, bytes)) {
                differentVersions = true
                throw AnotherFile()
            }
        }

        /**
         * True if it is not known yet whether all stored parts belong
         * together.
         */
        fun isOpen(): Boolean {

            // A difference is remembered in [mixed].
            runCatching { settle() }

            return synchronized(waiting) { waiting.isNotEmpty() }
        }

        /** [bytes] lie behind a part that was accepted. */
        fun after(from: Long, bytes: ByteArray) {
            if (!equal(from, bytes)) throw damaged()
        }

        /** Compares what has been written since. */
        fun settle(final: Boolean = false) {

            val gaps = schedule.missing()

            val ready = synchronized(waiting) {
                waiting.filter { (from, bytes) ->
                    gaps.none {
                        it.start < from + bytes.size &&
                            it.endExclusive > from
                    }
                }.also { waiting.removeAll(it.toSet()) }
            }

            if (!ready.all { (from, bytes) -> equal(from, bytes) }) {
                throw damaged()
            }

            if (final && synchronized(waiting) { waiting.isNotEmpty() }) {
                throw IOException("Incomplete range coverage")
            }
        }

        private fun damaged(): MixedContent {
            mixed = true
            differentVersions = true
            return MixedContent()
        }
    }

    private fun describe(schedule: FluxScheduler): String {

        val kind = when {
            choice > 0 && total >= adjustableFrom -> "Chosen"
            adaptiveRun -> "Adaptive"
            else -> "Parallel"
        }
        return "$kind: ${schedule.workerTarget()} workers"
    }

    private fun store(
        lease: FluxLease,
        size: Long,
        channel: FileChannel,
        schedule: FluxScheduler,
        buffer: ByteArray,
        count: Int
    ): Boolean {

        val reservation = schedule.reserve(lease, count)

        val amount = reservation.second

        // F3.5: bytes past a shortened range are never useful.
        if (count > amount) {
            metrics.discardedPayloadBytes
                .addAndGet((count - amount).toLong())
        }

        if (amount <= 0) return false

        val later = behind

        if (later != null) {

            val started = System.nanoTime()

            later.put(lease, reservation.first, buffer, amount)

            // Only the time that a connection had to wait.
            writeNanos.addAndGet(System.nanoTime() - started)

        } else {
            persist(
                lease, size, channel, schedule, buffer,
                reservation.first, amount
            )
        }

        return amount == count
    }

    // Writes for all connections, if there is one.
    @Volatile
    private var behind: FluxWriteBehind? = null

    /** Writes reserved bytes. Only then do they count as stored. */
    private fun persist(
        lease: FluxLease,
        size: Long,
        channel: FileChannel,
        schedule: FluxScheduler,
        buffer: ByteArray,
        position: Long,
        amount: Int
    ) {
        val writeStartNs = System.nanoTime()

        try {

            write(
                channel,
                buffer,
                amount,
                position
            )

        } catch (e: IOException) {
            throw FluxStorageException(e)
        }

        val writeNs = System.nanoTime() - writeStartNs

        if (behind == null) writeNanos.addAndGet(writeNs)

        schedule.storageWriteSample(writeNs, amount)

        val successful =
            downloaded.addAndGet(amount.toLong())

        metrics.progress(successful, size)

        schedule.committed(lease, amount, successful)

        // The outage is over, so nobody needs to wait any longer.
        if (outageWaits) {
            outageWaits = false
            wakes.incrementAndGet()
        }

        // F2.4: first parallel bytes committed.
        metrics.markFirstProductive()

        workerLimit = schedule.workerTarget()

        tailSplits.set(schedule.splits.get())
    }

    /** Longest and total time spent flushing, for diagnostics. */
    @Volatile
    var flushes = 0
        private set

    @Volatile
    var flushMillis = 0L
        private set

    @Volatile
    private var nextFlush = System.nanoTime()

    @Volatile
    private var flushFailure: IOException? = null

    /**
     * Flushes the file. After one failure the system may drop the
     * unwritten pages and report success next time, so every later
     * flush of this transfer fails too.
     */
    private fun flush(channel: FileChannel) {

        flushFailure?.let { throw FluxStorageException(it) }

        val started = System.nanoTime()

        try {
            channel.force(false)
        } catch (e: IOException) {
            flushFailure = e
            throw FluxStorageException(e)
        }

        val ended = System.nanoTime()

        flushes++
        flushMillis += (ended - started) / 1_000_000L

        // Slow storage is flushed less often, so that flushing takes
        // at most about 5% of the time.
        nextFlush = ended +
            ((ended - started) * 20L).coerceAtMost(60_000_000_000L)
    }

    /**
     * Records progress. The snapshot is taken before the flush, so
     * the journal never claims bytes that are not on disk. Returns
     * the storage error if the flush failed.
     */
    @Synchronized
    private fun checkpoint(
        channel: FileChannel,
        size: Long,
        validator: String,
        missing: List<Segment>
    ): IOException? {

        val target = recovery ?: return null

        val version = if (mixed) MIXED else validator

        // Paused or waiting: there is nothing new to protect.
        if (missing == lastSaved && !mixed) return null

        try {
            flush(channel)
        } catch (e: IOException) {
            return e
        }

        // A journal that cannot be written only costs repeated data.
        runCatching {
            target.save(FluxSnapshot(size, version, missing))
            lastSaved = missing
        }

        return null
    }

    private var lastSaved: List<Segment>? = null

    /**
     * Forgets the progress before the file is written from its start.
     * That is only allowed if little is lost. Deleting a larger part
     * is the user's decision.
     */
    @Synchronized
    private fun forget() {

        val kept = recovery?.load()

        if (kept != null && kept.completed >= VALUABLE_BYTES) {
            throw IOException(
                "This download can only start from zero. $START_AGAIN"
            )
        }

        recovery?.clear()
        lastSaved = null
    }

    /** Decides whether a failed range is attempted again. */
    private fun mayRetry(
        e: IOException,
        attempts: Int,
        schedule: FluxScheduler,
        redirected: Boolean,
        busy: Boolean = false,
        lease: FluxLease? = null
    ): Boolean {

        if (e is MixedContent) return false

        // An expired redirect is renewed even before the first
        // block has arrived.
        if (
            redirected &&
            e is FluxHttpException && e.status in EXPIRED_LINK
        ) return attempts < MAX_CHUNK_RETRIES

        // Later failures are judged more patiently than a server
        // that has never delivered a usable range.
        // An early 403 can be a limit on the number of connections.
        // Then other requests of the same moment do succeed.
        val proven =
            resumedBytes > 0L || schedule.hasProgress() ||
                lease != null &&
                e is FluxHttpException && e.status == 403 &&
                schedule.awaitProgress(lease)
        // Only this extra connection is refused. Others download.
        if (
            proven && e is FluxHttpException &&
            e.status in LIMITING && busy
        ) return true

        if (!proven) {
            return retryable(e) && (
                attempts < MAX_CHUNK_RETRIES ||
                    (
                        FluxNetworkLoss.isNetworkLoss(e) &&
                            schedule.quietMillis() < outageLimitMs
                        )
                )
        }

        return when {

            // Mirrors behind one address can disagree briefly.
            e is RangeRejected ->
                attempts < MAX_CHUNK_RETRIES

            e is FluxHttpException &&
                e.status in EXPIRED_LINK ->
                attempts < MAX_CHUNK_RETRIES

            // A dropped network can interrupt a handshake. A bad
            // certificate is never retried.
            e is javax.net.ssl.SSLHandshakeException ->
                generateSequence<Throwable>(e) { it.cause }
                    .none {
                        it is java.security.cert
                            .CertificateException
                    } && schedule.quietMillis() < patientOutageMs

            !retryable(e) -> false

            e is FluxHttpException ->
                attempts < MAX_SERVER_RETRIES

            // Keep trying while any worker still progresses, and
            // for a bounded time after the last useful byte.
            else -> schedule.quietMillis() < patientOutageMs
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
        original: HttpUrl,
        firstLength: Long,
        size: Long,
        validator: String,
        channel: FileChannel,
        initialWorkers: Int,
        maxWorkers: Int,
        adaptive: Boolean,
        ranges: List<Segment>? = null,

        // F3.2: true when the prefix stream is still transferring
        // concurrently (header-gated). The final coverage check
        // below must then be skipped: downloaded lags size until
        // the prefix completes. download() re-checks coverage
        // after joining both phases, so safety is unchanged.
        gatedPrefixPending: Boolean = false,

        // Most workers that Auto uses.
        automatic: Int = maxWorkers
    ): Int {
        val link = Link(original, request.url)

        // Small files are finished before a second network helps.
        val extra = if (size >= secondFrom) secondConnections else 0

        adaptiveRun = adaptive

        val schedule = FluxScheduler(
            firstLength,
            size,
            initialWorkers,
            maxWorkers,
            adaptive,
            adaptiveV2 = adaptiveV2,
            rangeV2 = rangeV2,
            tailPlanMode = if (tailPlanV2) 2 else 0,
            storageGate = storageGate,
            ranges = ranges,
            fastStart = adaptive,
            automatic = automatic,
            extra = extra
        )
        parallelStart = firstLength
        proof = if (validator.startsWith(WEAK)) {
            OverlapProof(channel, schedule)
        } else {
            null
        }

        behind = if (writeBehind > 0L) {
            FluxWriteBehind(writeBehind) { lease, position, data, count ->
                persist(
                    lease, size, channel, schedule, data, position, count
                )
            }
        } else {
            null
        }

        if (compareWorkers) schedule.compare(FluxWorkerComparison())

        scheduler = schedule
        lastSchedule = schedule
        applyChoice()
        if (isCancelled()) {
            schedule.stop()
            checkRunning()
        }

        val failure =
            java.util.concurrent.atomic.AtomicReference<Throwable?>(
                null
            )

        val pool = Executors.newFixedThreadPool(
            maxWorkers + extra
        )

        val futures =
            mutableListOf<java.util.concurrent.Future<Unit>>()

        val connections = FluxSlowConnections()
        val rescue = FluxRescue()
        val both = FluxBothNetworks()

        rescue.onEvent = { onEvent?.invoke(it) }
        both.onEvent = { onEvent?.invoke(it) }

        rescue.onTest = {
            routes?.tryAnother()
            // Not one of the old connections again.
            client.connectionPool.evictAll()
        }

        rescue.onFaster = { worker ->
            routes?.follow(schedule.callOf(worker))
        }

        fun restSecond(on: Boolean) {
            secondRests = on
            if (on) {
                synchronized(lock) { secondCalls.toList() }
                    .forEach { it.cancel() }
            }
            schedule.wake()
        }

        fun improve() {

            val now = System.nanoTime()

            if (forgetSpeeds) {
                forgetSpeeds = false
                rescue.reset(moved)
                both.reset()
                if (secondRests) restSecond(false)
                moved = false
            }

            if (choiceChanged) {
                choiceChanged = false
                rescue.changing(now, another = true)
            }

            val limited = schedule.recentlyLimited()

            when (
                both.inspect(
                    now, downloaded.get(), schedule.extraBytes(),
                    extra > 0 && second != null && secondProblem == null,
                    limited, schedule.left()
                )
            ) {
                FluxBothNetworks.Action.NONE -> Unit
                FluxBothNetworks.Action.REST -> restSecond(true)
                FluxBothNetworks.Action.CONTINUE -> restSecond(false)
                FluxBothNetworks.Action.SWAP -> onSecondFaster?.invoke()
            }

            schedule.comparing(both.measuring)

            schedule.endSilent()

            if (both.measuring) {
                rescue.reset()
                schedule.repairing(false)
                return
            }

            val renewed = rescue.inspect(
                now, schedule.connections(), limited, schedule.left()
            )

            rescues = rescue.started
            rescuesHelped = rescue.helped

            schedule.repairing(rescue.busy)

            renewed.forEach { schedule.replaceConnection(it) }

            if (rescue.busy) return

            val leaving = routes?.leaving()

            if (leaving != null) {
                rescue.changing(now)
                schedule.replaceConnection(leaving)
                return
            }

            val slow = connections.inspect(
                now / 1_000_000L, schedule.workers(), limited
            )

            if (slow != null) schedule.replaceConnection(slow)
        }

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

                    // A mistake here must not end the timer.
                    runCatching { improve() }
                }
            },
            500L,
            500L,
            TimeUnit.MILLISECONDS
        )

        // Never interrupted: interrupting a thread that is using a
        // FileChannel closes the file for every worker.
        val checkpoints =
            Executors.newSingleThreadScheduledExecutor()

        if (recovery != null) {

            // Workers need a moment to stop writing.
            saveSoon = {
                runCatching {
                    checkpoints.schedule(
                        {
                            checkpoint(
                                channel,
                                size,
                                validator,
                                schedule.missing()
                            )
                        },
                        400L,
                        TimeUnit.MILLISECONDS
                    )
                }
            }

            checkpoints.scheduleWithFixedDelay(
                {
                    if (System.nanoTime() - nextFlush >= 0L) {
                        checkpoint(
                            channel,
                            size,
                            validator,
                            schedule.missing()
                        )?.let {
                            if (failure.compareAndSet(null, it)) {
                                schedule.stop()
                                stopGroup()
                            }
                        }
                    }
                },
                checkpointMs,
                checkpointMs,
                TimeUnit.MILLISECONDS
            )
        }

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

                            val lease = schedule.acquire(
                                worker,
                                // With HTTP/2 both requests would share
                                // one connection.
                                negotiatedProtocol != "HTTP_2"
                            ) ?: break

                            if (lease.copyOf != null) {
                                requestAgain(
                                    request, link, lease, size,
                                    validator, channel, schedule, buffer
                                )
                                continue
                            }

                            // Round 12: network-loss parks
                            // for THIS lease; attempts (the
                            // bounded retry budget) are not
                            // consumed while the radio/DNS
                            // is down.
                            var networkWaits = 0
                            var networkWaitMs = 0L

                            while (true) {

                                checkRunning()

                                schedule.awaitPermission(lease)

                                if (lease.taken) break

                                val address = link.current
                                val before = drops.get()

                                schedule.requested(lease)

                                try {

                                    transferLease(
                                        request,
                                        link,
                                        address,
                                        lease,
                                        size,
                                        validator,
                                        channel,
                                        schedule,
                                        buffer
                                    )

                                    schedule.complete(lease)

                                    proof?.settle()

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

                                } catch (e: CancellationException) {

                                    checkRunning()

                                    // A second request was faster.
                                    if (lease.taken) break

                                    throw e

                                } catch (e: IOException) {

                                    checkRunning()

                                    if (lease.taken) break

                                    if (failure.get() != null) {
                                        return@Callable Unit
                                    }

                                    // Not a failure of the server.
                                    if (lease.replacing) {
                                        lease.replacing = false
                                        metrics.rescued
                                            .incrementAndGet()
                                        continue
                                    }

                                    // Closed by Flux itself.
                                    if (
                                        drops.get() != before &&
                                        e !is FluxStorageException
                                    ) continue

                                    schedule.failed()

                                    if (
                                        !mayRetry(
                                            e,
                                            lease.attempts,
                                            schedule,
                                            address != link.original,
                                            schedule.othersReceive(lease),
                                            lease
                                        )
                                    ) {
                                        if (lease.taken) break
                                        throw e
                                    }

                                    val http =
                                        e as? FluxHttpException

                                    if (
                                        http != null &&
                                        http.status in EXPIRED_LINK
                                    ) {
                                        link.expire(address)
                                    }

                                    // The first 403 may only mean that
                                    // the redirect has expired.
                                    val refused = http != null && (
                                        http.status == 429 ||
                                            http.status == 503 ||
                                            http.retryAfter != null ||
                                            http.status == 403 &&
                                            lease.attempts > 0
                                        )

                                    val delay = if (
                                        http?.retryAfter != null
                                    ) {
                                        FluxRetry.delay(
                                            http.retryAfter,
                                            lease.attempts
                                        )
                                    } else {
                                        FluxRetry.recoveryDelay(
                                            lease.attempts,
                                            when {
                                                http != null ->
                                                    SERVER_BACKOFF_LIMIT
                                                schedule.idleMillis() >=
                                                    SETTLED_OUTAGE_MS ->
                                                    outageDelay()
                                                else ->
                                                    NETWORK_BACKOFF_LIMIT
                                            }
                                        )
                                    }

                                    lease.attempts++
                                    lease.recovered = 0L

                                    countRetry(e)
                                    val outage = http == null &&
                                        schedule.idleMillis() >=
                                            OUTAGE_MS

                                    if (outage) {
                                        interrupted = true
                                        outageWaits = true

                                        // The second network can load
                                        // this range in the meantime.
                                        if (schedule.extraDelivers()) {
                                            schedule.release(lease)
                                            waitRetry(delay)
                                            break
                                        }
                                    }

                                    mode = if (outage) {
                                        "Waiting for network"
                                    } else {
                                        "Recovery: retry ${lease.attempts}"
                                    }

                                    if (refused) {

                                        val exact =
                                            http?.retryAfter != null

                                        if (
                                            schedule.refused(
                                                lease, delay, exact
                                            )
                                        ) break

                                        // While others download, the file
                                        // itself is still available. Then
                                        // only this connection waits.
                                        if (
                                            schedule.othersReceive(lease)
                                        ) {
                                            lease.attempts = minOf(
                                                lease.attempts,
                                                MAX_CHUNK_RETRIES - 1
                                            )

                                            if (!exact) waitRetry(delay)
                                        }
                                    } else {

                                        // An outage is not evidence
                                        // of too many workers.
                                        if (
                                            !outage &&
                                            schedule.broke(lease)
                                        ) break

                                        waitRetry(delay)
                                    }
                                }
                            }

                            mode = describe(schedule)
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

            val secondLink = Link(original, original)

            for (worker in 0 until extra) {

                futures.add(pool.submit(Callable<Unit> {
                    try {
                        secondWorker(
                            maxWorkers + worker, request, secondLink,
                            size, validator, channel, schedule
                        ) { failure.get() != null }
                    } catch (t: Throwable) {
                        if (failure.compareAndSet(null, t)) {
                            schedule.stop()
                            stopGroup()
                        }
                    }
                }))
            }

            futures.forEach { it.get() }

            checkRunning()

            failure.get()?.let { throw it }

            if (!gatedPrefixPending && downloaded.get() != size) {
                throw IOException(
                    "Incomplete range coverage"
                )
            }

            proof?.settle(final = true)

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

            saveSoon = null

            checkpoints.shutdown()

            var stoppedEarly = false

            for (service in listOf(pool, checkpoints)) {

                while (!service.isTerminated) {

                    try {

                        service.awaitTermination(
                            1,
                            TimeUnit.SECONDS
                        )

                    } catch (_: InterruptedException) {
                        stoppedEarly = true
                    }
                }
            }

            behind?.close()
            behind = null

            // No writer is left. Save the exact final state.
            checkpoint(
                channel, size, validator, schedule.missing()
            )

            scheduler = null

            if (stoppedEarly) {

                Thread.currentThread().interrupt()

                throw CancellationException(
                    "Interrupted"
                )
            }
        }
    }

    /** Slow last parts that a second request has finished. */
    val rescuedEnds: Int
        get() = lastSchedule?.rescuedEnds ?: 0

    /** Data of all second requests, needed or not. */
    val copiedEndBytes = AtomicLong(0L)

    /**
     * Requests the end of a slow range a second time. The bytes stay in
     * memory until the first connection loses its claim to them, so no
     * byte ever has two writers. A failure here changes nothing.
     */
    private fun requestAgain(
        request: Request,
        link: Link,
        copy: FluxLease,
        size: Long,
        validator: String,
        channel: FileChannel,
        schedule: FluxScheduler,
        buffer: ByteArray
    ) {
        val overlaps = proof

        val lead = if (overlaps == null) {
            0
        } else {
            minOf(OVERLAP.toLong(), copy.cursor).toInt()
        }
        val trail = overlaps?.writtenFrom(copy.end, size) ?: 0

        val first = copy.cursor - lead
        val last = copy.end + trail - 1
        val address = link.current

        var received = 0

        val bytes = try {

            if (pauseRequested) {
                schedule.dropCopy(copy, unused = true)
                return
            }

            execute(
                request.newBuilder()
                    .url(address)
                    .header("Range", "bytes=$first-$last")
                    .also {
                        if (overlaps == null) {
                            it.header("If-Range", validator)
                        } else {
                            it.tag(ParallelRange::class.java, ParallelRange)
                        }
                    }
                    .build(),
                lease = copy
            ) { response ->

                if (response.code != 206) httpError(response)

                validateType(response)

                if (
                    !sameVersion(response, validator) ||
                    parseRange(response) != Triple(first, last, size)
                ) throw RangeRejected("Another file")

                val source = checkNotNull(response.body).byteStream()
                val bytes = ByteArray((last - first + 1).toInt())

                while (received < bytes.size) {

                    checkRunning()

                    if (pauseRequested || !schedule.isUseful(copy)) {
                        throw IOException("No longer needed")
                    }

                    val count = source.read(
                        bytes, received, bytes.size - received
                    )

                    if (count == -1) throw java.io.EOFException()

                    received += count
                    metrics.payloadBytes.addAndGet(count.toLong())
                    copiedEndBytes.addAndGet(count.toLong())
                    workerCall.get()?.let { watchdog.progress(it) }
                }

                bytes
            }

        } catch (e: Throwable) {

            // Also an answer in an unexpected form, or no memory.
            checkRunning()

            metrics.discardedPayloadBytes.addAndGet(received.toLong())

            schedule.dropCopy(
                copy, e is FluxHttpException || e is RangeRejected
            )
            return
        }

        // Without a reliable version the neighbors must be equal.
        if (
            overlaps != null && !(
                overlaps.matches(first, bytes.copyOf(lead)) &&
                    overlaps.matches(
                        copy.end, bytes.copyOfRange(
                            bytes.size - trail, bytes.size
                        )
                    )
                )
        ) {
            metrics.discardedPayloadBytes.addAndGet(received.toLong())
            schedule.dropCopy(copy, true)
            return
        }

        val slow = copy.copyOf
        val lease = schedule.takeOver(copy)

        metrics.discardedPayloadBytes.addAndGet(
            received - (lease?.remaining ?: 0L)
        )

        if (lease == null) return

        // Its worker may wait for an answer or for its next attempt.
        if (slow?.ended == true) {
            slow.running?.cancel()
            wakes.incrementAndGet()
        }

        while (true) {

            val (from, end) = schedule.bounds(lease)
            val count = minOf(end - from, buffer.size.toLong()).toInt()

            if (count <= 0) break

            System.arraycopy(
                bytes, (from - first).toInt(), buffer, 0, count
            )

            store(lease, size, channel, schedule, buffer, count)
        }

        behind?.await(lease)

        schedule.complete(lease)

        proof?.settle()
    }

    /**
     * A connection over the second network. It is only a help: its
     * failures give the range back and never end the download.
     */
    private fun secondWorker(
        worker: Int,
        request: Request,
        link: Link,
        size: Long,
        validator: String,
        channel: FileChannel,
        schedule: FluxScheduler,
        failed: () -> Boolean
    ) {
        val buffer = ByteArray(SECOND_BUFFER)
        var failures = 0

        while (true) {

            checkRunning()

            if (pauseRequested) awaitResume()

            if (failed()) return

            val over = second

            if (over == null || secondProblem != null || secondRests) {
                if (!schedule.rest(1_000L)) return
                continue
            }

            val lease = schedule.acquire(worker) ?: return

            // It may have waited long for work.
            if (over !== second || secondRests || pauseRequested) {
                schedule.release(lease)
                continue
            }

            val address = link.current

            schedule.requested(lease)

            try {

                transferLease(
                    request, link, address, lease, size, validator,
                    channel, schedule, buffer, over
                )

                schedule.complete(lease)

                proof?.settle()

                failures = 0

            } catch (_: PausedSignal) {

                schedule.release(lease)

            } catch (e: CancellationException) {

                checkRunning()

                if (!lease.taken) throw e

            } catch (e: IOException) {

                checkRunning()

                if (lease.taken) continue

                if (failed()) return

                if (e is FluxStorageException || e is MixedContent) {
                    throw e
                }

                val received = lease.delivered > 0L
                val replacing = lease.replacing

                schedule.release(lease)

                // The network was taken away, or Flux ended the
                // connection itself.
                if (over !== second || secondRests || replacing) continue

                failures = if (received) 1 else failures + 1

                if (e is FluxHttpException && e.status in EXPIRED_LINK) {
                    link.expire(address)
                }

                if (
                    failures >= SECOND_ATTEMPTS &&
                    (e is RangeRejected || e is FluxHttpException)
                ) {
                    secondProblem = if (e is FluxHttpException) {
                        "HTTP ${e.status}"
                    } else {
                        "another file"
                    }
                }

                if (
                    !schedule.rest(
                        FluxRetry.recoveryDelay(
                            failures, NETWORK_BACKOFF_LIMIT
                        )
                    )
                ) return
            }
        }
    }

    /** Most connections that Intelligent Auto may reach. */
    private fun autoCap(size: Long, http2: Boolean): Int = minOf(
        maximumAuto.coerceAtLeast(2),
        when {
            http2 || size < 64_000_000L -> 4
            size >= FluxRangePolicy.LARGE_FILE -> FluxWorkerSearch.MOST
            else -> 8
        }
    )

    /** Most connections that the user may choose. */
    private fun mostWorkers(http2: Boolean): Int =
        if (http2) 6 else FluxWorkerSearch.MOST

    /** Longest wait of one worker, so that all share the probing. */
    private fun outageDelay(): Long {

        val shared = OUTAGE_PROBE_MS * workerLimit.coerceAtLeast(1)

        return java.util.concurrent.ThreadLocalRandom.current()
            .nextLong(shared / 2, shared * 3 / 2)
            .coerceAtLeast(NETWORK_BACKOFF_LIMIT)
    }

    private fun waitRetry(delay: Long) {

        val started = wakes.get()

        val deadline =
            System.nanoTime() + delay * 1_000_000L

        while (true) {

            checkRunning()

            val left = deadline - System.nanoTime()

            if (left <= 0 || wakes.get() != started) return

            Thread.sleep(
                minOf(
                    if (outageWaits) 250L else 50L,
                    (left / 1_000_000L)
                        .coerceAtLeast(1L)
                )
            )
        }
    }

    /** True unless the error is about storage or the file itself. */
    private fun isTransport(e: IOException): Boolean =
        FluxNetworkLoss.isNetworkLoss(e) ||
            FluxNetworkLoss.isBroken(e) ||
            e.message == "Canceled" ||
            e.message == "Socket closed"

    /** Same limits as [mayRetry], for requests outside a range. */
    private fun <T> withHttpRetry(
        operation: () -> T
    ): T {

        var attempt = 0
        var networkWaits = 0
        var lossStarted = 0L
        var furthest = -1L
        var received = 0L
        var fruitless = 0

        while (true) {

            checkRunning()

            // A request must not start on a network that is not allowed.
            if (pauseRequested) awaitResume()

            val before = drops.get()

            try {
                return operation()
            } catch (e: IOException) {

                checkRunning()

                // Closed by Flux itself.
                if (drops.get() != before && isTransport(e)) {
                    interrupted = true
                    continue
                }

                if (
                    FluxNetworkLoss.isNetworkLoss(e) ||
                    FluxNetworkLoss.isBroken(e)
                ) {

                    // New data ends one outage and starts another.
                    // Receiving the same bytes again does not.
                    val payload = metrics.payloadBytes.get()

                    if (downloaded.get() > furthest) {
                        furthest = downloaded.get()
                        lossStarted = System.nanoTime()
                        networkWaits = 0
                        fruitless = 0
                    } else if (
                        payload > received &&
                        ++fruitless >= MAX_CHUNK_RETRIES
                    ) {
                        // The server answers but never gets further.
                        throw e
                    }

                    received = payload

                    val waited =
                        (System.nanoTime() - lossStarted) / 1_000_000L

                    val limit = if (
                        resumedBytes > 0L || downloaded.get() > 0L
                    ) {
                        patientOutageMs
                    } else {
                        outageLimitMs
                    }

                    if (waited >= limit) throw e

                    countRetry(e)
                    interrupted = true
                    mode = "Waiting for network"

                    waitRetry(
                        FluxRetry.recoveryDelay(
                            networkWaits++,
                            if (waited >= LONG_OUTAGE_MS) {
                                LONG_OUTAGE_BACKOFF
                            } else {
                                NETWORK_BACKOFF_LIMIT
                            }
                        )
                    )

                    if (pauseRequested) {
                        awaitResume()
                        lossStarted = System.nanoTime()
                    }

                } else if (
                    e is FluxHttpException &&
                    retryable(e) &&
                    attempt < MAX_CHUNK_RETRIES
                ) {

                    val delay = FluxRetry.delay(e.retryAfter, attempt)

                    countRetry(e)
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
        resume: ResumeState,
        // Set by the journal path, which also compares the start.
        identity: String? = null,
        compare: (Request, FileChannel) -> Unit = { _, _ -> }
    ): FluxResult {

        val weakEtag = resume.etag
        val strongEtag = weakEtag?.takeIf {
            STRONG_ETAG.matches(it)
        }
        val lastModified = resume.lastModified

        // The journal path compares the content as well.
        if (identity == null &&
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

                if (identity != null && response.code in NO_RANGES) {

                    throw ResumeMismatchException(
                        "This server cannot continue a download",
                        unsupported = true
                    )
                }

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

                if (
                    identity != null &&
                    covered.isNotEmpty() &&
                    !sameStart(
                        response,
                        checkNotNull(channel),
                        minOf(PROBE, size),
                        covered[0].endExclusive
                    )
                ) {
                    throw ResumeMismatchException(
                        "The server file is different"
                    )
                }

                null
            }
        }

        val destination = channel
            ?: throw IOException("Resume channel missing")

        val coveredBytes = covered.sumOf { it.length }
        val gaps = gapsOf(covered, size)

        downloaded.set(coveredBytes)
        metrics.progress(coveredBytes, size)

        compare(resolved, destination)

        // Round 10: validator-free resume is single-stream
        // only (sequential prefix continuation).
        // Appending is only correct after one unbroken prefix.
        // With holes, one worker must fill the exact gaps.
        val prefix = covered.isEmpty() ||
            (covered.size == 1 && covered[0].start == 0L)

        val singleMode = strongEtag == null ||
            (prefix && requestedWorkers == 1)

        if (singleMode) {

            return singleResume(
                resolved,
                open,
                strongEtag,
                weakEtag,
                lastModified,
                size,
                coveredBytes,
                destination,
                identity
            )
        }

        val http2 = negotiatedProtocol == Protocol.HTTP_2.name
        val automatic = autoCap(size, http2)
        val adjustable = size >= adjustableFrom

        val maxWorkers = when {
            adjustable -> mostWorkers(http2)
            requestedWorkers == 0 -> automatic
            else -> requestedWorkers.coerceIn(1, 16)
        }

        val initialWorkers = if (adjustable && choice > 0) {
            minOf(choice, maxWorkers)
        } else {
            minOf(
                learnedWorkers.coerceIn(2, 16), maxWorkers,
                if (requestedWorkers == 0) automatic else maxWorkers
            )
        }

        workerLimit = if (adjustable) initialWorkers else maxWorkers

        mode = "Parallel: $workerLimit workers (resuming)"
        val usedWorkers = try {

            parallel(
                resolved,
                baseRequest.url,
                0L,
                size,
                // Non-null: singleMode==false implies a
                // strong validator (see singleMode above).
                strongEtag!!,
                destination,
                initialWorkers,
                maxWorkers,
                adjustable || requestedWorkers == 0,
                gaps.map { Segment(it.start, it.endExclusive) },
                automatic = if (adjustable) automatic else maxWorkers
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

        flush(destination)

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
        probeChannel: FileChannel,
        identity: String?
    ): FluxResult {

        val reason = "Single stream (resumed)"

        if (offset >= size) {

            if (probeChannel.size() != size) {

                throw IOException("Stored size mismatch")
            }

            flush(probeChannel)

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

            mode = reason
            limitSilence(response)

            saving(channel, size, identity, offset) { saved ->
                copy(
                    response,
                    channel,
                    offset,
                    size - offset,
                    saved
                )
            }

            if (channel.size() != size) {

                throw IOException("Stored size mismatch")
            }

            flush(channel)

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

    /** Compares the server's first bytes with the saved ones. */
    private fun sameStart(
        response: Response,
        channel: FileChannel,
        expected: Long,
        available: Long
    ): Boolean {

        val head = response.body?.bytes()
            ?: throw IOException("Missing response body")

        if (head.size.toLong() != expected) {
            throw IOException("Incomplete segment")
        }

        val length = minOf(expected, available).toInt()

        val stored = readStored(channel, 0L, length) ?: return false

        return head.copyOf(length).contentEquals(stored)
    }

    private fun readStored(
        channel: FileChannel,
        offset: Long,
        length: Int
    ): ByteArray? {

        val stored = ByteBuffer.allocate(length)

        while (stored.hasRemaining()) {

            val count = channel.read(
                stored,
                offset + stored.position()
            )

            if (count < 0) return null
        }

        return stored.array()
    }

    /**
     * Reopens saved bytes when the start of the file still matches
     * the server. Returns null if the content is different.
     */
    private fun resume(
        response: Response,
        snapshot: FluxSnapshot,
        firstLength: Int
    ): FileChannel? {

        val channel = checkNotNull(recovery)
            .reopen(response, snapshot.size)

        if (
            !sameStart(
                response,
                channel,
                firstLength.toLong(),
                firstLength.toLong()
            )
        ) return null

        resumedBytes = snapshot.completed

        downloaded.set(resumedBytes)

        return channel
    }

    /** Explains why a new link cannot continue [saved], if so. */
    private fun relinkConflict(
        saved: FluxSnapshot,
        size: Long,
        validator: String
    ): String? {

        fun isTag(value: String) = value.startsWith("\"")

        return when {

            size != saved.size ->
                "The new link has a file of a different size"

            // Another kind of validator proves nothing either way.
            saved.validator != validator &&
                isTag(saved.validator) == isTag(validator) ->
                "The new link has a different file version"

            tooLittle(saved) ->
                "Too little is saved to compare the new link"

            else -> null
        }
    }

    /**
     * The start is compared first, then random places of the rest. The
     * first connection can be the slowest one, so the start itself may
     * be short although much is saved.
     */
    private fun tooLittle(saved: FluxSnapshot): Boolean =
        saved.completed < PROBE ||
            saved.missing.any { it.start < START_PROBE }

    /**
     * Compares the end of the saved data and random positions with
     * the server. The start was compared before.
     */
    private fun compareSamples(
        request: Request,
        channel: FileChannel,
        saved: FluxSnapshot,
        samples: Int = RANDOM_SAMPLES,
        sameVersion: (Response) -> Boolean
    ) {

        val source = if (recovery?.relinked == true) {
            "The new link"
        } else {
            "The server"
        }

        mode = "Comparing the saved part"

        var from = 0L

        val parts = saved.missing
            .map { gap ->
                Segment(from, gap.start).also { from = gap.endExclusive }
            }
            .plus(Segment(from, saved.size))
            .filter { it.length > 0L }

        val stored = parts.filter { it.length >= SAMPLE }

        // Stopped in the first moment: then all of it is compared, or
        // the longest parts of it.
        val short = if (stored.isEmpty()) {
            parts.sortedByDescending { it.length }.take(samples + 1)
        } else {
            emptyList()
        }

        val points = stored.takeLast(1)
            .map { it.endExclusive - SAMPLE }.toMutableList()

        repeat(if (stored.isEmpty()) 0 else samples) {

            var offset = kotlin.random.Random
                .nextLong(stored.sumOf { it.length - SAMPLE + 1 })

            for (part in stored) {

                val choices = part.length - SAMPLE + 1

                if (offset < choices) {
                    points.add(part.start + offset)
                    break
                }

                offset -= choices
            }
        }

        for (
            part in points.map { Segment(it, it + SAMPLE) } + short
        ) {
            val point = part.start
            val last = part.endExclusive - 1

            val bytes = withHttpRetry {
                execute(
                    request.newBuilder()
                        .header("Range", "bytes=$point-$last")
                        .build()
                ) { response ->

                    if (response.code !in setOf(200, 206)) {
                        httpError(response)
                    }

                    if (
                        response.code != 206 ||
                        parseRange(response) !=
                        Triple(point, last, saved.size) ||
                        !sameVersion(response)
                    ) {
                        throw IOException(
                            "$source cannot be compared; " +
                                "progress kept"
                        )
                    }

                    response.body?.bytes()
                }
            }

            if (
                bytes == null ||
                !bytes.contentEquals(
                    readStored(channel, point, part.length.toInt())
                )
            ) {
                throw IOException(
                    "$source has a different file; progress kept"
                )
            }
        }
    }

    fun download(
        request: Request,
        requestedWorkers: Int,
        // Coverage of an earlier run without a journal.
        resume: ResumeState? = null,
        openNew: (Response, Long) -> FileChannel
    ): FluxResult =
        transfer(request, requestedWorkers, resume, openNew)
            .also { publishing = true }

    private fun transfer(
        request: Request,
        requestedWorkers: Int,
        resume: ResumeState?,
        openNew: (Response, Long) -> FileChannel
    ): FluxResult {

        // Saved progress is forgotten before it is overwritten.
        val open = { response: Response, length: Long ->

            // A pasted link may continue a file, never replace it.
            if (recovery?.relinked == true) {
                throw IOException(
                    "The new link has a different file; progress kept"
                )
            }

            forget()
            openNew(response, length)
        }

        require(requestedWorkers in setOf(0, 1, 2, 4, 8, 16))

        check(startedOnce.compareAndSet(false, true)) {
            "Engine generation already used"
        }

        checkRunning()

        // Unless the user was faster on the screen.
        chosenWorkers.compareAndSet(-1, requestedWorkers)

        val baseRequest = request.newBuilder()
            .removeHeader("Range")
            .removeHeader("If-Range")
            .header("Accept-Encoding", "identity")
            .build()

        val saved = recovery?.load()

        if (saved?.validator == MIXED) {
            throw IOException("$DIFFERENT_VERSIONS. $START_AGAIN")
        }

        // Progress over one connection has only one gap: its end.
        val beginning = saved?.takeIf {
            it.validator.startsWith(WEAK) &&
                it.missing.size <= 1 &&
                it.missing.all { gap -> gap.endExclusive == it.size }
        }

        if (saved != null && saved.validator.startsWith(WEAK)) {

            if (
                recovery?.relinked == true &&
                tooLittle(saved)
            ) {
                throw IOException(
                    "Too little is saved to compare the new link; " +
                        "progress kept"
                )
            }

            if (
                beginning != null &&
                (saved.size < unprovenFrom || requestedWorkers == 1)
            ) {
                return single(
                    baseRequest, open, "Single stream", earlier = saved
                )
            }
        }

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
            recovery == null &&
            (
                requestedWorkers == 1 ||
                (
                    requestedWorkers == 0 &&
                    learnedWorkers == 1
                )
            )
        ) {
            return single(
                baseRequest,
                open,
                "Single stream"
            )
        }

        mode = "Checking server capabilities"

        // Nothing else runs until its answer has arrived completely. So
        // it is as short as possible: over a slow connection 256 KB take
        // seconds. Without saved progress there is nothing to compare.
        val probed = when {
            recovery == null -> PROBE
            saved == null -> START_PROBE
            else -> (saved.missing.firstOrNull()?.start ?: PROBE)
                .coerceIn(START_PROBE, PROBE)
        }

        val probe = baseRequest.newBuilder()
            .header("Range", "bytes=0-${probed - 1}")
            .build()

        var channel: FileChannel? = null

        var resolved = baseRequest
        var validator = ""
        var size = -1L
        var firstLength = 0L
        var initialWorkers = 1
        var maxWorkers = 1
        var automatic = 0
        var isAdaptive = false
        var ranges: List<Segment>? = null
        var relinkedFrom: FluxSnapshot? = null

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

            if (
                saved != null &&
                response.code in
                listOf(200, 400, 403, 405, 416, 501)
            ) {
                // One connection knows more ways to continue.
                if (beginning != null) return@execute null

                throw IOException(
                    "Server refused to resume (HTTP ${response.code}); progress kept"
                )
            }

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
            firstLength = minOf(probed, size)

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

                flush(destination)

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

            val tag = when {

                // The saved part was compared the same way.
                saved != null && saved.validator.startsWith(WEAK) &&
                    saved.size == size &&
                    sameVersion(response, saved.validator) ->
                    saved.validator

                else -> strongValidator(response)
                    ?: weakIdentity(response).takeIf {
                        recovery != null && size >= unprovenFrom &&
                            requestedWorkers != 1
                    }
            }

            if (tag == null) {

                if (saved != null && saved.size == size) {
                    throw IOException(
                        "Cannot confirm the server file; progress kept"
                    )
                }

                fallbackReason = NO_TAG
                metrics.discardMilestones()
                return@execute null
            }

            // The size is the best sign of a new version here.
            if (
                saved != null && saved.size != size &&
                saved.validator.startsWith(WEAK) &&
                recovery?.relinked != true
            ) {
                throw IOException(
                    "The server has a file of another size; progress kept"
                )
            }

            // A pasted link must describe the same file.
            if (recovery?.relinked == true && saved != null) {

                relinkConflict(saved, size, tag)?.let {
                    throw IOException("$it; progress kept")
                }

            // Same size but another identity is ambiguous: mirrors
            // can disagree. Never discard hours of work on a guess.
            } else if (
                saved != null &&
                saved.size == size &&
                saved.validator != tag
            ) {
                throw IOException(
                    "Server reports a different file version; progress kept"
                )
            }

            val matching = saved?.takeIf {
                it.size == size &&
                    it.missing.all { range ->
                        range.start >= firstLength
                    }
            }

            val available = (size - firstLength) / MIN_SEGMENT
            val isH2 = response.protocol == Protocol.HTTP_2

            if (size >= adjustableFrom) {

                // The user may choose another number at any time, so
                // more workers are ready than Auto uses.
                val wanted = choice

                isAdaptive = true
                maxWorkers = mostWorkers(isH2)
                automatic = minOf(autoCap(size, isH2), maxWorkers)

                initialWorkers = if (wanted == 0) {
                    minOf(learnedWorkers.coerceIn(2, 16), automatic)
                } else {
                    minOf(wanted, maxWorkers)
                }
            } else if (requestedWorkers == 0) {
                isAdaptive = true
                maxWorkers = minOf(
                    autoCap(size, isH2).toLong(),
                    available
                ).toInt()

                initialWorkers = minOf(
                    learnedWorkers.coerceIn(2, 16),
                    maxWorkers
                )
            } else {
                val cap = if (isH2 && requestedWorkers > 6) 6L else requestedWorkers.toLong()
                maxWorkers = minOf(cap, available).toInt()
                initialWorkers = maxWorkers
            }

            val resumableSingle =
                requestedWorkers == 1 && size >= VALUABLE_BYTES

            if (
                maxWorkers < 2 &&
                matching == null &&
                !resumableSingle
            ) {
                fallbackReason = if (requestedWorkers == 1) {
                    "Single stream"
                } else {
                    "Single: small file"
                }
                return@execute null
            }

            maxWorkers = maxWorkers.coerceAtLeast(1)
            initialWorkers = initialWorkers.coerceAtLeast(1)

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

            if (matching != null) {

                channel = resume(
                    response,
                    matching,
                    firstLength.toInt()
                )

                if (channel != null) {

                    relinkedFrom = matching.takeIf {
                        recovery?.relinked == true ||
                            tag.startsWith(WEAK)
                    }

                    ranges = matching.missing

                    return@execute null
                }

                if (recovery?.relinked == true) {
                    throw IOException(
                        "The new link has a different file; progress kept"
                    )
                }

                if (tag.startsWith(WEAK)) {
                    throw IOException(
                        "The server has a different file; progress kept"
                    )
                }
            }

            val destination = open(response, size)

            channel = destination

            if (matching != null) {

                // The probe was consumed by the comparison.
                ranges = listOf(Segment(0L, size))

            } else {
            // F3.2: headers are validated (206, Content-Range,
            // strong ETag, total size). The prefix stays
            // exclusively owned by this probe stream; additional
            // workers may start on the remaining interval now
            // instead of after the prefix body completes.
            if (headerGatedActivation && !tag.startsWith(WEAK)) {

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
                                        baseRequest.url,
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
                fallbackReason,
                earlier = beginning,
                // The first answer was a correct part of the file.
                continuable = fallbackReason == NO_TAG
            )
        }

        checkRunning()

        relinkedFrom?.let {
            compareSamples(resolved, destination, it) { response ->
                sameVersion(response, validator)
            }
        }

        val usedWorkers = if (ranges?.isEmpty() == true) {

            // Only verification and publication were interrupted.
            1

        } else try {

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
                    baseRequest.url,
                    firstLength,
                    size,
                    validator,
                    destination,
                    initialWorkers,
                    maxWorkers,
                    isAdaptive,
                    ranges,
                    automatic = if (automatic > 0) {
                        automatic
                    } else {
                        maxWorkers
                    }
                )
            }

        } catch (e: RangeRejected) {

            checkRunning()

            if (
                recovery != null &&
                downloaded.get() >= VALUABLE_BYTES
            ) {

                // The server has two versions, and other connections
                // may have received the wrong one. Nothing proves the
                // saved parts any more.
                if (e is AnotherFile && proof?.isOpen() == true) {
                    mixed = true
                }

                if (mixed) {

                    checkpoint(
                        destination, size, validator,
                        lastSchedule?.missing().orEmpty()
                    )

                    throw IOException(
                        "$DIFFERENT_VERSIONS. $START_AGAIN", e
                    )
                }

                // The next start compares the file with the server
                // before deciding whether a restart is necessary.
                throw IOException(
                    "Server stopped serving the same file; progress kept",
                    e
                )
            }

            synchronized(lock) {
                abortGroup = false
            }

            lastSchedule = null
            proof = null
            mixed = false
            lastSaved = null
            downloaded.set(0)
            resumedBytes = 0L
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

        // The byte counter alone cannot prove there are no holes.
        if (lastSchedule?.missing().orEmpty().isNotEmpty()) {
            throw IOException("Incomplete range coverage")
        }

        if (destination.size() != size) {
            throw IOException("Final storage mismatch")
        }

        flush(destination)

        // The download is complete either way. Without this record
        // a failed publication would only repeat the last seconds.
        runCatching {
            recovery?.save(
                FluxSnapshot(size, validator, emptyList())
            )
        }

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

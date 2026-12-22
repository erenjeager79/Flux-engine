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
    val mode: String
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

class FluxEngine(
    private val client: OkHttpClient,
    private val learnedWorkers: Int = 4,
    private val recovery: FluxRecovery? = null,
    private val outageLimitMs: Long = 600_000L,
    private val checkpointMs: Long = 10_000L
) {

    val controller = FluxController()

    val metrics = FluxMetrics()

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

        // Limits once the server has proven it can serve the file.
        private const val MAX_SERVER_RETRIES = 10
        private const val SERVER_BACKOFF_LIMIT = 30_000L
        private const val NETWORK_BACKOFF_LIMIT = 5_000L
        private const val OUTAGE_MS = 3_000L

        // Saved progress worth protecting from an automatic restart.
        private const val VALUABLE_BYTES = 67108864L

        private const val BATCH_NANOS = 200_000_000L

        private val EXPIRED_LINK = setOf(401, 403, 404, 410)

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

    fun cancel() {

        if (!controller.cancel()) return

        cancelled.set(true)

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

        val rangeRequest =
            request.header("Range") != null

        val parallelRequest =
            request.header("If-Range") != null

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

            activeWorkers.decrementAndGet()

            synchronized(lock) {
                calls.remove(call)
            }
        }
    }

    private fun httpError(response: Response): Nothing {

        if (
            response.code in setOf(
                408, 429, 500, 502, 503, 504
            )
        ) {
            throw FluxHttpException(
                response.code,
                response.header("Retry-After")
            )
        }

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

        throw IOException(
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

        val data = ByteBuffer.wrap(buffer, 0, count)

        var position = offset

        while (data.hasRemaining()) {

            checkRunning()

            val written = try {
                channel.write(data, position)
            } catch (e: IOException) {
                throw StorageWriteException(e.message ?: "Storage write failed")
            }

            if (written <= 0) {
                throw StorageWriteException("Storage write failed")
            }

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

        return FluxResult(bytes, 1, reason)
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
        link: Link,
        address: HttpUrl,
        lease: FluxLease,
        size: Long,
        validator: String,
        channel: FileChannel,
        schedule: FluxScheduler,
        buffer: ByteArray
    ) {

        checkRunning()

        val bounds = schedule.bounds(lease)

        val start = bounds.first
        val end = bounds.second

        if (start >= end) return

        val rangeRequest = request.newBuilder()
            .url(address)
            .header(
                "Range",
                "bytes=$start-${end - 1}"
            )
            .header("If-Range", validator)
            .build()

        execute(rangeRequest) { response ->

            when (response.code) {

                200, 416 ->
                    throw RangeRejected(
                        "Resource or range changed"
                    )

                206 -> Unit

                else ->
                    throw FluxHttpException(
                        response.code,
                        response.header("Retry-After")
                    )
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

            if (strongValidator(response) != validator) {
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

            link.renew(response.request.url)

            mode = describe(schedule)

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
            }
        }
    }

    private fun describe(schedule: FluxScheduler): String {

        val kind = if (adaptiveRun) "Adaptive" else "Parallel"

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

        if (amount <= 0) return false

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

        val successful =
            downloaded.addAndGet(amount.toLong())

        metrics.progress(successful, size)

        schedule.committed(lease, amount, successful)

        workerLimit = schedule.workerTarget()

        tailSplits.set(schedule.splits.get())

        return amount == count
    }

    /**
     * Records progress. The snapshot is taken before the flush, so
     * the journal never claims bytes that are not on disk.
     */
    private fun checkpoint(
        schedule: FluxScheduler,
        channel: FileChannel,
        size: Long,
        validator: String
    ) {

        val target = recovery ?: return

        runCatching {

            val missing = schedule.missing()

            channel.force(false)

            target.save(
                FluxSnapshot(size, validator, missing)
            )
        }
    }

    /** Decides whether a failed range is attempted again. */
    private fun mayRetry(
        e: IOException,
        attempts: Int,
        schedule: FluxScheduler
    ): Boolean {

        // Later failures are judged more patiently than a server
        // that has never delivered a usable range.
        val proven =
            resumedBytes > 0L || schedule.hasProgress()

        if (!proven) {
            return retryable(e) &&
                attempts < MAX_CHUNK_RETRIES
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
                    } && schedule.idleMillis() < outageLimitMs

            !retryable(e) -> false

            e is FluxHttpException ->
                attempts < MAX_SERVER_RETRIES

            // Keep trying while any worker still progresses, and
            // for a bounded time after the last useful byte.
            else -> schedule.idleMillis() < outageLimitMs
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
        ranges: List<Segment>?
    ): Int {

        val link = Link(original, request.url)

        adaptiveRun = adaptive

        val schedule = FluxScheduler(
            firstLength,
            size,
            initialWorkers,
            maxWorkers,
            adaptive,
            ranges = ranges,
            fastStart = adaptive
        )

        scheduler = schedule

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
                if (!isCancelled()) {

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

        // Never interrupted: interrupting a thread that is using a
        // FileChannel closes the file for every worker.
        val checkpoints =
            Executors.newSingleThreadScheduledExecutor()

        if (recovery != null) {

            checkpoints.scheduleWithFixedDelay(
                {
                    checkpoint(
                        schedule,
                        channel,
                        size,
                        validator
                    )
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

                            if (failure.get() != null) break

                            val lease =
                                schedule.acquire(worker)
                                    ?: break

                            while (true) {

                                checkRunning()

                                schedule.awaitPermission()

                                val address = link.current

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

                                    break

                                } catch (e: IOException) {

                                    checkRunning()

                                    if (failure.get() != null) {
                                        return@Callable Unit
                                    }

                                    if (
                                        !mayRetry(
                                            e,
                                            lease.attempts,
                                            schedule
                                        )
                                    ) {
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
                                            if (http != null) {
                                                SERVER_BACKOFF_LIMIT
                                            } else {
                                                NETWORK_BACKOFF_LIMIT
                                            }
                                        )
                                    }

                                    lease.attempts++
                                    lease.recovered = 0L

                                    retries.incrementAndGet()

                                    val outage = http == null &&
                                        schedule.idleMillis() >=
                                            OUTAGE_MS

                                    if (outage) interrupted = true

                                    mode = if (outage) {
                                        "Waiting for network"
                                    } else {
                                        "Recovery: retry ${lease.attempts}"
                                    }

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

                                        // An outage is not evidence
                                        // of too many workers.
                                        if (!outage) {
                                            schedule
                                                .individualFailure()
                                        }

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

            futures.forEach { it.get() }

            checkRunning()

            failure.get()?.let { throw it }

            if (downloaded.get() != size) {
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

            stopGroup()

            pool.shutdown()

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

            // No writer is left. Save the exact final state.
            checkpoint(schedule, channel, size, validator)

            scheduler = null

            if (stoppedEarly) {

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

        while (true) {

            checkRunning()

            try {
                return operation()
            } catch (e: FluxHttpException) {

                if (!retryable(e) || attempt >= 3) {
                    throw e
                }

                val delay = FluxRetry.delay(
                    e.retryAfter,
                    attempt
                )

                retries.incrementAndGet()

                mode = "Server retry: ${attempt + 1}"

                attempt++

                waitRetry(delay)
            }
        }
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

        val head = response.body?.bytes()
            ?: throw IOException("Missing response body")

        if (head.size != firstLength) {
            throw IOException("Incomplete segment")
        }

        val channel = checkNotNull(recovery)
            .reopen(response, snapshot.size)

        val stored = ByteBuffer.allocate(firstLength)

        while (stored.hasRemaining()) {

            val count = channel.read(
                stored,
                stored.position().toLong()
            )

            if (count < 0) return null
        }

        if (!head.contentEquals(stored.array())) return null

        resumedBytes = snapshot.completed

        downloaded.set(resumedBytes)

        return channel
    }

    fun download(
        request: Request,
        requestedWorkers: Int,
        openNew: (Response, Long) -> FileChannel
    ): FluxResult {

        // Saved progress is forgotten before it is overwritten.
        val open = { response: Response, length: Long ->
            recovery?.clear()
            openNew(response, length)
        }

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

        val saved = recovery?.load()

        // With recovery available, one worker can also resume.
        if (requestedWorkers == 1 && recovery == null) {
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

        var ranges: List<Segment>? = null

        var fallbackReason = "Single stream fallback"

        val immediate = withHttpRetry {
            execute<FluxResult?>(probe) { response ->

            if (
                saved != null &&
                response.code in
                listOf(200, 400, 403, 405, 416, 501)
            ) {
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
                return@execute null
            }

            if (response.code != 206) {
                httpError(response)
            }

            validateType(response)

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

                return@execute FluxResult(
                    bytes,
                    1,
                    mode
                )
            }

            val tag = strongValidator(response)

            if (tag == null) {

                if (saved != null && saved.size == size) {
                    throw IOException(
                        "Cannot confirm the server file; progress kept"
                    )
                }

                fallbackReason = "Single: no strong ETag"
                return@execute null
            }

            // Same size but another identity is ambiguous: mirrors
            // can disagree. Never discard hours of work on a guess.
            if (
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

            if (requestedWorkers == 0) {
                isAdaptive = true
                val autoCap = when {
                    size < 16_000_000L -> 4L
                    isH2 -> 4L
                    size < 64_000_000L -> 4L
                    size >= FluxRangePolicy.LARGE_FILE -> 16L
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

                    ranges = matching.missing

                    return@execute null
                }
            }

            val destination = open(response, size)

            channel = destination

            if (matching != null) {

                // The probe was consumed by the comparison.
                ranges = listOf(Segment(0L, size))

            } else {

                copy(
                    response,
                    destination,
                    0L,
                    firstLength
                )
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

        val usedWorkers = if (ranges?.isEmpty() == true) {

            // Only verification and publication were interrupted.
            1

        } else try {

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
                ranges
            )

        } catch (e: RangeRejected) {

            checkRunning()

            if (
                recovery != null &&
                downloaded.get() >= VALUABLE_BYTES
            ) {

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

        if (destination.size() != size) {
            throw IOException("Final storage mismatch")
        }

        destination.force(false)

        // The download is complete either way. Without this record
        // a failed publication would only repeat the last seconds.
        runCatching {
            recovery?.save(
                FluxSnapshot(size, validator, emptyList())
            )
        }

        checkRunning()

        return FluxResult(
            size,
            usedWorkers,
            if (isAdaptive) "Adaptive" else "Parallel"
        )
    }
}

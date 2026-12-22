package com.flux.engine

import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Protocol
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class FluxController {

    companion object {
        private val ids = AtomicLong(0)
    }

    val generation = ids.incrementAndGet()

    private val state = AtomicInteger(0)

    fun cancel(): Boolean =
        state.compareAndSet(0, 1)

    fun cancelled(): Boolean =
        state.get() == 1

    fun check() {
        if (cancelled()) {
            throw CancellationException("Cancelled")
        }
    }

    fun beginPublish() {
        if (!state.compareAndSet(0, 2)) {
            throw CancellationException(
                "Publication cancelled"
            )
        }
    }

    fun finish() {
        state.set(3)
    }
}

object FluxBuffers {

    private const val SIZE = 131072

    private val available =
        ArrayBlockingQueue<ByteArray>(20)

    fun acquire(): ByteArray {
        return available.poll() ?: ByteArray(SIZE)
    }

    fun release(buffer: ByteArray) {
        if (buffer.size == SIZE) {
            available.offer(buffer)
        }
    }
}

object FluxRetry {

    fun delay(
        value: String?,
        attempt: Int,
        now: Long = System.currentTimeMillis()
    ): Long {

        if (!value.isNullOrBlank()) {

            val seconds = value.trim().toLongOrNull()

            if (seconds != null && seconds >= 0) {

                if (seconds > 120L) {
                    throw IOException(
                        "Server requested retry after $seconds seconds"
                    )
                }

                return seconds * 1000L
            }

            val date = runCatching {

                val parser = SimpleDateFormat(
                    "EEE, dd MMM yyyy HH:mm:ss zzz",
                    Locale.US
                )

                parser.timeZone =
                    TimeZone.getTimeZone("GMT")

                parser.isLenient = false

                parser.parse(value)?.time

            }.getOrNull()

            if (date != null) {

                val delay =
                    (date - now).coerceAtLeast(0L)

                if (delay > 120000L) {
                    throw IOException(
                        "Server requested a long retry delay"
                    )
                }

                return delay
            }
        }

        val base =
            400L * (1L shl attempt.coerceIn(0, 4))

        return base + java.util.concurrent
            .ThreadLocalRandom.current()
            .nextLong(200L)
    }

    /** Bounded backoff for faults that a long transfer should outlive. */
    fun recoveryDelay(attempt: Int, limit: Long): Long {

        val base =
            400L * (1L shl attempt.coerceIn(0, 16))

        return minOf(base, limit) + java.util.concurrent
            .ThreadLocalRandom.current()
            .nextLong(200L)
    }
}

/**
 * Range sizes for very large files.
 *
 * Each request costs at least one idle round trip, so requests are
 * sized by time. Ranges shrink only when little work is left, which
 * keeps workers finishing together at any file size.
 */
object FluxRangePolicy {

    private const val MIB = 1024L * 1024

    const val LARGE_FILE = 1024L * MIB

    const val MINIMUM = 4L * MIB
    const val INITIAL = 16L * MIB
    const val MAXIMUM = 128L * MIB

    private const val SECONDS_PER_REQUEST = 20.0

    fun size(
        unassigned: Long,
        workers: Int,
        bytesPerSecondPerWorker: Double
    ): Long {

        val wanted = if (bytesPerSecondPerWorker > 0.0) {
            (bytesPerSecondPerWorker * SECONDS_PER_REQUEST)
                .toLong()
        } else {
            INITIAL
        }

        val fairShare =
            unassigned / (2L * workers.coerceAtLeast(1))

        return minOf(wanted, fairShare)
            .coerceIn(MINIMUM, MAXIMUM)
    }
}

class FluxHttpException(
    val status: Int,
    val retryAfter: String?
) : IOException("HTTP $status")

class FluxStorageException(
    cause: IOException
) : IOException(
    cause.message ?: "Storage write failed",
    cause
)

class FluxTransportStats : EventListener() {

    val connections = AtomicInteger(0)
    val acquisitions = AtomicInteger(0)

    private val seen =
        Collections.synchronizedSet(
            Collections.newSetFromMap(
                IdentityHashMap<Connection, Boolean>()
            )
        )

    @Volatile
    var protocol = "--"

    @Volatile
    var firstHeadersMs = -1L

    private val started = System.nanoTime()

    override fun connectStart(
        call: Call,
        inetSocketAddress: InetSocketAddress,
        proxy: Proxy
    ) {
        connections.incrementAndGet()
    }

    override fun connectionAcquired(
        call: Call,
        connection: Connection
    ) {

        acquisitions.incrementAndGet()

        seen.add(connection)

        protocol = connection.protocol().toString()
    }

    override fun responseHeadersStart(call: Call) {

        if (firstHeadersMs < 0) {

            synchronized(this) {

                if (firstHeadersMs < 0) {
                    firstHeadersMs =
                        (System.nanoTime() - started) /
                        1_000_000L
                }
            }
        }
    }

    fun report(): String {

        val reused =
            (acquisitions.get() - seen.size)
                .coerceAtLeast(0)

        return "Protocol: $protocol" +
            "\nConnections observed: ${seen.size}" +
            "\nConnection attempts: ${connections.get()}" +
            "\nReused acquisitions: $reused" +
            "\nFirst headers: $firstHeadersMs ms"
    }
}

class FluxLease(
    val id: Long,
    val owner: Int,
    var cursor: Long,
    var end: Long,
    var attempts: Int = 0
) {
    var rate = 0.0
    var lastTime = System.nanoTime()
    var sampledBytes = 0L

    // End of the bytes that were actually written.
    var written = cursor

    // Useful bytes since the last failure.
    var recovered = 0L

    val remaining: Long
        get() = end - cursor
}

class FluxScheduler(
    start: Long,
    private val endExclusive: Long,
    initialWorkers: Int,
    private val maximum: Int,
    private val adaptive: Boolean,
    private val nanoTime: () -> Long = {
        System.nanoTime()
    },
    ranges: List<Segment>? = null,
    private val fastStart: Boolean = false
) {

    private companion object {

        const val SECOND = 1_000_000_000L

        // A failing range is healthy again after this much progress.
        const val RECOVERED_BYTES = 256L * 1024
    }

    private val large =
        endExclusive - start >= FluxRangePolicy.LARGE_FILE

    private val gate = Object()

    private val active =
        mutableMapOf<Int, FluxLease>()

    private val pending =
        ArrayDeque<FluxLease>()

        // FLUX C.05: committed bytes in current measurement window
    private var windowBytes = 0L
    private var nextId = 0L
    private var cursor = start

    private var stopped = false

    private var target = initialWorkers
    private var peak = initialWorkers

    private var lastTune = nanoTime()

    private var previousRate = 0.0
    private var smoothed = 0.0

    private var baseline = 0.0

    private var trialWorkers = 0

    private var cooldownUntil = 0L

    private var stableWindows = 0

    private var rollbackCount = 0

    private var retryUntil = 0L

    private var fixedPlan = false

    // Doubling phase of an automatic transfer.
    private var growing = fastStart

    private var failedTrials = 0

    private var workerRate = 0.0

    private var sessionBytes = 0L

    private var lastCommit = nanoTime()

    private var chunk = when {

        endExclusive - start >= 512L * 1024 * 1024 ->
            8L * 1024 * 1024

        endExclusive - start >= 64L * 1024 * 1024 ->
            4L * 1024 * 1024

        else -> 3L * 1024 * 1024
    }

    val splits = AtomicInteger(0)

    init {

        require(start >= 0)
        require(endExclusive > start)
        require(initialWorkers in 1..maximum)
        require(maximum <= 16)

        if (ranges != null) {

            require(
                FluxSnapshot(endExclusive, "ranges", ranges)
                    .isValid()
            )

            // Holes left by an earlier session go first. An
            // untouched end of file is assigned normally.
            val tail = ranges.lastOrNull()?.takeIf {
                it.endExclusive == endExclusive &&
                    it.length > maximum * 4L * 1024 * 1024
            }

            for (range in ranges) {

                if (range === tail) continue

                pending.addLast(
                    FluxLease(
                        ++nextId,
                        -1,
                        range.start,
                        range.endExclusive
                    )
                )
            }

            cursor = tail?.start ?: endExclusive

        } else if (
            endExclusive - start <=
            maximum * 4L * 1024 * 1024
        ) {

            fixedPlan =
                endExclusive - start < 8L * 1024 * 1024

            FluxSplitter.split(
                start,
                endExclusive,
                maximum
            ).forEach { range ->

                pending.addLast(
                    FluxLease(
                        ++nextId,
                        -1,
                        range.start,
                        range.endExclusive
                    )
                )
            }

            cursor = endExclusive
        }
    }

    fun workerTarget(): Int =
        synchronized(gate) { target }

    fun peakTarget(): Int =
        synchronized(gate) { peak }

    fun rollbacks(): Int =
        synchronized(gate) { rollbackCount }

    fun currentChunk(): Long =
        synchronized(gate) { chunk }

    /** True once this session has received useful data. */
    fun hasProgress(): Boolean =
        synchronized(gate) { sessionBytes > 0L }

    /** Time since any worker last stored data. */
    fun idleMillis(): Long =
        synchronized(gate) {
            (nanoTime() - lastCommit) / 1_000_000L
        }

    /** Ranges created so far, including restored ones and splits. */
    fun issued(): Long =
        synchronized(gate) { nextId }

    /** Bytes that no worker currently owns. */
    fun unassigned(): Long =
        synchronized(gate) {
            endExclusive - cursor +
                pending.sumOf { it.remaining }
        }

    /** Every range that has not been completely written yet. */
    fun missing(): List<Segment> {

        val parts = synchronized(gate) {

            active.values.map { it.written to it.end } +
                pending.map { it.cursor to it.end } +
                listOf(cursor to endExclusive)
        }

        val merged = mutableListOf<Segment>()

        for ((from, to) in parts.sortedBy { it.first }) {

            if (from >= to) continue

            val last = merged.lastOrNull()

            if (last != null && last.endExclusive == from) {
                merged[merged.lastIndex] =
                    Segment(last.start, to)
            } else {
                merged.add(Segment(from, to))
            }
        }

        return merged
    }

    fun individualFailure() {

        synchronized(gate) {

            val now = nanoTime()

            if (
                adaptive &&
                target > 2 &&
                now >= cooldownUntil
            ) {

                target--

                trialWorkers = 0
                growing = false

                cooldownUntil =
                    now + 6_000_000_000L
            }

            gate.notifyAll()
        }
    }

    fun stop() {
        synchronized(gate) {
            stopped = true
            gate.notifyAll()
        }
    }

    fun wake() {
        synchronized(gate) {
            gate.notifyAll()
        }
    }

    fun backoff(durationMs: Long) {

        synchronized(gate) {

            retryUntil = maxOf(
                retryUntil,
                nanoTime() +
                    durationMs * 1_000_000L
            )

            if (adaptive && target > 2) {
                target = maxOf(2, target / 2)
            }

                        // FLUX C.04: invalidate obsolete trial
            trialWorkers = 0
            growing = false
            stableWindows = 0
            baseline = 0.0

            // FLUX C.05: invalidate obsolete measurements
            windowBytes = 0L
            previousRate = 0.0
            smoothed = 0.0

            // Exclude mandatory retry delay from adaptive sampling
            lastTune = retryUntil
            
            gate.notifyAll()
        }
    }

    fun awaitPermission() {

        synchronized(gate) {

            while (!stopped) {

                val left =
                    retryUntil - nanoTime()

                if (left <= 0) return

                gate.wait(
                    (left / 1_000_000L)
                        .coerceAtLeast(1L)
                )
            }

            throw CancellationException(
                "Scheduler stopped"
            )
        }
    }

    fun acquire(worker: Int): FluxLease? {

        synchronized(gate) {

            while (!stopped) {

                if (
                    pending.isEmpty() &&
                    cursor >= endExclusive &&
                    active.isEmpty()
                ) {
                    return null
                }

                val wait = retryUntil - nanoTime()

                if (wait > 0L) {

                    gate.wait(
                        (wait / 1_000_000L)
                            .coerceAtLeast(1L)
                    )

                    continue
                }

                if (worker >= target) {

                    gate.wait()
                    continue
                }

                val queued = pending.pollFirst()

                if (queued != null) {

                    val lease = FluxLease(
                        queued.id,
                        worker,
                        queued.cursor,
                        queued.end,
                        queued.attempts
                    )

                    lease.lastTime = nanoTime()
                    active[worker] = lease
                    return lease
                }

                if (cursor < endExclusive) {

                    if (large) {
                        chunk = FluxRangePolicy.size(
                            endExclusive - cursor,
                            target,
                            workerRate
                        )
                    }

                    val length = minOf(
                        chunk,
                        endExclusive - cursor
                    )

                    val lease = FluxLease(
                        ++nextId,
                        worker,
                        cursor,
                        cursor + length
                    )

                    cursor += length

                    lease.lastTime = nanoTime()
                    active[worker] = lease

                    return lease
                }

                if (!fixedPlan) {

                    val candidate = active.values
                        .filter {
                            val estimatedRemaining =
                                active.values.sumOf { a ->
                                    a.remaining
                                }

                            val tail =
                                estimatedRemaining <=
                                endExclusive * 0.15

                            val threshold = if (tail) {
                                768L * 1024
                            } else {
                                2L * 1024 * 1024
                            }

                            it.remaining >= threshold &&
                                it.attempts == 0
                        }
                        .maxByOrNull {

                            if (it.rate > 0.0) {
                                it.remaining /
                                    it.rate.coerceAtLeast(1.0)
                            } else {
                                it.remaining / 1_000_000.0
                            }
                        }

                    if (candidate != null) {

                        val oldEnd = candidate.end

                        val midpoint =
                            candidate.cursor +
                            candidate.remaining / 2

                        candidate.end = midpoint

                        val lease = FluxLease(
                            ++nextId,
                            worker,
                            midpoint,
                            oldEnd
                        )

                        lease.lastTime = nanoTime()
                        active[worker] = lease

                        splits.incrementAndGet()

                        return lease
                    }
                }

                gate.wait()
            }

            return null
        }
    }

    fun bounds(lease: FluxLease): Pair<Long, Long> {

        synchronized(gate) {

            if (
                stopped ||
                active[lease.owner] !== lease
            ) {
                throw CancellationException(
                    "Stale range ownership"
                )
            }

            return lease.cursor to lease.end
        }
    }

    fun reserve(
        lease: FluxLease,
        requested: Int
    ): Pair<Long, Int> {

        synchronized(gate) {

            if (
                stopped ||
                active[lease.owner] !== lease
            ) {
                throw CancellationException(
                    "Stale range ownership"
                )
            }

            val amount = minOf(
                requested.toLong(),
                lease.remaining
            ).toInt()

            val position = lease.cursor

            lease.cursor += amount

            return position to amount
        }
    }

    fun committed(
        lease: FluxLease,
        amount: Int,
        totalBytes: Long
    ) {

        synchronized(gate) {

            // The write already finished, so record it even if
            // the scheduler has been stopped in the meantime.
            lease.written += amount

            if (stopped) return

            lease.sampledBytes += amount

            sessionBytes += amount

            lease.recovered += amount

            if (lease.recovered >= RECOVERED_BYTES) {
                lease.attempts = 0
            }

            val now = nanoTime()

            // An outage says nothing about worker efficiency.
            if (
                fastStart &&
                now - lastCommit >= 5L * SECOND
            ) {

                if (trialWorkers > 0) {
                    target = trialWorkers
                    trialWorkers = 0
                }

                windowBytes = 0L
                previousRate = 0.0
                smoothed = 0.0
                stableWindows = 0
                lastTune = maxOf(now, retryUntil)
                lease.lastTime = now
                lease.sampledBytes = 0L
            }

            lastCommit = now

            val interval = now - lease.lastTime

            if (interval >= 400_000_000L) {

                val measured =
                    lease.sampledBytes *
                    1_000_000_000.0 / interval

                lease.rate = if (lease.rate == 0.0) {
                    measured
                } else {
                    lease.rate * 0.65 +
                    measured * 0.35
                }

                workerRate = if (workerRate == 0.0) {
                    measured
                } else {
                    workerRate * 0.9 + measured * 0.1
                }

                lease.lastTime = now
                lease.sampledBytes = 0L
            }

                        if (!adaptive) return

            // FLUX C.05: ignore in-flight adaptive samples
            // during mandatory server backoff.
            if (now < retryUntil) return

            // FLUX C.09 / C.10:
            // Count successfully committed increments only.
            // Initial probe bytes and out-of-order global
            // progress snapshots cannot inflate this rate.
            windowBytes += amount.toLong()

            val elapsed = now - lastTune

            if (elapsed < 3_000_000_000L) return

            val rate =
                windowBytes *
                1_000_000_000.0 / elapsed

            windowBytes = 0L

            lastTune = now

            if (rate <= 0.0) return

            smoothed = if (smoothed <= 0.0) {
                rate
            } else {
                smoothed * 0.65 + rate * 0.35
            }

            val fraction =
                totalBytes.toDouble() / endExclusive

            // Huge files still have hours of work left at 80%.
            if (!large && fraction >= 0.80) {

                chunk = 2L * 1024 * 1024

                trialWorkers = 0

                previousRate = smoothed

                gate.notifyAll()

                return
            }

            if (large) {

                // Sized for each request in acquire().

            } else if (fraction >= 0.65) {

                chunk = 3L * 1024 * 1024

            } else if (
                endExclusive >= 128L * 1024 * 1024
            ) {

                chunk = when {

                    smoothed >= 12_000_000.0 ->
                        8L * 1024 * 1024

                    smoothed >= 6_000_000.0 ->
                        6L * 1024 * 1024

                    else ->
                        4L * 1024 * 1024
                }

            } else {

                chunk = 3L * 1024 * 1024
            }

            if (trialWorkers > 0) {

                if (rate < baseline * 1.06) {

                    target = trialWorkers

                    rollbackCount++

                    growing = false

                    // Retest less often while nothing changes.
                    cooldownUntil = now + if (fastStart) {
                        12L * SECOND shl
                            failedTrials.coerceAtMost(4)
                    } else {
                        12L * SECOND
                    }

                    failedTrials++

                } else {

                    failedTrials = 0

                    if (fastStart) smoothed = rate

                    cooldownUntil = now + if (growing) {
                        3L * SECOND
                    } else {
                        6L * SECOND
                    }
                }

                trialWorkers = 0
                stableWindows = 0

            } else if (
                previousRate > 0.0 &&
                now >= cooldownUntil
            ) {

                val ratio = rate / previousRate

                if (ratio in 0.85..1.15) {
                    stableWindows++
                } else {
                    stableWindows = 0
                }

                // A trial is judged within seconds, so it can still
                // pay off when a little more work than that is left.
                val worthTesting = if (large) {
                    endExclusive - totalBytes > smoothed * 15.0
                } else {
                    fraction < 0.60
                }

                if (
                    stableWindows >= (if (growing) 1 else 2) &&
                    target < maximum &&
                    cursor < endExclusive &&
                    worthTesting
                ) {

                    baseline = smoothed

                    trialWorkers = target

                    target = if (growing) {
                        minOf(target * 2, maximum)
                    } else {
                        target + 1
                    }

                    peak = maxOf(peak, target)

                    stableWindows = 0

                } else if (
                    ratio < 0.60 &&
                    target > 2
                ) {

                    target--

                    growing = false

                    cooldownUntil =
                        now + 8_000_000_000L

                    stableWindows = 0
                }
            }

            previousRate = smoothed

            gate.notifyAll()
        }
    }

    fun complete(lease: FluxLease) {

        synchronized(gate) {

            if (stopped) {
                throw CancellationException(
                    "Scheduler stopped"
                )
            }

            check(active[lease.owner] === lease)

            check(lease.cursor == lease.end) {
                "Range coverage incomplete"
            }

            active.remove(lease.owner)

            gate.notifyAll()
        }
    }
}

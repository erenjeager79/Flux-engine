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

    // F3.1 (P08): strictly bounded. All 36 buffers are allocated
    // up front; acquire() never allocates on exhaustion (the old
    // poll-or-allocate fallback could grow memory without bound
    // under contention). Engine holders are at most 32 workers
    // plus the sequential probe, so exhaustion means a bug:
    // fail closed with IOException instead of allocating.
    private const val CAPACITY = 36
    private val available =
        ArrayBlockingQueue<ByteArray>(CAPACITY)

    // Identity set (arrays use reference equality) guarding
    // against double-release duplicating a slot.
    private val checkedOut = mutableSetOf<ByteArray>()

    init {
        repeat(CAPACITY) {
            available.add(ByteArray(SIZE))
        }
    }

    fun acquire(): ByteArray {

        synchronized(checkedOut) {

            val buffer = available.poll()
                ?: throw IOException(
                    "Buffer pool exhausted"
                )

            checkedOut.add(buffer)

            return buffer
        }
    }

    fun release(buffer: ByteArray) {

        synchronized(checkedOut) {

            if (
                checkedOut.remove(buffer) &&
                buffer.size == SIZE
            ) {
                available.offer(buffer)
            }
        }
    }
}

object FluxRetry {

    fun delay(
        value: String?,
        attempt: Int,
        // F1.4: wall clock BY DESIGN here only — an HTTP-date
        // Retry-After is an absolute epoch instant, so the delay
        // is derived against wall time. No durations are measured
        // with this clock anywhere else.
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

class FluxHttpException(
    val status: Int,
    val retryAfter: String?,
    detail: String? = null
) : IOException(detail ?: "HTTP $status")

class FluxStorageException(
    cause: IOException
) : IOException(
    cause.message ?: "Storage write failed",
    cause
)

class FluxTransportStats : EventListener() {

    val connections = AtomicInteger(0)
    val acquisitions = AtomicInteger(0)

    // Only counted. An address could reveal the server.
    private val offered = java.util.concurrent.ConcurrentHashMap
        .newKeySet<java.net.InetAddress>()
    private val used = java.util.concurrent.ConcurrentHashMap
        .newKeySet<java.net.InetAddress>()

    /** How often something took place, and its time together. */
    class Times {

        private val begun =
            java.util.concurrent.ConcurrentHashMap<Call, Long>()

        val count = AtomicInteger(0)
        private val nanos = AtomicLong(0L)

        val millis: Long
            get() = nanos.get() / 1_000_000L

        fun begin(call: Call) {
            begun[call] = System.nanoTime()
        }

        fun end(call: Call) {
            val since = begun.remove(call) ?: return
            nanos.addAndGet(System.nanoTime() - since)
            count.incrementAndGet()
        }

        fun forget(call: Call) {
            begun.remove(call)
        }
    }

    val lookups = Times()

    /** New connections, until they are ready and encrypted. */
    val opened = Times()

    /** From the request to the first byte of the answer. */
    val answers = Times()

    override fun dnsStart(call: Call, domainName: String) =
        lookups.begin(call)

    override fun dnsEnd(
        call: Call,
        domainName: String,
        inetAddressList: List<java.net.InetAddress>
    ) {
        lookups.end(call)
        offered.addAll(inetAddressList)
    }

    override fun connectEnd(
        call: Call,
        inetSocketAddress: InetSocketAddress,
        proxy: Proxy,
        protocol: okhttp3.Protocol?
    ) = opened.end(call)

    override fun requestHeadersEnd(call: Call, request: okhttp3.Request) =
        answers.begin(call)

    override fun callEnd(call: Call) = forget(call)

    override fun callFailed(call: Call, ioe: IOException) = forget(call)

    private fun forget(call: Call) {
        lookups.forget(call)
        opened.forget(call)
        answers.forget(call)
    }

    fun addresses(): String = "${used.size} used of ${offered.size}"

    private val seen =
        Collections.synchronizedSet(
            Collections.newSetFromMap(
                IdentityHashMap<Connection, Boolean>()
            )
        )

    /** An address did not accept a connection: server name, address. */
    @Volatile
    var onUnreachable: ((String, java.net.InetAddress) -> Unit)? = null

    override fun connectFailed(
        call: Call,
        inetSocketAddress: InetSocketAddress,
        proxy: Proxy,
        protocol: okhttp3.Protocol?,
        ioe: IOException
    ) {
        opened.forget(call)

        // Flux ended this attempt itself.
        if (call.isCanceled()) return

        inetSocketAddress.address?.let {
            onUnreachable?.invoke(inetSocketAddress.hostString, it)
        }
    }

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
        opened.begin(call)
        inetSocketAddress.address?.let { used.add(it) }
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

        answers.end(call)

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

    private val first = cursor

    // End of the bytes that were actually written.
    var written = cursor

    val done: Long
        get() = written - first

    // Useful bytes since the last failure.
    var recovered = 0L

    // F3.4 Range V2: assignment instant (scheduler clock) and
    // whether body progress has started; together they measure
    // assignment turnaround (P05 SS04).
    var assignedNs = 0L
    var bodyStarted = false

    // Set while data arrives over a connection of its own.
    @Volatile
    var call: Call? = null

    // The connection was ended on purpose, not by a failure.
    @Volatile
    var replacing = false

    // The current request has delivered data.
    var flowing = false

    // A request was sent and not refused.
    var asked = true
    // Useful bytes of the current request, before a failure.
    var delivered = 0L

    // How often in a row a request without any data was ended.
    var silences = 0

    // The current request, also while it still waits for an answer.
    @Volatile
    var running: Call? = null

    // Last data, or the time of the assignment.
    var lastData = 0L

    // Set for a second request of the last part of another range.
    var copyOf: FluxLease? = null

    // The second request that runs for this range.
    var helper: FluxLease? = null

    // The rest was received by [helper]. Nothing is left to do.
    @Volatile
    var taken = false

    // Another request has the rest. The current one can be closed.
    @Volatile
    var ended = false

    // The data is in memory already.
    var inMemory = false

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
    private val adaptiveV2: Boolean = false,
    private val rangeV2: Boolean = false,
    // F3.5 tail planner mode: 0 = legacy midpoint split,
    // 1 = observe-only (plan evaluated + logged, legacy
    // boundary executed), 2 = active single-helper split.
    private val tailPlanMode: Int = 0,
    // F3.6 (P08 SS07): storage-pressure gate. When on,
    // sustained positional-write latency throttles NEW
    // assignments (active leases are never revoked).
    private val storageGate: Boolean = false,
    ranges: List<Segment>? = null,
    private val fastStart: Boolean = false,
    // Most workers that Auto uses. The user may choose up to maximum.
    automatic: Int = maximum,
    // Workers of a second network, numbered from maximum on. They share
    // the ranges, but Auto neither counts nor measures them.
    private val extra: Int = 0
) {
    private companion object {

        const val SECOND = 1_000_000_000L

        // Longer without data is an interruption, not a slow period.
        const val LONGEST_WINDOW = 10L * SECOND

        // Second requests for slow ends: at most 32 MiB more data.
        const val MOST_COPIED = 32L * 1024 * 1024
        const val COPIES_AT_ONCE = 6
        const val LARGEST_COPY = 4L * 1024 * 1024

        // At the end a connection without data for this long counts as
        // stuck.
        const val STUCK = 1L * SECOND

        // The smallest part at the end that is divided, and how small
        // it may be if its connection still needs a second for it.
        const val SMALL_END = 768L * 1024
        const val SMALLEST_END = 256L * 1024

        const val GENTLE_NS = 3L * SECOND
        const val SILENCE = 10L * SECOND

        // Then the usual timeout and the usual rules apply.
        const val MOST_SILENCES = 3

        // A failing range is healthy again after this much progress.
        const val RECOVERED_BYTES = 256L * 1024
    }

    private val large =
        endExclusive - start >= FluxRangePolicy.LARGE_FILE

    private val gate = Object()

    // F4.11 durable pause/resume: range start retained for
    // coverage snapshots (constructor param otherwise).
    private val rangeStart: Long = start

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

    // Chooses the number of connections in the app's Auto mode. The
    // older trial rules below remain for callers without fastStart.
    private val search =
        if (adaptive && fastStart && !adaptiveV2) {
            FluxWorkerSearch(initialWorkers, maximum, automatic)
        } else {
            null
        }

    // Optional: decides about the workers until it has ended.
    private var comparison: FluxWorkerComparison? = null

    private var lastTune = nanoTime()

    private var previousRate = 0.0
    private var smoothed = 0.0

    private var baseline = 0.0

    private var trialWorkers = 0

    // F3.3 Adaptive V2 (P04): trial start instant, recent
    // window rates for robust noise estimation, and the
    // multiphase controller phase. Inert unless adaptiveV2.
    private var trialStartNs = 0L

    private val windowRates = mutableListOf<Double>()

    private var phase = FluxPhase.BOOT

    // F3.4 Range V2 (P05): EMA of uncovered assignment
    // turnaround seconds (negative = no sample yet) and the
    // recorded grant sizes for request-count/tail metrics.
    private var turnaroundEmaSeconds = -1.0

    private val grantSizes = mutableListOf<Long>()

    // F3.5 predictive tail counters (P06 SS14). Inert in
    // legacy mode 0; predictiveSplits caps active splits at
    // one outstanding helper for this transfer (SS11).
    private var tailProposals = 0

    private var tailAccepted = 0

    private var tailRejected = 0

    private var predictiveSplits = 0

    private var tailPredictedSavingsSeconds = 0.0

    // F3.6 storage-pressure latch + recent write-latency ring
    // (P08 SS07). Ring keeps the last 32 positional-write
    // latencies; pressure is sustained-median based.
    private val storageLatenciesNs = ArrayDeque<Long>()

    private var storagePressureLatched = false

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
        require(maximum <= FluxWorkerSearch.MOST)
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

    val maximumWorkers: Int
        get() = maximum

    fun workerTarget(): Int =
        synchronized(gate) { target }

    /** F3.3 V2 controller phase (P04 SS02); BOOT unless
     *  adaptive transitions have occurred. */
    fun controllerPhase(): FluxPhase =
        synchronized(gate) { phase }

    /** F3.4 Range V2 metrics (P05 SS13): dynamic grants issued. */
    fun rangeGrantCount(): Int =
        synchronized(gate) { grantSizes.size }

    fun rangeGrantedBytes(): Long =
        synchronized(gate) { grantSizes.sum() }

    fun medianGrantBytes(): Long =
        synchronized(gate) {

            if (grantSizes.isEmpty()) {
                0L
            } else {
                val sorted = grantSizes.sorted()
                val mid = sorted.size / 2
                if (sorted.size % 2 == 1) {
                    sorted[mid]
                } else {
                    (sorted[mid - 1] + sorted[mid]) / 2L
                }
            }
        }

    /** F3.5 predictive-tail decision counters (P06 SS14). */
    fun tailProposals(): Int =
        synchronized(gate) { tailProposals }

    fun tailAccepted(): Int =
        synchronized(gate) { tailAccepted }

    fun tailRejected(): Int =
        synchronized(gate) { tailRejected }

    fun tailPredictedSavingsSeconds(): Double =
        synchronized(gate) { tailPredictedSavingsSeconds }

    fun p95GrantBytes(): Long =
        synchronized(gate) {

            if (grantSizes.isEmpty()) {
                0L
            } else {
                val sorted = grantSizes.sorted()
                val rank = kotlin.math.ceil(
                    0.95 * sorted.size
                ).toInt().coerceIn(1, sorted.size)
                sorted[rank - 1]
            }
        }

    /**
     * F3.6 (P08 SS07): record one positional-write latency
     * sample. Sustained median latency above 50 ms (at least
     * 8 samples in the 32-sample ring) latches storage
     * pressure: phase enters PRESSURE and new assignments
     * throttle in acquire(); clearing returns to RECOVER and
     * wakes waiters. No-op when the gate is off. Caller must
     * not hold the gate.
     */
    fun storageWriteSample(latencyNs: Long, bytes: Int) {

        if (!storageGate) return
        if (latencyNs < 0L || bytes <= 0) return

        synchronized(gate) {

            storageLatenciesNs.addLast(latencyNs)

            while (storageLatenciesNs.size > 32) {
                storageLatenciesNs.removeFirst()
            }

            val wasPressured = storagePressureLatched

            storagePressureLatched =
                computeStoragePressureLocked()

            if (storagePressureLatched) {

                if (phase != FluxPhase.FINISH) {
                    phase = FluxPhase.PRESSURE
                }

            } else if (
                wasPressured &&
                phase == FluxPhase.PRESSURE
            ) {

                phase = FluxPhase.RECOVER
                gate.notifyAll()
            }
        }
    }

    private fun computeStoragePressureLocked(): Boolean {

        if (storageLatenciesNs.size < 8) {
            return false
        }

        return medianOf(storageLatenciesNs) >
            50_000_000L
    }

    private fun medianOf(values: Collection<Long>): Long {

        if (values.isEmpty()) return 0L

        val sorted = values.sorted()
        val mid = sorted.size / 2

        return if (sorted.size % 2 == 1) {
            sorted[mid]
        } else {
            (sorted[mid - 1] + sorted[mid]) / 2L
        }
    }

    /** F3.6 observable storage signals (P08 SS07). */
    fun storagePressureActive(): Boolean =
        synchronized(gate) { storagePressureLatched }

    fun storageSampleCount(): Int =
        synchronized(gate) { storageLatenciesNs.size }

    fun storageMedianLatencyNs(): Long =
        synchronized(gate) { medianOf(storageLatenciesNs) }

    fun storageP95LatencyNs(): Long =
        synchronized(gate) {

            if (storageLatenciesNs.isEmpty()) {
                0L
            } else {
                val sorted = storageLatenciesNs.sorted()
                val rank = kotlin.math.ceil(
                    0.95 * sorted.size
                ).toInt().coerceIn(1, sorted.size)
                sorted[rank - 1]
            }
        }

    fun peakTarget(): Int =
        synchronized(gate) { peak }

    /** F3.8 diagnostics: leases currently owned by workers. */
    fun activeWorkerCount(): Int =
        synchronized(gate) { active.size }

    /** F3.8 diagnostics: active leases with measured rate. */
    fun productiveWorkerCount(): Int =
        synchronized(gate) {
            active.values.count { it.rate > 0.0 }
        }

    /** F3.8 diagnostics: ms until server backoff expires. */
    fun backoffRemainingMs(): Long =
        synchronized(gate) {
            (retryUntil - nanoTime())
                .coerceAtLeast(0L) / 1_000_000L
        }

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

    /** Time since any network has delivered data. */
    fun quietMillis(): Long =
        synchronized(gate) {
            (nanoTime() - maxOf(lastCommit, lastExtra ?: lastCommit)) /
                1_000_000L
        }

    /**
     * A pause or outage says nothing about speed. Restart the
     * measurement and the idle clock when data may flow again.
     */
    fun resumed() {

        synchronized(gate) {
            restartMeasurement(nanoTime())
            search?.resumed(nanoTime())
            endSurplus()
            follow()
            lastCommit = nanoTime()
            openGently()
            gate.notifyAll()
        }
    }

    // After an interruption only two requests start at first. The
    // others follow with the first data, or after a few seconds.
    private var gentleUntil = Long.MIN_VALUE

    private fun openGently() {

        gentleUntil = nanoTime() + GENTLE_NS

        for (lease in active.values) {
            lease.asked = false
            lease.flowing = false
        }
    }

    /** Ranges of workers that are no longer wanted go back at once. */
    private fun endSurplus() {
        val wanted = search?.target ?: return
        repeat(ordinary().count { it.remaining > 0L } - wanted) { endOne() }
    }

    /** True if [lease] still has to wait. Caller must hold the gate. */
    private fun mustWait(lease: FluxLease): Boolean =
        gentleUntil != Long.MIN_VALUE && nanoTime() < gentleUntil &&
            !isExtra(lease) &&
            ordinary().count { it !== lease && it.asked } >= 2

    // Auto does not change the number during a repair, see FluxRescue.
    private var frozen = false

    /** [on]: the speed collapsed, and the connections are repaired. */
    fun repairing(on: Boolean) {

        synchronized(gate) {

            if (on == frozen) return

            frozen = on

            val now = nanoTime()

            if (on) {
                search?.collapsed(now)?.let { count ->
                    repeat(count) { endOne() }
                }
            } else {
                search?.restart(now)
            }

            follow()
        }
    }

    // Auto waits while the second network is compared.
    private var comparing = false

    /** [on]: another comparison runs, and Auto must not disturb it. */
    fun comparing(on: Boolean) {
        synchronized(gate) {
            if (on == comparing) return
            comparing = on
            search?.restart(nanoTime())
        }
    }

    /** For [FluxRescue]: the connections of the normal network. */
    fun connections(): List<FluxRescue.Sample> = synchronized(gate) {
        ordinary().map {
            FluxRescue.Sample(
                it.owner, workerBytes[it.owner], it.call != null
            )
        }
    }

    /** Data of each connection number, for the speed log. */
    fun delivered(): List<Long> = synchronized(gate) {
        workerBytes.toList()
    }

    /** What is still missing. */
    fun left(): Long = synchronized(gate) {
        unassigned() + active.values.sumOf { it.remaining }
    }

    /**
     * Requests that have received nothing for ten seconds, although
     * others do. They are ended here, so that their ranges continue
     * over new connections.
     */
    fun endSilent(): Int {

        val calls = synchronized(gate) {

            val now = nanoTime()

            if (stopped || retryUntil > now) return 0

            active.values.filter { lease ->

                lease.asked && !lease.inMemory && !lease.replacing &&
                    lease.silences < MOST_SILENCES &&
                    now - lease.lastData >= SILENCE &&
                    active.values.any {
                        it !== lease && it.flowing &&
                            isExtra(it) == isExtra(lease) &&
                            now - it.lastData < 2L * SECOND
                    }

            }.mapNotNull { lease ->
                lease.running?.also {
                    lease.replacing = true
                    lease.silences++
                }
            }
        }

        calls.forEach { it.cancel() }

        return calls.size
    }

    /** Connections without data for 5 s while others receive some. */
    fun silent(): Int = synchronized(gate) {

        val now = nanoTime()
        val quiet = active.values.count {
            it.asked && now - it.lastData > 5L * SECOND
        }

        if (quiet < active.size) quiet else 0
    }

    /** Ends the connection that serves [call]. */
    fun replaceConnection(call: Call): Boolean {

        val found = synchronized(gate) {
            active.values.firstOrNull { it.call === call }
                ?.also { it.replacing = true } != null
        }

        if (found) call.cancel()

        return found
    }

    /** The request that serves [worker] at the moment. */
    fun callOf(worker: Int): Call? =
        synchronized(gate) { active[worker]?.call }

    private fun isExtra(lease: FluxLease) = lease.owner >= maximum

    /** Busy workers of the normal network. */
    private fun ordinary(): List<FluxLease> =
        if (extra == 0) {
            active.values.toList()
        } else {
            active.values.filter { !isExtra(it) }
        }

    /** About 20 s of data for one connection of the second network. */
    private fun extraRange(): Long {

        val rate = active.values
            .filter { isExtra(it) && it.rate > 0.0 && it.rate.isFinite() }
            .map { it.rate }
            .average()

        if (!rate.isNaN()) lastExtraRate = rate

        return (lastExtraRate * 20.0).toLong()
            .coerceIn(FluxRangePolicy.MINIMUM, 128L * 1024 * 1024)
    }

    private var lastExtraRate = 0.0

    // Last data of the second network. Null before the first.
    private var lastExtra: Long? = null

    /** True while the second network delivers data. */
    fun extraDelivers(): Boolean = synchronized(gate) {
        lastExtra?.let { nanoTime() - it < 5L * SECOND } == true
    }

    /** What the second network has delivered. */
    fun extraBytes(): Long = synchronized(gate) {
        (maximum until maximum + extra).sumOf { workerBytes[it] }
    }

    /** Lets any other worker continue the range of [lease]. */
    fun release(lease: FluxLease) {
        synchronized(gate) {
            giveBack(lease)
            gate.notifyAll()
        }
    }

    /**
     * Waits up to [millis], or until something changes. False once
     * nothing is left to do.
     */
    fun rest(millis: Long): Boolean {

        val deadline = System.nanoTime() + millis * 1_000_000L

        synchronized(gate) {

            while (true) {

                if (
                    stopped || pending.isEmpty() &&
                    cursor >= endExclusive && active.isEmpty()
                ) return false

                val left = (deadline - System.nanoTime()) / 1_000_000L

                if (left <= 0L) return true

                gate.wait(left)
            }
        }
    }

    private fun restartMeasurement(now: Long) {

        if (trialWorkers > 0) {
            target = trialWorkers
            trialWorkers = 0
        }

        windowBytes = 0L
        previousRate = 0.0
        smoothed = 0.0
        stableWindows = 0
        lastTune = maxOf(now, retryUntil)

        search?.restart(lastTune)

        for (lease in active.values) {
            lease.lastTime = now
            lease.sampledBytes = 0L
        }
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

    /** Copies the choice of [search]. Caller must hold the gate. */
    private fun follow() {

        val chosen = search ?: return

        target = if (chosen.chosen != null) {
            chosen.target
        } else {
            comparison?.target ?: chosen.target
        }
        peak = maxOf(peak, chosen.peak)
        rollbackCount = chosen.rollbacks

        gate.notifyAll()
    }

    /** Compares two numbers of workers once during the download. */
    fun compare(workers: FluxWorkerComparison) {
        synchronized(gate) {
            if (search != null && maximum >= workers.high) {
                comparison = workers
            }
        }
    }

    /**
     * Uses [workers] from now on, or lets Auto decide again if it is
     * null. A limit of the server still applies. False if this
     * transfer cannot change the number.
     */
    fun choose(workers: Int?): Boolean {

        synchronized(gate) {

            val search = search ?: return false

            if (workers == search.chosen) return true

            comparison?.abort("the number was changed by hand")

            // Speeds of the old number do not describe the new one.
            restartMeasurement(nanoTime())
            search.choose(workers, nanoTime())
            follow()

            // The extra connections stop here, not after their range.
            repeat(ordinary().size - target) { endOne() }

            return true
        }
    }

    fun comparisonResult(): String? =
        synchronized(gate) { comparison?.result }

    /** Moments at which the server refused connections in Auto. */
    fun refusals(): Int = synchronized(gate) { search?.refusals ?: 0 }

    /** Counts that Auto has measured, with their average speeds. */
    fun measuredWorkers(): List<FluxWorkerSearch.Measured> =
        synchronized(gate) { search?.measured().orEmpty() }

    /**
     * The phone changed to another network. Auto begins there with
     * [start] connections.
     */
    fun networkChanged(start: Int = 4) {

        synchronized(gate) {
            restartMeasurement(nanoTime())
            search?.networkChanged(nanoTime(), minOf(start, maximum))
            workerRate = 0.0
            endSurplus()
            openGently()
            comparison?.abort("the network changed")
            lastCommit = nanoTime()
            follow()
        }
    }

    /** A new request for [lease] starts. */
    fun requested(lease: FluxLease) {
        synchronized(gate) {
            lease.flowing = false
            lease.asked = true
            lease.delivered = 0L
            // The wait for an answer starts now.
            lease.lastData = nanoTime()
        }
    }

    /** True while other workers receive data. */
    fun othersReceive(lease: FluxLease): Boolean =
        synchronized(gate) { othersReceiving(lease) > 0 }

    /**
     * The request of [lease] was refused before any range delivered
     * data. Waits shortly until another one does. False if all the
     * others are refused too.
     */
    fun awaitProgress(lease: FluxLease): Boolean {

        val deadline = System.nanoTime() + 5L * SECOND

        synchronized(gate) {

            lease.asked = false
            gate.notifyAll()

            while (
                !stopped && !hasProgress() &&
                active.values.any { it !== lease && it.asked } &&
                System.nanoTime() < deadline
            ) {
                gate.wait(50L)
            }
            return hasProgress()
        }
    }

    /**
     * Other requests that the server accepts. Some may still wait for
     * their answer: ranges often end at the same moment. If the
     * server refuses those too, they are not counted next time.
     */
    private fun othersReceiving(lease: FluxLease): Int {

        val others = active.values.filter {
            it !== lease && it.asked && isExtra(it) == isExtra(lease)
        }

        return if (
            others.any { it.flowing } ||
            nanoTime() - lastCommit < 2L * SECOND
        ) {
            others.size
        } else {
            0
        }
    }
    /**
     * The server refused the request of [lease]. If it still serves
     * others, it allows no more than those: the range goes back, and
     * true is returned. Otherwise the worker waits and tries again.
     *
     * [exact] means the server named the time to wait. Then nobody
     * sends a request before it has passed.
     */
    fun refused(
        lease: FluxLease,
        delayMs: Long,
        exact: Boolean
    ): Boolean {

        synchronized(gate) {

            val chosen = search

            if (chosen == null) {
                backoff(delayMs)
                return false
            }

            val now = nanoTime()

            lease.flowing = false
            lease.asked = false

            val others = othersReceiving(lease)
            if (exact || others == 0) {

                retryUntil = maxOf(
                    retryUntil,
                    now + delayMs * 1_000_000L
                )

                windowBytes = 0L
                lastTune = retryUntil
            }

            comparison?.abort("the server refused a connection")

            val fewer = chosen.refused(now, others)

            if (exact) chosen.restart(retryUntil)

            val returned = fewer && others > 0 && giveBack(lease)

            follow()

            return returned
        }
    }

    /**
     * The connection of [lease] broke. Networks do this now and then,
     * so it only counts as a refusal if new connections deliver
     * nothing again and again while others do.
     */
    fun broke(lease: FluxLease): Boolean {

        synchronized(gate) {

            if (search == null) {
                individualFailure()
                return false
            }

            lease.flowing = false
            lease.asked = false

            return lease.delivered == 0L && lease.attempts >= 3 &&
                refused(lease, 0L, false)
        }
    }

    /** Puts an unfinished range back for any worker. */
    private fun giveBack(lease: FluxLease): Boolean {

        if (stopped || active[lease.owner] !== lease) return false

        active.remove(lease.owner)

        if (lease.written < lease.end) {
            pending.addFirst(
                FluxLease(
                    lease.id,
                    -1,
                    lease.written,
                    lease.end,
                    // A limit is not a fault of this range.
                    minOf(lease.attempts, 1)
                )
            )
        }

        return true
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

            // One refusal does not change the user's choice, but a
            // server that soon refuses again allows fewer. Workers
            // refused together count once.
            val again = retryUntil != 0L &&
                nanoTime() - retryUntil in 0L until 30L * SECOND

            retryUntil = maxOf(
                retryUntil,
                nanoTime() +
                    durationMs * 1_000_000L
            )

            if (adaptive && target > 2) {
                target = maxOf(2, target / 2)
            } else if (!adaptive && again && target > 1) {
                target--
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

            // F3.3 V2: backoff enters PRESSURE; the obsolete
            // trial above is invalidated, never restored.
            if (adaptiveV2) {
                phase = FluxPhase.PRESSURE
            }

            gate.notifyAll()
        }
    }

    fun awaitPermission(lease: FluxLease? = null) {

        synchronized(gate) {

            while (!stopped) {

                if (lease?.taken == true) return

                val left =
                    retryUntil - nanoTime()

                if (left <= 0) {

                    if (lease == null || !mustWait(lease)) {
                        lease?.asked = true
                        return
                    }

                    gate.wait(100L)
                    continue
                }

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

    // Second requests for the last parts, see [slowest].
    private val copies = mutableSetOf<FluxLease>()
    private var copiesLeft = MOST_COPIED

    // Average speed of whole ranges, including their requests. Slow
    // connections finish few of them, so it shows what is normal.
    private var finishedRate = 0.0

    /** Ranges that a second request has finished. */
    var rescuedEnds = 0
        private set

    /**
     * At the end one slow connection can hold up the whole file. When
     * nothing else is left to do, its last part is requested again.
     * Caller must hold the gate.
     */
    private fun slowest(worker: Int): FluxLease? {

        if (copiesLeft <= 0 || copies.size >= COPIES_AT_ONCE) return null

        val now = nanoTime()

        // Without any data the network is the reason.
        if (now - maxOf(lastCommit, lastExtra ?: lastCommit) > 10L * SECOND) {
            return null
        }

        fun seconds(lease: FluxLease): Double = when {
            now - lease.lastData >= STUCK -> 1e9
            lease.rate > 0.0 -> lease.remaining / lease.rate
            else -> 0.0
        }

        val slow = active.values
            .filter {
                it.helper == null && !it.inMemory && it.remaining > 0L
            }
            .maxByOrNull { seconds(it) }
            ?: return null

        val from = maxOf(slow.cursor, slow.end - LARGEST_COPY)

        val normal = maxOf(finishedRate, workerRate, 1.0)
        val again = 0.3 + (slow.end - from) / normal

        if (seconds(slow) < again * 1.3 + 0.3) return null

        copiesLeft -= slow.end - from

        return FluxLease(++nextId, worker, from, slow.end).also {
            it.copyOf = slow
            slow.helper = it
            copies.add(it)
        }
    }

    /** False once the first connection has finished its range. */
    fun isUseful(copy: FluxLease): Boolean = synchronized(gate) {
        val slow = copy.copyOf
        !stopped && slow != null && active[slow.owner] === slow &&
            slow.end > copy.cursor
    }

    /** The second request failed, which does not matter. */
    fun dropCopy(
        copy: FluxLease,
        refused: Boolean = false,
        unused: Boolean = false
    ) {
        synchronized(gate) {
            forgetCopy(copy)
            if (refused) copiesLeft = 0L
            if (unused) copiesLeft += copy.remaining
            gate.notifyAll()
        }
    }

    private fun forgetCopy(copy: FluxLease) {
        copies.remove(copy)
        copy.copyOf?.let { if (it.helper === copy) it.helper = null }
    }

    /**
     * [copy] has all of its bytes in memory. The part that the first
     * connection has not received yet now belongs to the caller. Null
     * if nothing is left. Then no byte of it may be written.
     */
    fun takeOver(copy: FluxLease): FluxLease? {

        val slow = checkNotNull(copy.copyOf)

        synchronized(gate) {

            forgetCopy(copy)

            if (stopped || active[slow.owner] !== slow) return null

            val from = maxOf(slow.cursor, copy.cursor)

            if (from >= slow.end || slow.end > copy.end) return null

            val lease = FluxLease(++nextId, copy.owner, from, slow.end)

            lease.inMemory = true
            lease.lastTime = nanoTime()
            lease.lastData = lease.lastTime

            slow.end = from

            if (slow.cursor == from) {

                // Otherwise its last bytes are being written, and its
                // worker ends the range after that.
                if (slow.written == from) {
                    active.remove(slow.owner)
                    slow.taken = true
                } else {
                    slow.replacing = true
                }

                slow.ended = true
            }

            active[lease.owner] = lease
            rescuedEnds++

            gate.notifyAll()

            return lease
        }
    }

    /**
     * Gives [worker] a range. With [mayCopy] it can also be a second
     * request for a slow one, see [FluxLease.copyOf].
     */
    fun acquire(worker: Int, mayCopy: Boolean = false): FluxLease? {

        synchronized(gate) {

            while (!stopped) {

                if (
                    pending.isEmpty() &&
                    cursor >= endExclusive &&
                    active.isEmpty()
                ) {
                    return null
                }

                val isExtra = worker >= maximum
                val wait = retryUntil - nanoTime()

                if (wait > 0L && !isExtra) {

                    gate.wait(
                        (wait / 1_000_000L)
                            .coerceAtLeast(1L)
                    )

                    continue
                }

                // After a reduction, any worker may be the one that
                // the server still serves.
                if (
                    !isExtra &&
                    if (search != null) {
                        ordinary().size + copies.size >= target
                    } else {
                        worker >= target
                    }
                ) {

                    gate.wait()
                    continue
                }

                // F3.6 (P08 SS07): sustained storage pressure
                // throttles NEW assignments only. Active
                // leases keep flowing (their writes are the
                // pressure-clearing evidence); with nobody
                // active there is nothing to throttle against,
                // so grants proceed and cannot deadlock.
                if (
                    storageGate &&
                    storagePressureLatched &&
                    active.isNotEmpty()
                ) {

                    gate.wait(250L)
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
                    lease.lastData = lease.lastTime
                    lease.assignedNs = lease.lastTime
                    active[worker] = lease
                    return lease
                }

                if (cursor < endExclusive) {

                    val available = endExclusive - cursor

                    if (large && !rangeV2) {
                        chunk = FluxRangePolicy.size(
                            available,
                            target,
                            workerRate
                        )
                    }

                    // The second network can be much slower. It must
                    // not hold a large range at the end of the file.
                    val most = if (isExtra) {
                        extraRange()
                    } else {
                        Long.MAX_VALUE
                    }

                    // F3.4 Range V2 (P05 SS11): duration-targeted
                    // candidate from measured BodyRate plus the
                    // uncovered-turnaround EMA, fairness-bounded
                    // so early workers cannot starve later ones.
                    // Flag off: legacy chunk sizing, unchanged.
                    val length = if (rangeV2) {

                        val bodyRate = active.values
                            .map { it.rate }
                            .filter { it > 0.0 && it.isFinite() }
                            .takeIf { it.isNotEmpty() }
                            ?.average()

                        val workersNeeding = (
                            target - active.size
                        ).coerceIn(1, FluxWorkerSearch.MOST)
                        minOf(
                            FluxRangePolicy.chooseBytes(
                                FluxRangeInput(
                                    unassignedBytes = available,
                                    workersNeedingAssignments =
                                        workersNeeding,
                                    workerBodyRate = bodyRate,
                                    uncoveredTurnaroundSeconds =
                                        turnaroundEmaSeconds
                                            .takeIf { it >= 0.0 }
                                )
                            ),
                            available
                        )

                    } else {

                        minOf(chunk, available, most)
                    }

                    val lease = FluxLease(
                        ++nextId,
                        worker,
                        cursor,
                        cursor + length
                    )

                    cursor += length

                    lease.lastTime = nanoTime()
                    lease.lastData = lease.lastTime
                    lease.assignedNs = lease.lastTime
                    active[worker] = lease

                    if (rangeV2) {
                        grantSizes.add(length)
                    }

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

                            val threshold = when {
                                !tail -> 2L * 1024 * 1024
                                it.rate > 0.0 && it.remaining > it.rate ->
                                    SMALLEST_END
                                else -> SMALL_END
                            }

                            it.remaining >= threshold &&
                                it.attempts == 0 &&
                                it.helper == null && !it.inMemory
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

                        // F3.5 (P06 SS09): the split transaction
                        // runs under this gate; the boundary is
                        // at or after candidate.cursor (the
                        // reservation frontier), so outstanding
                        // reservations are never intersected.
                        var splitPoint = midpoint
                        var doSplit = true
                        var predictive = false

                        if (tailPlanMode > 0) {

                            tailProposals++

                            val plan = predictivePlan(
                                candidate
                            )

                            if (plan != null) {

                                tailAccepted++
                                tailPredictedSavingsSeconds +=
                                    plan.predictedSavingsSeconds

                                if (tailPlanMode == 2) {

                                    splitPoint =
                                        oldEnd - plan.helperBytes
                                    predictive = true
                                }

                            } else {

                                tailRejected++

                                if (tailPlanMode == 2) {
                                    doSplit = false
                                }
                            }
                        }

                        if (doSplit) {

                            candidate.end = splitPoint

                            val lease = FluxLease(
                                ++nextId,
                                worker,
                                splitPoint,
                                oldEnd
                            )

                            lease.lastTime = nanoTime()
                            lease.lastData = lease.lastTime
                            lease.assignedNs = lease.lastTime
                            active[worker] = lease

                            if (predictive) {
                                predictiveSplits++
                            }

                            splits.incrementAndGet()

                            return lease
                        }
                    }
                }

                if (mayCopy && !isExtra) {

                    slowest(worker)?.let { return it }

                    if (copiesLeft > 0) {
                        gate.wait(200L)
                        continue
                    }
                }

                gate.wait()
            }

            return null
        }
    }

    /**
     * F3.5: conservative predictive split proposal for the
     * straggler candidate (P06 SS05/SS07). Rates are derated
     * (original keeps 85% after the helper starts; helper rate
     * is the peer mean), startup uses the measured uncovered
     * turnaround EMA with a 0.5s conservative fallback, and a
     * fixed 0.25s execution-cost allowance is charged. Active
     * mode allows one predictive split per transfer (SS11).
     * Caller must hold the gate.
     */
    private fun predictivePlan(
        candidate: FluxLease
    ): FluxTailPlan? {

        if (tailPlanMode == 2 && predictiveSplits >= 1) {
            return null
        }

        val a0 = candidate.rate

        if (!a0.isFinite() || a0 <= 0.0) {
            return null
        }

        val peers = active.values
            .filter { it !== candidate }
            .map { it.rate }
            .filter { it > 0.0 && it.isFinite() }

        val helperRate = if (peers.isNotEmpty()) {
            peers.average()
        } else {
            a0
        }

        val startup = turnaroundEmaSeconds
            .takeIf { it >= 0.0 } ?: 0.5

        return FluxTailPlanner.plan(
            FluxTailInput(
                transferableBytes = candidate.remaining,
                originalRateBefore = a0,
                originalRateAfter = a0 * 0.85,
                helperRate = helperRate,
                helperStartupSeconds = startup,
                additionalCostSeconds = 0.25
            )
        )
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
            workerBytes[lease.owner] += amount.toLong()

            if (stopped) return

            // F1.11: negative amounts can only come from a caller
            // defect; never let them deflate sampling windows.
            if (amount < 0) return

            lease.sampledBytes += amount

            sessionBytes += amount

            lease.recovered += amount

            lease.delivered += amount
            lease.flowing = true
            lease.asked = true
            lease.silences = 0

            if (gentleUntil != Long.MIN_VALUE) {
                gentleUntil = Long.MIN_VALUE
                gate.notifyAll()
            }

            lease.lastData = nanoTime()

            val isExtra = isExtra(lease)

            if (isExtra) lastExtra = nanoTime()

            if (lease.recovered >= RECOVERED_BYTES) {
                lease.attempts = 0
            }

            val now = nanoTime()

            // An outage says nothing about worker efficiency.
            if (
                fastStart && !isExtra &&
                now - lastCommit >= 5L * SECOND
            ) {
                restartMeasurement(now)
            }

            if (!isExtra) lastCommit = now

            // F3.4 Range V2: first body progress ends the
            // uncovered assignment-turnaround measurement
            // (P05 SS04); retained as a conservative EMA.
            if (
                (rangeV2 || tailPlanMode > 0) &&
                amount > 0 && !lease.bodyStarted
            ) {

                lease.bodyStarted = true

                val sample = (now - lease.assignedNs)
                    .coerceAtLeast(0L) / 1_000_000_000.0

                if (sample.isFinite()) {

                    turnaroundEmaSeconds =
                        if (turnaroundEmaSeconds < 0.0) {
                            sample
                        } else {
                            turnaroundEmaSeconds * 0.7 +
                                sample * 0.3
                        }
                }
            }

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

                if (!isExtra) {
                    workerRate = if (workerRate == 0.0) {
                        measured
                    } else {
                        workerRate * 0.9 + measured * 0.1
                    }
                }

                lease.lastTime = now
                lease.sampledBytes = 0L
            }

            if (!adaptive || isExtra) return

            // FLUX C.05: ignore in-flight adaptive samples
            // during mandatory server backoff.
            if (now < retryUntil) return

            // FLUX C.09 / C.10:
            // Count successfully committed increments only.
            // Initial probe bytes and out-of-order global
            // progress snapshots cannot inflate this rate.
            windowBytes += amount.toLong()

            val elapsed = now - lastTune

            if (search != null) {
                if (elapsed >= SECOND) measure(now, totalBytes)
                return
            }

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

            // F3.3 V2: retain recent window rates for the
            // robust relative-noise estimate (P04 SS05).
            windowRates.add(rate)

            if (windowRates.size > 12) {
                windowRates.removeAt(0)
            }

            if (
                adaptiveV2 &&
                phase == FluxPhase.PRESSURE &&
                now >= retryUntil
            ) {
                // Pressure cleared: re-derive concurrency from
                // fresh evidence; never restore the obsolete
                // pre-backoff trial (P04 SS02 RECOVER).
                phase = FluxPhase.RECOVER
            }

            // F1.11: never emit NaN/Inf fractions from degenerate
            // interval bounds into policy comparisons.
            if (endExclusive <= 0L) return

            val fraction =
                totalBytes.toDouble() / endExclusive

            // F3.3 V2 FINISH: stop exploration when the
            // estimated remaining time is too short for a
            // trial to repay its startup cost (P04 SS02/SS08),
            // not only at a fixed fraction.
            val remainingBytes =
                (endExclusive - totalBytes).coerceAtLeast(0L)

            val etaSeconds =
                if (smoothed > 0.0) {
                    remainingBytes.toDouble() / smoothed
                } else {
                    Double.MAX_VALUE
                }

            if (
                // Huge files still have hours of work left at 80%.
                (!large && fraction >= 0.80) ||
                (adaptiveV2 && etaSeconds < 12.0)
            ) {

                if (adaptiveV2) {
                    phase = FluxPhase.FINISH
                }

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

                if (adaptiveV2) {

                    // F3.3 V2: noise-aware trial conclusion
                    // (P04 SS05/SS06). The scheduler remains
                    // the single concurrency authority; this
                    // only decides KEEP/ROLLBACK/OBSERVE.
                    val productive =
                        active.values.count { it.rate > 0.0 }

                    val decision = FluxTrialPolicy.evaluate(
                        FluxTrialEvidence(
                            baselineBytesPerSecond = baseline,
                            trialBytesPerSecond = rate,
                            baselineWorkers = trialWorkers,
                            trialWorkers = target,
                            productiveWorkers = productive,
                            elapsedNs = now - trialStartNs,
                            relativeNoise =
                                FluxNoise.relativeNoise(
                                    windowRates
                                ),
                            pressure = false,
                            serverBackoff = false
                        )
                    )

                    when (decision) {

                        FluxTrialDecision.KEEP -> {

                            cooldownUntil =
                                now + 6_000_000_000L

                            trialWorkers = 0
                            stableWindows = 0
                            phase = FluxPhase.CRUISE
                        }

                        FluxTrialDecision.ROLLBACK,
                        FluxTrialDecision.BACKOFF -> {

                            target = trialWorkers

                            rollbackCount++

                            cooldownUntil =
                                now + 12_000_000_000L

                            trialWorkers = 0
                            stableWindows = 0
                            phase = FluxPhase.CRUISE
                        }

                        FluxTrialDecision.OBSERVE -> {

                            // SETTLE: newly started workers
                            // have not had a fair window yet.
                            // The policy deadline bounds this;
                            // OBSERVE never extends forever.
                            phase = FluxPhase.SETTLE
                        }
                    }

                } else if (rate < baseline * 1.06) {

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

                    trialWorkers = 0
                    stableWindows = 0

                } else {

                    failedTrials = 0

                    if (fastStart) smoothed = rate

                    cooldownUntil = now + if (growing) {
                        3L * SECOND
                    } else {
                        6L * SECOND
                    }

                    trialWorkers = 0
                    stableWindows = 0
                }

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

                    // F3.3 V2: explore only when the expected
                    // completion benefit repays startup cost
                    // (P04 SS08). Predicted rate is bounded:
                    // linear scaling capped at +50%.
                    val candidate = target + 1

                    val predictedRate = smoothed * minOf(
                        candidate.toDouble() /
                            maxOf(1, target).toDouble(),
                        1.5
                    )

                    val savings =
                        FluxExplorationBenefit
                            .expectedSavingsSeconds(
                                remainingBytes = remainingBytes,
                                currentRate = smoothed,
                                predictedRate = predictedRate,
                                startupSeconds = 2.0,
                                additionalCostSeconds = 0.5
                            )

                    if (!adaptiveV2 || savings > 0.0) {

                        baseline = smoothed

                        trialWorkers = target

                        target = if (growing) {
                            minOf(target * 2, maximum)
                        } else {
                            target + 1
                        }

                        peak = maxOf(peak, target)

                        stableWindows = 0

                        trialStartNs = now

                        if (adaptiveV2) {
                            phase = FluxPhase.SETTLE
                        }
                    }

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

    /**
     * Closes one measured period of the app's Auto mode. Caller must
     * hold the gate.
     */
    private fun measure(now: Long, totalBytes: Long) {

        val from = lastTune
        val search = checkNotNull(search)

        // Nothing arrived for a while. That says nothing about speed.
        if (now - from > LONGEST_WINDOW) {
            restartMeasurement(now)
            return
        }

        val rate = windowBytes * SECOND.toDouble() / (now - from)

        windowBytes = 0L
        lastTune = now

        if (rate <= 0.0) return

        smoothed = if (smoothed <= 0.0) {
            rate
        } else {
            smoothed * 0.8 + rate * 0.2
        }

        if (frozen || comparing) return

        val left = endExclusive - totalBytes
        val fraction = totalBytes.toDouble() / endExclusive

        if (compared(from, now, rate, left / smoothed)) return

        // Large files are sized for each request in acquire().
        if (!large) {
            chunk = when {
                fraction >= 0.80 -> 2L
                fraction >= 0.65 ||
                    endExclusive < 128L * 1024 * 1024 -> 3L
                smoothed >= 12_000_000.0 -> 8L
                smoothed >= 6_000_000.0 -> 6L
                else -> 4L
            } * 1024 * 1024
        }

        search.window(
            from,
            now,
            rate,
            ordinary().count { it.flowing },
            ordinary().count { !it.flowing },
            // A trial is judged within seconds, so it can still pay
            // off when a little more work than that is left.
            cursor < endExclusive &&
                if (large) left > smoothed * 15.0 else fraction < 0.60
        )

        repeat(search.harmful) { endOne() }

        follow()
    }

    /** True while the optional comparison chooses the workers. */
    private fun compared(
        from: Long,
        now: Long,
        rate: Double,
        secondsLeft: Double
    ): Boolean {

        val running = comparison ?: return false

        if (search?.chosen != null) return false

        val before = running.target
        running.window(from, now, rate, secondsLeft)

        val chosen = running.target

        if (chosen == before) return chosen != null

        chosen?.let { repeat(ordinary().size - it) { endOne() } }

        // The search continues where it was before.
        if (chosen == null) search?.restart(now)

        follow()

        return true
    }

    /**
     * Ends the slowest connection. The rest of its range goes back for
     * the remaining workers.
     */
    private fun endOne() {

        val now = nanoTime()

        fun speed(lease: FluxLease): Double = when {
            now - lease.lastData > 2L * SECOND -> 0.0
            else -> lease.rate
        }

        // One that just started has had no chance to be fast.
        val lease = ordinary()
            .filter { it.remaining >= FluxRangePolicy.MINIMUM }
            .minWithOrNull(
                compareBy<FluxLease> {
                    it.flowing && now - it.assignedNs < 3L * SECOND &&
                        it.done > 0L
                }.thenBy { speed(it) }.thenByDescending { it.remaining }
            )
            ?: return

        pending.addFirst(
            FluxLease(++nextId, -1, lease.cursor, lease.end)
        )

        lease.end = lease.cursor
    }

    private val workerBytes = LongArray(maximum + extra)

    /** What every busy worker has written and still has to do. */
    fun workers(): List<FluxSlowConnections.Sample> =
        synchronized(gate) {

            // A connection is used again for later ranges.
            val later = unassigned() /
                active.size.coerceAtLeast(1)

            ordinary().map {
                FluxSlowConnections.Sample(
                    it.owner,
                    workerBytes[it.owner],
                    it.remaining + later,
                    it.call != null
                )
            }
        }

    private var lastFailure = 0L
    private var hasFailed = false

    /** Any error of a request, including "too many requests". */
    fun failed() {
        synchronized(gate) {
            hasFailed = true
            lastFailure = nanoTime()
        }
    }

    /** True if the server or network recently had a problem. */
    fun recentlyLimited(): Boolean = synchronized(gate) {
        hasFailed &&
            maxOf(nanoTime() - lastFailure, 0L) < 60L * SECOND ||
            retryUntil - nanoTime() > 0L
    }

    /** Ends the connection of [worker]. Its range then continues. */
    fun replaceConnection(worker: Int) {

        val call = synchronized(gate) {
            active[worker]?.let { lease ->
                lease.call?.also { lease.replacing = true }
            }
        }

        call?.cancel()
    }

    fun complete(lease: FluxLease) {

        // Second requests that are of no use any more.
        val late = synchronized(gate) {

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

            val seconds = (nanoTime() - lease.assignedNs) / 1e9

            if (
                lease.assignedNs != 0L && lease.done >= 256L * 1024 &&
                seconds > 0.0
            ) {
                val rate = lease.done / seconds

                finishedRate = if (finishedRate == 0.0) {
                    rate
                } else {
                    finishedRate * 0.8 + rate * 0.2
                }
            }

            gate.notifyAll()

            if (
                active.isEmpty() && pending.isEmpty() &&
                cursor >= endExclusive
            ) copies.toList() else listOfNotNull(lease.helper)
        }

        late.forEach { it.running?.cancel() }
    }
}

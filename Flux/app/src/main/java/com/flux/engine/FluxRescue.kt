package com.flux.engine

/**
 * Repairs a download whose speed has collapsed.
 *
 * Every connection can become slow at the same moment: after a short
 * loss of signal, because of a bad route, or because too many of them
 * disturbed each other. Old connections then stay slow for a long time,
 * while a new one is fast. But if the signal is weak, a new one is slow
 * as well, and more connections would only make it worse.
 *
 * So one connection is renewed first, over another address if there is
 * one. Only if it is much faster than the others, they follow.
 *
 * Not thread-safe. One timer calls it about twice a second.
 */
class FluxRescue {

    /** What a worker has written since the start of the download. */
    data class Sample(
        val worker: Int,
        val written: Long,
        // It receives data over a connection that can be renewed.
        val replaceable: Boolean
    )

    enum class State { WATCHING, TESTING, RENEWING, WAITING }

    var state = State.WATCHING
        private set

    /** True while nothing else should change the connections. */
    val busy: Boolean
        get() = state != State.WATCHING

    var started = 0
        private set

    /** Rescues after which the speed was clearly better. */
    var helped = 0
        private set

    /** Told what happened, for the speed log. */
    var onEvent: ((String) -> Unit)? = null

    /** The new connection should use another address. */
    var onTest: (() -> Unit)? = null

    /** The connection of this worker was much faster than the others. */
    var onFaster: ((Int) -> Unit)? = null

    private class Moment(val at: Long, val written: Map<Int, Long>) {
        val total = written.values.sum()
    }

    // The last minute, oldest first.
    private val moments = ArrayDeque<Moment>()

    // Workers disappear from the samples between two ranges.
    private val latest = HashMap<Int, Long>()

    private var tested = -1
    private var testedFrom = 0L
    private var testedAt = 0L
    private var firstData = 0L
    private var firstBytes = 0L
    private var oldRate = 0.0
    private var totalBefore = 0.0
    private var others: Map<Int, Long> = emptyMap()

    private val queue = ArrayDeque<Int>()
    private var judgeAt = 0L
    private var nextAllowed = Long.MIN_VALUE
    private var pause = FIRST_PAUSE

    /** Forgets the speeds, after a pause or a change of the network. */
    fun reset(networkChanged: Boolean = false) {
        moments.clear()
        queue.clear()
        state = State.WATCHING
        if (networkChanged) {
            pause = FIRST_PAUSE
            nextAllowed = Long.MIN_VALUE
        }
    }

    /**
     * The app itself is changing connections. That costs speed for a
     * moment and is no collapse. [another]: from now on a different
     * number is used, so the speed before says nothing.
     */
    fun changing(now: Long, another: Boolean = false) {
        if (another) reset()
        nextAllowed = maxOf(nextAllowed, now + OWN_CHANGE)
    }

    /**
     * Returns the workers whose connections should be renewed now.
     * [secondsLeft] is the rest of the file at the present speed.
     */
    fun inspect(
        now: Long,
        samples: List<Sample>,
        limited: Boolean,
        bytesLeft: Long
    ): List<Int> {

        if (limited) {
            reset()
            return emptyList()
        }

        // The phone was asleep: old times mean nothing.
        if (moments.isNotEmpty() && now - moments.last().at > GAP) reset()

        for (sample in samples) latest[sample.worker] = sample.written

        moments.addLast(Moment(now, HashMap(latest)))

        while (now - moments.first().at > MEMORY) moments.removeFirst()

        return when (state) {
            State.WATCHING -> watch(now, samples, bytesLeft)
            State.TESTING -> test(now, samples)
            State.RENEWING -> renew(now, samples)
            State.WAITING -> {
                if (now >= judgeAt) judge(now)
                emptyList()
            }
        }
    }

    /** Speed of [worker], or of all, since [from]. */
    private fun rate(from: Long, now: Long, worker: Int? = null): Double {

        val first = moments.lastOrNull { it.at <= from } ?: moments.first()
        val last = moments.last()
        val seconds = (last.at - first.at) / 1e9

        if (seconds <= 0.0) return 0.0

        val bytes = if (worker == null) {
            last.total - first.total
        } else {
            (last.written[worker] ?: 0L) - (first.written[worker] ?: 0L)
        }

        return bytes / seconds
    }

    /** The best five seconds of the last minute. */
    private fun best(): Double {

        var best = 0.0
        var first = 0

        for (last in moments.indices) {

            while (
                moments[last].at - moments[first + 1].at >= WINDOW
            ) first++

            val length = moments[last].at - moments[first].at

            if (length < WINDOW) continue

            best = maxOf(
                best,
                (moments[last].total - moments[first].total) /
                    (length / 1e9)
            )
        }

        return best
    }

    private fun watch(
        now: Long,
        samples: List<Sample>,
        bytesLeft: Long
    ): List<Int> {

        if (
            now < nextAllowed || moments.size < 2 ||
            now - moments.first().at < WINDOW * 2
        ) return emptyList()

        val rate = rate(now - WINDOW, now)

        if (rate * COLLAPSED >= best()) {
            if (now - nextAllowed > pause * 2) pause = FIRST_PAUSE
            return emptyList()
        }

        // Without any data it is an outage, and others handle that.
        if (rate <= 0.0 || bytesLeft < rate * LEAST_SECONDS) {
            return emptyList()
        }

        val slowest = samples.filter { it.replaceable }
            .minByOrNull { rate(now - WINDOW, now, it.worker) }
            ?: return emptyList()

        state = State.TESTING
        started++
        tested = slowest.worker
        testedFrom = slowest.written
        testedAt = now
        firstData = 0L
        oldRate = rate(now - WINDOW, now, tested)
        totalBefore = rate

        onEvent?.invoke("speed collapsed, one connection is renewed")
        onTest?.invoke()

        return listOf(tested)
    }

    private fun test(now: Long, samples: List<Sample>): List<Int> {

        val written = latest[tested] ?: 0L

        if (firstData == 0L) {

            if (written > testedFrom) {
                firstData = now
            } else if (now - testedAt > LONGEST_START) {
                weak(now, "the new connection got no data")
            }

            return emptyList()
        }

        // Its first second says little.
        if (now - firstData < SECOND) {
            firstBytes = written
            others = HashMap(latest)
            return emptyList()
        }

        val seconds = (now - firstData) / 1e9 - 0.5

        if (seconds < 2.0) return emptyList()

        val fresh = (written - firstBytes) / seconds

        val present = samples.filter { it.worker != tested }

        val rates = present.map {
            it.worker to (it.written - (others[it.worker] ?: it.written)) /
                seconds
        }.sortedBy { it.second }

        val old = if (rates.isEmpty()) {
            oldRate
        } else {
            rates[rates.size / 2].second
        }

        // The share of an old connection was larger when the whole
        // line was faster, so only the present moment counts.
        val much = fresh > old * if (seconds < 3.5) 3.0 else 2.0

        if (!much) {
            if (seconds >= 3.5) weak(now, "new connections are slow too")
            return emptyList()
        }

        onFaster?.invoke(tested)

        queue.clear()
        queue.addAll(
            rates.filter { it.second * 2.0 < fresh }.map { it.first }
        )

        onEvent?.invoke(
            "the new connection is much faster, ${queue.size} others follow"
        )

        state = State.RENEWING

        return renew(now, samples)
    }

    private fun renew(now: Long, samples: List<Sample>): List<Int> {

        val possible = samples.filter { it.replaceable }
            .map { it.worker }.toSet()

        val result = mutableListOf<Int>()
        val count = maxOf(1, queue.size / 3)

        while (result.size < count && queue.isNotEmpty()) {
            val worker = queue.removeFirst()
            if (worker in possible) result.add(worker)
        }

        if (queue.isEmpty()) {
            state = State.WAITING
            judgeAt = now + JUDGE_AFTER
        }

        return result
    }

    private fun judge(now: Long) {

        state = State.WATCHING

        val rate = rate(now - JUDGE_AFTER / 2, now)

        if (rate >= totalBefore * 1.25) {
            helped++
            pause = FIRST_PAUSE
            nextAllowed = now + pause
            onEvent?.invoke("the speed is back")
        } else {
            weak(now, "it did not help")
        }
    }

    private fun weak(now: Long, reason: String) {
        state = State.WATCHING
        nextAllowed = now + pause
        pause = minOf(pause * 2, LONGEST_PAUSE)
        onEvent?.invoke("no repair: $reason")
    }

    private companion object {

        const val SECOND = 1_000_000_000L
        const val MEMORY = 60L * SECOND
        const val GAP = 3L * SECOND

        const val WINDOW = 4L * SECOND
        const val COLLAPSED = 2.0
        const val LEAST_SECONDS = 20.0

        const val LONGEST_START = 6L * SECOND
        const val JUDGE_AFTER = 5L * SECOND

        const val OWN_CHANGE = 10L * SECOND
        const val FIRST_PAUSE = 30L * SECOND
        const val LONGEST_PAUSE = 240L * SECOND
    }
}

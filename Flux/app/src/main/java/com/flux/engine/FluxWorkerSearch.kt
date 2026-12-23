package com.flux.engine

/**
 * Finds the number of connections that downloads fastest.
 *
 * Too few connections can cost most of the speed for hours, while a
 * few unnecessary ones usually cost nothing. So it takes large steps,
 * and judges each one only after the new connections deliver data:
 *
 * - Growing doubles the count until a step does not help.
 * - A step that does not help is checked against the speed before
 *   and after it, because the network may have changed meanwhile.
 * - Later, steps are tried again. An unnecessary trial is nearly free.
 * - Slower traffic or a broken connection is no reason to use fewer.
 *   A refusal is one: then the count that the server really serves
 *   becomes the limit, and higher counts are tried ever less often.
 * - On mobile data the speed changes all the time. So a count that has
 *   done well for long is not doubted at each change.
 *
 * Not thread-safe. The scheduler calls it while holding its lock.
 */
class FluxWorkerSearch(
    initial: Int,
    private val maximum: Int,
    // Most connections that Auto uses. The user may choose more.
    private val automatic: Int = maximum
) {

    /** Speed that was measured with [workers] connections. */
    data class Measured(
        val workers: Int,
        val bytesPerSecond: Double,
        val seconds: Double
    )

    var target = initial
        private set

    var peak = initial
        private set

    /** The count that the user wants, or null while Auto decides. */
    var chosen: Int? = null
        private set

    /** Steps that did not help and were taken back. */
    var rollbacks = 0
        private set

    /** Connections to end now, because they made the speed worse. */
    var harmful = 0
        private set

    /** Moments at which the server refused connections. */
    var refusals = 0
        private set

    // Speeds with the current count, newest last.
    private val rates = ArrayDeque<Double>()
    private var measureFrom = 0L
    private var started = false
    private var measuredSince = 0L

    // The count and speed before the running trial.
    private var before = 0
    private var baseline = 0.0
    private var trialStarted = 0L

    // A step that was taken back, until the speed after it is known.
    private var rejected = 0
    private var rejectedRate = 0.0

    private var nextTrial = 0L
    private var pause = FIRST_PAUSE
    private var failedSteps = 0

    private var nextCheck = 0L
    private var checkPause = FIRST_LIMIT_PAUSE * 2

    // Speed when the last search ended without a better count.
    private var settledRate = 0.0

    private var limit = maximum
    private var limitUntil = Long.MIN_VALUE
    private var limitPause = FIRST_LIMIT_PAUSE
    private var limitHits = 0
    private var lastRefusal = Long.MIN_VALUE

    // Most connections that the server has served at once.
    private var served = 0
    private var doubted = Long.MIN_VALUE

    private val totals = LinkedHashMap<Int, DoubleArray>()

    /** Counts used for a while, with their average speeds. */
    fun measured(): List<Measured> = totals
        .filterValues { it[1] >= 3.0 }
        .map { (workers, sum) ->
            Measured(workers, sum[0] / sum[1], sum[1])
        }
        .sortedBy { it.workers }

    /**
     * One measured period, in which [serving] connections delivered
     * data and [starting] others have not delivered anything yet.
     */
    fun window(
        from: Long,
        now: Long,
        rate: Double,
        serving: Int,
        starting: Int,
        worthTesting: Boolean
    ) {

        served = maxOf(served, serving)
        harmful = 0
        returnToChoice(now)

        if (rate <= 0.0 || now <= from) return

        // The first period includes opening the connections.
        if (!started) {
            started = true
            measureFrom = now
        }

        // The new connections are still being opened.
        if (
            before > 0 && starting > 0 &&
            now - trialStarted < LONGEST_SETTLE
        ) {
            measureFrom = now
        }

        if (from < measureFrom) return

        if (rates.isEmpty()) measuredSince = from

        rates.addLast(rate)

        while (rates.size > KEPT_WINDOWS) rates.removeFirst()

        val seconds = (now - from) / 1e9
        val sum = totals.getOrPut(target) { DoubleArray(2) }
        sum[0] += rate * seconds
        sum[1] += seconds

        when {
            chosen != null -> Unit
            before > 0 -> judge(now)
            else -> hold(now, worthTesting)
        }
    }

    /** Uses [count] connections, or lets Auto decide if it is null. */
    fun choose(count: Int?, now: Long) {

        chosen = count?.coerceIn(1, maximum)

        restart(now)
        harmful = 0
        failedSteps = 0
        settledRate = 0.0

        val wanted = minOf(chosen ?: target, allowed(now))

        if (wanted != target) change(wanted, now)
    }

    /** A chosen count returns once the server's limit is over. */
    private fun returnToChoice(now: Long) {

        val wanted = minOf(chosen ?: return, allowed(now))

        if (target < wanted) change(wanted, now)
    }

    private fun judge(now: Long) {

        val measured = now - measuredSince

        if (measured < MEASURE) return

        val rate = median(rates)
        val gain = rate / baseline - 1.0

        val steppedFrom = before
        val more = target > steppedFrom
        val needed = when {
            !more -> CLEARLY_BETTER
            target > USUAL -> WORTHWHILE_ABOVE_USUAL
            else -> WORTHWHILE
        }
        // Still speeding up, or too close to call: look longer.
        val rising = rates.last() > rates.first() * 1.1
        val unclear =
            kotlin.math.abs(gain - needed) < spread(rates) / 2.0

        if (measured < LONGEST_MEASURE && (rising || unclear)) return

        before = 0

        if (gain >= needed) {
            if (more) {
                keep(now)
            } else {
                nextTrial = now + HARMFUL_PAUSE
                settledRate = rate
            }
            return
        }

        // Opening one more connection near a server's limit only
        // tests whether it is accepted.
        if (limitHits > 1 && more && gain > -0.05) {
            limitHits = 1
            keep(now)
            return
        }

        rejected = target
        rejectedRate = rate

        // Otherwise the extra ones just finish their ranges.
        if (gain < HARMFUL && more) {
            harmful = target - steppedFrom
            pause = maxOf(pause, HARMFUL_PAUSE)
        }

        target = steppedFrom
        rollbacks++
        failedSteps++
        nextTrial = now + pause
        settle(now)
    }

    private fun keep(now: Long) {

        failedSteps = 0
        rejected = 0
        pause = FIRST_PAUSE
        nextTrial = now
        limitPause = FIRST_LIMIT_PAUSE

        // The speed with this count is known already, so the next
        // step can follow at once.
        if (now - measuredSince >= MEASURE) {
            tryMore(now)
        }
    }

    private fun hold(now: Long, worthTesting: Boolean) {

        if (now - measuredSince < MEASURE) return

        val rate = median(rates)

        if (rejected > 0) {

            val higher = rejected
            val between = (baseline + rate) / 2.0

            rejected = 0

            // It only looked useless because the network became
            // slower during the trial.
            if (
                higher in target + 1..allowed(now) &&
                rejectedRate / between - 1.0 >=
                if (higher > USUAL) WORTHWHILE_ABOVE_USUAL else WORTHWHILE
            ) {
                rollbacks--
                failedSteps = 0
                pause = FIRST_PAUSE
                change(higher, now)
                nextTrial = now
                return
            }

            settledRate = rate
            pause = minOf(
                pause * 2,
                maxOf(
                    pause,
                    if (higher > USUAL) {
                        LONGEST_PAUSE_ABOVE_USUAL
                    } else {
                        LONGEST_PAUSE
                    }
                )
            )
        }

        // Another speed may need another number of connections.
        if (
            settledRate > 0.0 && rates.size >= SHIFT_WINDOWS &&
            (
                rate > settledRate * 1.3 ||
                    rate < settledRate * 0.7
                )
        ) {
            settledRate = rate
            if (!proven(target) || rate > average(target) * 1.4) {
                pause = FIRST_PAUSE
                nextTrial = minOf(nextTrial, now + FIRST_PAUSE / 2)
            }
        }

        if (!worthTesting) return

        if (now >= nextTrial) tryMore(now)

        if (before == 0 && now >= nextCheck) tryFewer(rate, now)
    }

    /**
     * A step can be kept by mistake while the speed changes. So if
     * fewer connections were faster on average, they are compared
     * again. Without that evidence fewer are never tried.
     */
    private fun tryFewer(rate: Double, now: Long) {

        // Averages, because the speed of this moment may be a dip.
        val known = measured().filter { it.seconds >= 5.0 }

        val current = known.firstOrNull { it.workers == target }
            ?: return

        val better = known
            .filter { it.workers < target }
            .maxByOrNull { it.bytesPerSecond }
            ?.takeIf {
                it.bytesPerSecond > maxOf(
                    current.bytesPerSecond, rate
                ) * 1.05
            }
            ?: return
        nextCheck = now + checkPause
        checkPause = minOf(checkPause * 2, LONGEST_LIMIT_PAUSE * 2)

        before = target
        baseline = rate
        trialStarted = now
        harmful = target - better.workers

        change(better.workers, now)
    }

    /**
     * True if [workers] were used for long, and clearly more were not
     * faster on average. On mobile data the speed changes all the
     * time, which is no reason to doubt this again and again.
     */
    private fun proven(workers: Int): Boolean {

        val own = totals[workers] ?: return false

        if (own[1] < PROVEN_SECONDS) return false

        val more = totals.filterKeys { it >= workers * 5 / 4 }.values
        val seconds = more.sumOf { it[1] }

        return seconds >= PROVEN_SECONDS / 4 &&
            more.sumOf { it[0] } / seconds <= own[0] / own[1] * 0.95
    }

    private fun average(workers: Int): Double =
        totals[workers]?.let { it[0] / it[1] } ?: 0.0

    private fun tryMore(now: Long) {

        val allowed = allowed(now)

        if (target >= allowed) return

        val next = when {
            // The server has refused this before: one at a time.
            limitHits > 1 -> target + 1

            // Doubling first, then also something in between.
            failedSteps % 2 == 1 -> target + (target + 1) / 2

            else -> target * 2
        }

        before = target
        baseline = median(rates)
        trialStarted = now

        change(minOf(next, allowed), now)
    }

    private fun change(count: Int, now: Long) {
        target = count
        peak = maxOf(peak, count)
        settle(now)
    }

    /** Speeds count again once the change has taken effect. */
    private fun settle(now: Long) {
        rates.clear()
        measureFrom = now + SETTLE
    }

    private fun allowed(now: Long): Int {

        val most = if (chosen != null) maximum else automatic

        return if (now >= limitUntil) most else minOf(limit, most)
    }

    /**
     * The server refused a connection while it served [accepted]
     * others. Refusals at the same moment are one event. Returns
     * true if this lowers the number of connections.
     */
    fun refused(now: Long, accepted: Int): Boolean {

        // It has served this many before. Perhaps it has not noticed
        // yet that other requests ended. Only refusals that go on for
        // a while prove a lower limit.
        if (accepted > 0 && target <= served) {

            val known = doubted != Long.MIN_VALUE

            if (!known || now - doubted > DOUBT) {
                doubted = now
                return false
            }

            if (now - doubted < SAME_REFUSAL) return false

            doubted = Long.MIN_VALUE
            served = accepted
        }
        val same = lastRefusal != Long.MIN_VALUE &&
            now - lastRefusal < SAME_REFUSAL

        lastRefusal = now

        if (!same) {

            refusals++
            limitHits++

            limitPause = if (limitHits == 1) {
                FIRST_LIMIT_PAUSE
            } else {
                minOf(limitPause * 2, LONGEST_LIMIT_PAUSE)
            }
        }

        // Nothing is served at all: the server is overloaded.
        val possible = if (accepted > 0) {
            maxOf(accepted, served)
        } else if (same) {
            target
        } else {
            target / 2
        }

        target = minOf(target, possible).coerceAtLeast(1)

        limit = target
        limitUntil = now + limitPause

        before = 0
        rejected = 0
        nextTrial = limitUntil
        settle(now)

        return true
    }

    /** A pause or outage says nothing about speed. */
    fun restart(now: Long) {

        // A running trial cannot be judged any more. Its count
        // stays, because more connections are rarely harmful.
        before = 0
        rejected = 0
        rates.clear()
        measureFrom = now
        nextTrial = minOf(nextTrial, now)
    }

    /** Another network: nothing that was learned here applies. */
    fun networkChanged(now: Long) {
        restart(now)
        failedSteps = 0
        settledRate = 0.0
        pause = FIRST_PAUSE
        nextTrial = now
        limitUntil = now
        limitHits = 0
        limitPause = FIRST_LIMIT_PAUSE
        served = 0
        totals.clear()
    }

    companion object {

        /** Most connections that Auto may use for one download. */
        const val MOST = 32

        // More than this can bother a server, so it must clearly help.
        private const val USUAL = 16
        private const val WORTHWHILE_ABOVE_USUAL = 0.05

        private const val SECOND = 1_000_000_000L
        private const val LONGEST_PAUSE_ABOVE_USUAL = 240L * SECOND
        private const val KEPT_WINDOWS = 8
        private const val SHIFT_WINDOWS = 5

        private const val SETTLE = 2L * SECOND
        private const val LONGEST_SETTLE = 6L * SECOND
        private const val MEASURE = 3L * SECOND
        private const val LONGEST_MEASURE = 8L * SECOND

        // Every step adds at least a third, so real gains are larger.
        // When it makes no difference, more connections still suffer
        // less from lost packets and broken connections.
        private const val WORTHWHILE = 0.01
        private const val CLEARLY_BETTER = 0.03

        private const val HARMFUL = -0.08
        private const val HARMFUL_PAUSE = 120L * SECOND

        private const val PROVEN_SECONDS = 90.0
        private const val FIRST_PAUSE = 15L * SECOND
        private const val LONGEST_PAUSE = 60L * SECOND

        private const val SAME_REFUSAL = 3L * SECOND
        private const val DOUBT = 10L * SECOND
        private const val FIRST_LIMIT_PAUSE = 15L * SECOND
        private const val LONGEST_LIMIT_PAUSE = 240L * SECOND

        private fun median(values: Collection<Double>): Double {
            val sorted = values.sorted()
            val middle = sorted.size / 2
            return if (sorted.size % 2 == 1) {
                sorted[middle]
            } else {
                (sorted[middle - 1] + sorted[middle]) / 2.0
            }
        }

        /** Typical distance from the median, relative to it. */
        private fun spread(values: Collection<Double>): Double {
            val middle = median(values)
            return median(values.map { kotlin.math.abs(it - middle) }) /
                middle
        }
    }
}

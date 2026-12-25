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
 * - If the speed changes all the time, a gain must be larger than
 *   these changes. Otherwise chance alone would lead to the maximum.
 * - If more connections made it slower, half as many are tried, down
 *   to one. On a weak mobile signal few connections can be fastest.
 * - After a large drop it returns to the best count of the last
 *   minute. A count that made things worse has to wait for minutes.
 * - A refusal means that the count that the server really serves is
 *   the limit, and higher counts are tried ever less often.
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
    private var baselineDoubt = 0.0
    private var trialStarted = 0L

    // The last step to more connections.
    private var increasedAt = Long.MIN_VALUE
    private var increasedFrom = 0

    // The speed of the last minutes, to know what worked just now.
    private class Period(
        val until: Long,
        val workers: Int,
        val rate: Double,
        val seconds: Double
    )

    private val recent = ArrayDeque<Period>()

    // Counts that lost a comparison, until when they are not tried
    // again, and how long that was.
    private val waiting = HashMap<Int, LongArray>()

    // More connections made it slower, so fewer may be faster.
    private var fewerWanted = false

    // The last trial did not help at all.
    private var useless = false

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

    /** Counts used since the last great change, with their speeds. */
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

        recent.addLast(Period(now, target, rate, seconds))

        while (now - recent.first().until > RECENT) recent.removeFirst()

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
        val steppedFrom = before
        val more = target > steppedFrom

        // Clearly slower with fewer: no need to look any longer.
        val hopeless = !more && rates.size >= 2 &&
            rates.max() < baseline * (0.75 - baselineDoubt)

        if (measured < MEASURE && !hopeless) return

        val rate = median(rates)
        val gain = rate / baseline - 1.0

        // How much both speeds may differ by chance.
        val doubt = kotlin.math.hypot(baselineDoubt, doubt(rates))

        val needed = when {
            !more -> maxOf(CLEARLY_BETTER, doubt)
            else -> worthwhile(target, doubt)
        }
        // Still speeding up, or too close to call: look longer.
        val rising = rates.last() > rates.first() * 1.1
        val unclear = kotlin.math.abs(gain - needed) <
            maxOf(spread(rates) / 2.0, doubt.takeIf { it > STEADY } ?: 0.0)

        if (
            !hopeless && measured < LONGEST_MEASURE && (rising || unclear)
        ) return

        before = 0

        if (gain >= needed) {

            waiting.remove(target)

            if (gain > needed + CONVINCING) useless = false

            if (more) {
                keep(now)
            } else {
                // Perhaps even fewer are better.
                block(steppedFrom, now, FIRST_WAIT)
                fewerWanted = true
                nextTrial = now + FIRST_WAIT
                settledRate = rate
                tryHalf(now)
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

        block(target, now, if (gain < COLLAPSE) LONGEST_WAIT else 0L)

        rejected = target
        rejectedRate = rate

        // Otherwise the extra ones just finish their ranges.
        if (gain < HARMFUL && more) {
            harmful = target - steppedFrom
            // Not only by chance.
            if (gain < -doubt || doubt <= STEADY) {
                pause = maxOf(pause, HARMFUL_PAUSE)
            }
            fewerWanted = gain < HARMFUL - doubt || doubt > STEADY &&
                average(target / 4) == 0.0
        }

        target = steppedFrom
        rollbacks++
        if (gain < USELESS) useless = true
        if (more) failedSteps++ else fewerWanted = false

        if (more && baseline < SLOW) {
            // On a slow line the data of every connection that ends is
            // lost, and it takes seconds until the line is free again.
            pause = maxOf(pause, SLOW_PAUSE)
        }

        // One or two are rarely the best for long.
        if (steppedFrom < FEW && baseline >= SLOW && !proven(target)) {
            pause = minOf(pause, SLOW_PAUSE)
        }

        nextTrial = maxOf(now + pause, if (more) 0L else nextTrial)
        settle(now)
    }

    /** The gain that [count] connections must bring. */
    private fun worthwhile(count: Int, doubt: Double): Double =
        maxOf(
            if (count > USUAL) WORTHWHILE_ABOVE_USUAL else WORTHWHILE,
            minOf(WORTHWHILE + (doubt - STEADY) * CERTAINTY, MOST_NEEDED)
        )

    /** [count] lost. Each time it waits longer for its next chance. */
    private fun block(count: Int, now: Long, least: Long) {

        val entry = waiting.getOrPut(count) { LongArray(2) }

        entry[1] = (entry[1] * 2).coerceIn(
            maxOf(FIRST_WAIT, least), LONGEST_WAIT
        )
        entry[0] = now + entry[1]
    }

    private fun waits(count: Int, now: Long): Boolean =
        waiting[count].let { it != null && it[0] > now }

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

        // On an uneven line the speed after a trial needs a longer look.
        if (
            rejected > 0 && now - measuredSince < MEASURE * 2 &&
            doubt(rates) > STEADY
        ) return

        val rate = median(rates)

        if (rejected > 0) {

            val higher = rejected
            val between = (baseline + rate) / 2.0

            rejected = 0

            val doubt = kotlin.math.hypot(baselineDoubt, doubt(rates))

            val needed = worthwhile(higher, doubt)

            // It only looked useless because the network became
            // slower during the trial.
            if (
                higher in target + 1..allowed(now) &&
                rejectedRate / between - 1.0 >= needed
            ) {
                waiting.remove(higher)
                fewerWanted = false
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

        if (!worthTesting) {
            fewerWanted = false
        } else {
            if (returnToBest(rate, now)) return

            // Right after a useless trial another one waits as well. With
            // few connections it does not, one can be much better there.
            val may = !useless || target <= FEW || now >= nextTrial

            if (fewerWanted && may && tryHalf(now)) return
        }

        // Another speed may need another number of connections.
        if (
            settledRate > 0.0 && rates.size >= SHIFT_WINDOWS &&
            (
                rate > settledRate * 1.3 ||
                    rate < settledRate * 0.7
                )
        ) {

            val faster = rate > settledRate

            // Almost another network: old comparisons do not count.
            val another = rate > settledRate * MUCH_FASTER &&
                rate > average(target) * MUCH_FASTER

            if (faster) {
                // It can carry counts that lost before.
                waiting.keys.removeAll { it > target }
            } else if (target < FEW && !proven(target)) {
                // One lost packet slows down half of the download.
                // With more connections it matters less.
                waiting.keys.removeAll { it in target + 1..FEW }
                failedSteps = 0
            }

            if (another) {
                failedSteps = 0
                totals.clear()
            }

            settledRate = rate
            if (another || !proven(target) || rate > average(target) * 1.4) {
                pause = FIRST_PAUSE
                nextTrial = minOf(
                    nextTrial,
                    if (another || target < FEW) now else now + FIRST_PAUSE / 2
                )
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
        val known = measured()

        val current = known.firstOrNull { it.workers == target }
            ?: return

        val better = known
            .filter { it.workers < target && !waits(it.workers, now) }
            .maxByOrNull { it.bytesPerSecond }
            ?.takeIf {
                it.bytesPerSecond > maxOf(
                    current.bytesPerSecond, rate
                ) * 1.05
            }
            ?: return
        nextCheck = now + checkPause
        checkPause = minOf(checkPause * 2, LONGEST_LIMIT_PAUSE * 2)

        attempt(better.workers, now)
    }

    /** Uses [count] from now on, and judges it after a few seconds. */
    private fun attempt(count: Int, now: Long) {

        before = target
        baseline = median(rates)
        baselineDoubt = doubt(rates)
        trialStarted = now
        harmful = maxOf(target - count, 0)

        if (count > target) {
            increasedAt = now
            increasedFrom = target
        }

        change(count, now)
    }

    /**
     * After a drop: another count was much faster within the last
     * minute. It is not certain that it still is, so it is a trial.
     */
    private fun returnToBest(rate: Double, now: Long): Boolean {

        val best = recent
            .filter { it.workers != target }
            .groupBy { it.workers }
            .filterKeys { it <= allowed(now) && !waits(it, now) }
            .filterValues { list ->
                list.sumOf { it.seconds } >= RECENT_SECONDS
            }
            .mapValues { (_, list) ->
                list.sumOf { it.rate * it.seconds } /
                    list.sumOf { it.seconds }
            }
            .maxByOrNull { it.value }
            ?: return false

        if (best.value < rate * MUCH_BETTER) return false

        // This count was as fast itself, so it is not the reason.
        if (
            recent.filter { it.workers == target }
                .windowed(3)
                .any { list -> list.all { it.rate > best.value * 0.75 } }
        ) return false

        attempt(best.key, now)
        return true
    }

    /** Tries half as many connections. */
    private fun tryHalf(now: Long): Boolean {

        fewerWanted = false

        val half = target / 2

        if (half < 1 || waits(half, now) || rates.size < 3) return false

        attempt(half, now)
        return true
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
        }.coerceAtMost(allowed)

        val possible = when {

            !waits(next, now) -> next

            // From one or two there is nothing in between, so without
            // this a single bad moment would keep it there for minutes.
            target < FEW -> minOf(FEW, allowed).takeIf {
                it > target && !waits(it, now) && !proven(target)
            } ?: return

            // In between, if that has not lost as well.
            else -> (target + (target + 1) / 2).takeIf {
                it < next && !waits(it, now) && target >= FEW
            } ?: return
        }

        attempt(possible, now)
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

    /**
     * The speed collapsed. If connections were added just before, they
     * are taken back and not tried again for minutes. Returns how many
     * connections have to end now.
     */
    fun collapsed(now: Long): Int {

        val from = when {
            before in 1 until target -> before
            increasedAt != Long.MIN_VALUE &&
                now - increasedAt < BLAMED -> increasedFrom
            else -> 0
        }

        increasedAt = Long.MIN_VALUE

        if (chosen != null || from !in 1 until target) return 0

        val ended = target - from

        block(target, now, LONGEST_WAIT)
        before = 0
        rejected = 0
        target = from
        rollbacks++
        settle(now)

        return ended
    }

    /** A pause or outage says nothing about speed. */
    fun restart(now: Long) {

        // A running trial cannot be judged any more. The higher count
        // stays, because more connections are rarely harmful.
        if (before > target) target = before
        before = 0
        rejected = 0
        rates.clear()
        measureFrom = now
        nextTrial = minOf(nextTrial, now)
    }

    /**
     * After a pause. Very many connections that all start at once
     * can disturb each other on a weak network.
     */
    fun resumed(now: Long) {

        restart(now)

        if (chosen == null && target > USUAL) target = USUAL

        // The connections are opened again.
        settle(now)
    }

    /**
     * Another network: nothing that was learned here applies. The
     * search begins with [start] connections.
     */
    fun networkChanged(now: Long, start: Int = target) {
        restart(now)
        if (chosen == null) target = start.coerceIn(1, automatic)
        settle(now)
        recent.clear()
        waiting.clear()
        fewerWanted = false
        useless = false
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

        private const val FEW = 4
        private const val MUCH_FASTER = 2.0

        // Bytes per second.
        private const val SLOW = 5_000_000.0

        private const val SECOND = 1_000_000_000L
        private const val SLOW_PAUSE = 45L * SECOND
        private const val LONGEST_PAUSE_ABOVE_USUAL = 240L * SECOND
        private const val KEPT_WINDOWS = 14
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

        // Gains above what was needed that chance rarely brings, and
        // those that are none.
        private const val CONVINCING = 0.15
        private const val USELESS = 0.05

        // Above this a difference can be chance, see [doubt].
        private const val STEADY = 0.12
        private const val CERTAINTY = 3.0

        // Twice as many connections cannot bring much more than that.
        private const val MOST_NEEDED = 0.6

        private const val HARMFUL = -0.08
        private const val COLLAPSE = -0.4
        private const val HARMFUL_PAUSE = 120L * SECOND

        private const val BLAMED = 25L * SECOND
        private const val RECENT = 75L * SECOND
        private const val RECENT_SECONDS = 2.9
        private const val MUCH_BETTER = 1.35
        private const val FIRST_WAIT = 60L * SECOND
        private const val LONGEST_WAIT = 240L * SECOND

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

        /**
         * How far the average of [values] can be off by chance,
         * relative to it. Neighboring seconds are similar, so they
         * say less than independent values would.
         */
        private fun doubt(values: Collection<Double>): Double {

            if (values.size < 2) return 0.0

            val mean = values.average()

            if (mean <= 0.0) return 0.0

            val variance = values.sumOf { (it - mean) * (it - mean) } /
                (values.size - 1)

            return kotlin.math.sqrt(variance / values.size) / mean * 1.3
        }

        /** Typical distance from the median, relative to it. */
        private fun spread(values: Collection<Double>): Double {
            val middle = median(values)
            return median(values.map { kotlin.math.abs(it - middle) }) /
                middle
        }
    }
}

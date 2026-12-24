package com.flux.engine

/**
 * Finds out whether a second network really helps.
 *
 * Two networks are not always faster: both can lead to the same internet
 * connection, or the second one is so slow that it only costs mobile
 * data. So the second network rests for a few seconds now and then. If
 * both together are not clearly faster, it stays off for some minutes.
 *
 * The normal network can also be the slow one, for example a Wi-Fi
 * with hardly any signal. Then the two change places.
 *
 * Not thread-safe. One timer calls it about twice a second.
 */
class FluxBothNetworks {

    enum class Action { NONE, REST, CONTINUE, SWAP }

    private enum class State {
        // No second network.
        OFF,

        // It opens its connections, or runs without a check.
        RUNNING,

        // For the comparison only.
        ALONE,
        AGAIN,

        // It did not help.
        STOPPED
    }

    private class Moment(val at: Long, val total: Long, val second: Long)

    private val moments = ArrayDeque<Moment>()

    private var state = State.OFF
    private var since = 0L
    private var checkAt = 0L
    private var swapAt = Long.MIN_VALUE
    private var stops = 0

    private var together = 0.0
    private var alone = 0.0
    private var share = 0.0
    private var confirmed = false

    /** Told what happened, for the speed log. */
    var onEvent: ((String) -> Unit)? = null

    /** True while other experiments would disturb the comparison. */
    val measuring: Boolean
        get() = state == State.ALONE || state == State.AGAIN

    /** After a pause or a change of one of the networks. */
    fun reset() {
        state = State.OFF
        moments.clear()
        stops = 0
        confirmed = false
    }

    /**
     * [total] and [second] are bytes since the start, [second] only
     * those of the second network. [usable] means that it exists.
     */
    fun inspect(
        now: Long,
        total: Long,
        second: Long,
        usable: Boolean,
        limited: Boolean,
        bytesLeft: Long
    ): Action {

        if (!usable) {
            state = State.OFF
            moments.clear()
            return Action.NONE
        }

        // The phone was asleep.
        if (moments.isNotEmpty() && now - moments.last().at > GAP) {
            moments.clear()
            since = now
        }

        moments.addLast(Moment(now, total, second))

        while (now - moments.first().at > MEMORY) moments.removeFirst()

        return when (state) {

            State.OFF -> {
                enter(State.RUNNING, now)
                checkAt = now + FIRST_CHECK
                Action.NONE
            }

            State.RUNNING -> run(now, second, limited, bytesLeft)

            State.ALONE -> {
                if (now - since < SETTLE + WINDOW) return Action.NONE
                alone = rate(now, WINDOW) { it.total }
                enter(State.AGAIN, now)
                Action.CONTINUE
            }

            State.AGAIN -> {
                if (now - since < SETTLE_AGAIN + WINDOW) {
                    return Action.NONE
                }
                val both = (
                    together + rate(now, WINDOW) { it.total }
                    ) / 2.0
                judge(both, now)
            }

            State.STOPPED -> {
                if (now < checkAt) return Action.NONE
                enter(State.RUNNING, now)
                checkAt = now + FIRST_CHECK
                Action.CONTINUE
            }
        }
    }

    private fun run(
        now: Long,
        second: Long,
        limited: Boolean,
        bytesLeft: Long
    ): Action {

        val both = rate(now, WINDOW) { it.total }

        if (
            limited || now - since < WINDOW * 2 ||
            // Not worth it any more.
            bytesLeft < both * LEAST_SECONDS
        ) return Action.NONE

        val here = rate(now, WINDOW * 2) { it.total - it.second }
        val there = rate(now, WINDOW * 2) { it.second }

        if (
            there > here * MUCH_FASTER && there > WORTH_A_SWAP &&
            (swapAt == Long.MIN_VALUE || now - swapAt > SWAP_PAUSE)
        ) {
            swapAt = now
            enter(State.RUNNING, now)
            checkAt = now + FIRST_CHECK
            onEvent?.invoke("the second network is much faster, they swap")
            return Action.SWAP
        }

        if (now < checkAt || second <= 0L) return Action.NONE

        together = both
        share = if (both > 0.0) {
            rate(now, WINDOW) { it.second } / both
        } else {
            0.0
        }
        enter(State.ALONE, now)

        return Action.REST
    }

    private fun judge(both: Double, now: Long): Action {

        // More than its own data cannot come from the second network.
        // Whatever is above that was chance.
        val gain = minOf(
            if (alone > 0.0) both / alone - 1.0 else 1.0,
            if (share < 1.0) share / (1.0 - share) else 1.0
        )
        val percent = Math.round(gain * 100.0)

        if (gain >= WORTHWHILE) {
            stops = 0
            enter(State.RUNNING, now)
            // A small gain can be chance as well.
            checkAt = now + if (gain < SURE && !confirmed) {
                CONFIRM
            } else {
                NEXT_CHECK
            }
            confirmed = true
            onEvent?.invoke("both networks together: $percent% faster")
            return Action.NONE
        }

        confirmed = false
        enter(State.STOPPED, now)
        checkAt = now + if (stops++ == 0) FIRST_STOP else NEXT_CHECK
        onEvent?.invoke("the second network does not help, it stops")

        return Action.REST
    }

    private fun enter(next: State, now: Long) {
        state = next
        since = now
    }

    private fun rate(now: Long, length: Long, of: (Moment) -> Long): Double {

        val first = moments.lastOrNull { it.at <= now - length }
            ?: moments.first()
        val last = moments.last()
        val seconds = (last.at - first.at) / 1e9

        return if (seconds <= 0.0) {
            0.0
        } else {
            (of(last) - of(first)) / seconds
        }
    }

    private companion object {

        const val SECOND = 1_000_000_000L
        const val MEMORY = 20L * SECOND
        const val GAP = 3L * SECOND
        const val WINDOW = 5L * SECOND

        const val FIRST_CHECK = 15L * SECOND
        const val NEXT_CHECK = 300L * SECOND
        const val FIRST_STOP = 120L * SECOND
        const val SETTLE = SECOND
        const val SETTLE_AGAIN = 3L * SECOND

        const val WORTHWHILE = 0.05
        const val SURE = 0.3
        const val CONFIRM = 60L * SECOND
        const val LEAST_SECONDS = 40.0

        const val MUCH_FASTER = 2.0
        const val WORTH_A_SWAP = 500_000.0
        const val SWAP_PAUSE = 120L * SECOND
    }
}

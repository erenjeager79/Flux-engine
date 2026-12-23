package com.flux.engine

/**
 * Decides when a download may keep the phone awake, and when a sleeping
 * phone should wake up and try again.
 *
 * Locks are held only while data arrives, the finished file is being
 * checked, or a retry is due soon. During a pause they are released.
 * During a long outage too, but then an alarm repeats the attempt: a
 * weak mobile signal can return without any message from Android.
 */
class FluxHostPolicy(
    private val patienceMs: Long = 300_000L
) {

    enum class State { ACTIVE, PAUSED, WAITING, PUBLISHING }

    data class Decision(
        val state: State,
        val awake: Boolean,
        // The phone may sleep, but should try again after this time.
        val wakeInMs: Long? = null
    )

    private var bytes = -1L
    private var lastProgress = 0L
    private var idle = false

    // Attempts by alarm since data arrived last.
    private var wakes = 0
    private var allowance = patienceMs

    @Synchronized
    fun decide(
        nowMs: Long,
        downloaded: Long,
        paused: Boolean,
        networkHeld: Boolean,
        publishing: Boolean
    ): Decision {

        val waiting = paused || networkHeld
        val progress = downloaded != bytes

        // The phone may have slept since the last call, so the end of
        // a pause also starts a new allowance.
        if (progress || waiting || idle) {
            bytes = downloaded
            lastProgress = nowMs
        }

        if (progress || paused) {
            wakes = 0
            allowance = patienceMs
        }

        idle = waiting

        return when {

            publishing -> Decision(State.PUBLISHING, true)

            paused -> Decision(State.PAUSED, false)

            networkHeld -> Decision(State.WAITING, false, pause())

            else -> {

                val quiet = nowMs - lastProgress
                val awake = quiet < allowance

                Decision(
                    if (quiet >= STALLED_MS) {
                        State.WAITING
                    } else {
                        State.ACTIVE
                    },
                    awake,
                    if (awake) null else pause()
                )
            }
        }
    }

    /** The alarm has come: a short time to try again. */
    @Synchronized
    fun woke(nowMs: Long) {
        wakes++
        allowance = WAKE_MS
        lastProgress = nowMs
    }

    // One minute at first, up to ten minutes in a very long outage.
    private fun pause(): Long =
        minOf(FIRST_WAKE_MS * maxOf(1, wakes), LAST_WAKE_MS)

    private companion object {
        const val STALLED_MS = 20_000L

        // Long enough for a dead connection to end and a new one.
        const val WAKE_MS = 60_000L
        const val FIRST_WAKE_MS = 60_000L
        const val LAST_WAKE_MS = 600_000L
    }
}

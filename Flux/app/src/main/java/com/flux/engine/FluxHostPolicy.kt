package com.flux.engine

/**
 * Decides when a download may keep the phone awake.
 *
 * Locks are held only while data arrives, the finished file is being
 * checked, or a retry is due soon. During a pause or a long outage
 * they are released, and Android's network callback continues the
 * download instead.
 */
class FluxHostPolicy(
    private val patienceMs: Long = 120_000L
) {

    enum class State { ACTIVE, PAUSED, WAITING, PUBLISHING }

    data class Decision(
        val state: State,
        val awake: Boolean
    )

    private var bytes = -1L
    private var lastProgress = 0L
    private var idle = false

    fun decide(
        nowMs: Long,
        downloaded: Long,
        paused: Boolean,
        networkHeld: Boolean,
        publishing: Boolean
    ): Decision {

        val waiting = paused || networkHeld

        // The phone may have slept since the last call, so the end of
        // a pause also starts a new allowance.
        if (downloaded != bytes || waiting || idle) {
            bytes = downloaded
            lastProgress = nowMs
        }

        idle = waiting

        return when {

            publishing -> Decision(State.PUBLISHING, true)

            paused -> Decision(State.PAUSED, false)

            networkHeld -> Decision(State.WAITING, false)

            else -> {

                val quiet = nowMs - lastProgress

                Decision(
                    if (quiet >= STALLED_MS) {
                        State.WAITING
                    } else {
                        State.ACTIVE
                    },
                    quiet < patienceMs
                )
            }
        }
    }

    private companion object {
        const val STALLED_MS = 20_000L
    }
}

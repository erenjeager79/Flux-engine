package com.flux.engine

import com.flux.engine.FluxHostPolicy.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Uses a fake clock, so hours pass in milliseconds. */
class FluxHostPolicyTest {

    private val hour = 3_600_000L

    @Test
    fun aSlowDownloadIsStillReportedAfterTenHours() {

        val policy = FluxHostPolicy()
        val throttle = FluxNotificationThrottle()

        val total = 50_000_000_000L
        val perPoll = total / (10 * hour / 500L)

        var now = 0L
        var bytes = 0L
        var lastPost = 0L
        var posts = 0

        while (now < 10 * hour) {

            now += 500L
            bytes += perPoll

            val decision =
                policy.decide(now, bytes, false, false, false)

            assertTrue(decision.awake)
            assertEquals(State.ACTIVE, decision.state)

            val shown = FluxNotificationPolicy.render(
                "file.bin", "DOWNLOADING", bytes, total
            )

            if (throttle.shouldPost(now, shown.progressPercent)) {
                posts++
                lastPost = now
            }
        }

        assertTrue(posts in 99..101)
        assertTrue(lastPost > 9 * hour)
    }

    @Test
    fun locksAreNotHeldDuringAPauseOrWithoutNetwork() {

        val policy = FluxHostPolicy()

        assertTrue(policy.decide(0, 5, false, false, false).awake)

        val paused = policy.decide(500, 5, true, false, false)

        assertFalse(paused.awake)
        assertEquals(State.PAUSED, paused.state)

        val offline = policy.decide(1000, 5, false, true, false)

        assertFalse(offline.awake)
        assertEquals(State.WAITING, offline.state)

        // Back online: awake at once, with a fresh allowance.
        assertTrue(
            policy.decide(hour, 5, false, false, false).awake
        )
    }

    @Test
    fun locksAreReleasedWhenNothingArrivesForLong() {

        val policy = FluxHostPolicy()

        policy.decide(0, 5, false, false, false)

        val short = policy.decide(60_000, 5, false, false, false)

        assertTrue(short.awake)
        assertEquals(State.WAITING, short.state)

        assertFalse(
            policy.decide(121_000, 5, false, false, false).awake
        )

        assertTrue(
            policy.decide(130_000, 6, false, false, false).awake
        )
    }

    @Test
    fun checkingALargeFileKeepsThePhoneAwake() {

        val policy = FluxHostPolicy()

        policy.decide(0, 5, false, false, false)

        val checking = policy.decide(hour, 5, false, false, true)

        assertTrue(checking.awake)
        assertEquals(State.PUBLISHING, checking.state)
    }
}

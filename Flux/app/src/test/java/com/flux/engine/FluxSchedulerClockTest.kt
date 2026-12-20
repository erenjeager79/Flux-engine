package com.flux.engine

import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FluxSchedulerClockTest {

    private companion object {
        const val MIB = 1024L * 1024L
        const val SECOND = 1_000_000_000L
    }

    private class Fixture(
        adaptive: Boolean = true,
        initial: Int = 4,
        maximum: Int = 8
    ) {

        val clock = AtomicLong(0L)

        val scheduler = FluxScheduler(
            0L,
            256L * MIB,
            initial,
            maximum,
            adaptive,
            clock::get
        )

        val lease = requireNotNull(
            scheduler.acquire(0)
        )

        private var total = 0L

        fun advance(
            seconds: Long,
            bytes: Int
        ) {
            clock.addAndGet(seconds * SECOND)

            val reservation =
                scheduler.reserve(lease, bytes)

            check(reservation.second == bytes)

            total += bytes.toLong()

            scheduler.committed(
                lease,
                bytes,
                total
            )
        }
    }

    @Test
    fun productionConstructorRemainsCompatible() {

        val scheduler = FluxScheduler(
            0L,
            256L * MIB,
            4,
            8,
            true
        )

        assertEquals(
            4,
            scheduler.workerTarget()
        )

        assertEquals(
            4,
            scheduler.peakTarget()
        )

        scheduler.stop()
    }

    @Test
    fun unchangedTimeCannotTriggerScaling() {

        val f = Fixture()

        repeat(20) {
            f.advance(0L, 1024)
        }

        assertEquals(
            4,
            f.scheduler.workerTarget()
        )

        assertEquals(
            0,
            f.scheduler.rollbacks()
        )
    }

    @Test
    fun firstTwoWindowsDoNotScale() {

        val f = Fixture()

        f.advance(3L, 256 * 1024)
        f.advance(3L, 256 * 1024)

        assertEquals(
            4,
            f.scheduler.workerTarget()
        )

        assertEquals(
            4,
            f.scheduler.peakTarget()
        )
    }

    @Test
    fun stableThirdWindowStartsTrial() {

        val f = Fixture()

        repeat(3) {
            f.advance(3L, 256 * 1024)
        }

        assertEquals(
            5,
            f.scheduler.workerTarget()
        )

        assertEquals(
            5,
            f.scheduler.peakTarget()
        )

        assertEquals(
            0,
            f.scheduler.rollbacks()
        )
    }

    @Test
    fun ineffectiveTrialRollsBack() {

        val f = Fixture()

        repeat(3) {
            f.advance(3L, 256 * 1024)
        }

        assertEquals(
            5,
            f.scheduler.workerTarget()
        )

        f.advance(3L, 256 * 1024)

        assertEquals(
            4,
            f.scheduler.workerTarget()
        )

        assertEquals(
            1,
            f.scheduler.rollbacks()
        )

        assertEquals(
            5,
            f.scheduler.peakTarget()
        )
    }

    @Test
    fun productiveTrialKeepsNewTarget() {

        val f = Fixture()

        repeat(3) {
            f.advance(3L, 256 * 1024)
        }

        f.advance(3L, 512 * 1024)

        assertEquals(
            5,
            f.scheduler.workerTarget()
        )

        assertEquals(
            0,
            f.scheduler.rollbacks()
        )
    }

    @Test
    fun manualWorkersRemainFixed() {

        val f = Fixture(
            adaptive = false
        )

        repeat(8) {
            f.advance(3L, 128 * 1024)
        }

        f.scheduler.individualFailure()

        assertEquals(
            4,
            f.scheduler.workerTarget()
        )

        assertEquals(
            0,
            f.scheduler.rollbacks()
        )
    }

    @Test
    fun individualFailureRespectsCooldown() {

        val f = Fixture()

        f.scheduler.individualFailure()

        assertEquals(
            3,
            f.scheduler.workerTarget()
        )

        f.scheduler.individualFailure()

        assertEquals(
            3,
            f.scheduler.workerTarget()
        )

        f.clock.addAndGet(
            6L * SECOND
        )

        f.scheduler.individualFailure()

        assertEquals(
            2,
            f.scheduler.workerTarget()
        )
    }

    @Test
    fun workerRateUsesInjectedClock() {

        val f = Fixture()

        f.advance(
            1L,
            128 * 1024
        )

        assertEquals(
            131072.0,
            f.lease.rate,
            0.001
        )

        assertTrue(
            f.lease.rate > 0.0
        )
    }

    @Test
    fun adaptiveTargetCannotExceedMaximum() {

        val f = Fixture(
            initial = 4,
            maximum = 4
        )

        repeat(6) {
            f.advance(3L, 128 * 1024)
        }

        assertEquals(
            4,
            f.scheduler.workerTarget()
        )

        assertEquals(
            4,
            f.scheduler.peakTarget()
        )
    }
}

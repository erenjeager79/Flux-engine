package com.flux.engine

import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Test

class FluxBackoffTrialTest {

    private companion object {
        const val MIB = 1024L * 1024L
        const val SECOND = 1_000_000_000L
    }

    @Test
    fun serverBackoffMustInvalidateActiveTrial() {

        val clock = AtomicLong(0L)

        val scheduler = FluxScheduler(
            0L,
            512L * MIB,
            8,
            16,
            true,
            clock::get
        )

        val lease = requireNotNull(
            scheduler.acquire(0)
        )

        var total = 0L

        fun commitWindow(
            seconds: Long,
            bytes: Int
        ) {

            clock.addAndGet(
                seconds * SECOND
            )

            val reservation =
                scheduler.reserve(
                    lease,
                    bytes
                )

            assertEquals(
                bytes,
                reservation.second
            )

            total += bytes.toLong()

            scheduler.committed(
                lease,
                bytes,
                total
            )
        }

        try {

            assertEquals(
                "Initial target",
                8,
                scheduler.workerTarget()
            )

            repeat(3) {
                commitWindow(
                    3L,
                    256 * 1024
                )
            }

            assertEquals(
                "Expected active 8-to-9 trial",
                9,
                scheduler.workerTarget()
            )

            scheduler.backoff(1000L)

            assertEquals(
                "Server backoff must halve target",
                4,
                scheduler.workerTarget()
            )

            commitWindow(
                3L,
                256 * 1024
            )

            assertEquals(
                "Obsolete trial must not restore " +
                    "pre-backoff concurrency",
                4,
                scheduler.workerTarget()
            )

            assertEquals(
                "Abandoned trial is not a " +
                    "performance rollback",
                0,
                scheduler.rollbacks()
            )

            assertEquals(
                "Historical peak remains valid",
                9,
                scheduler.peakTarget()
            )

        } finally {

            scheduler.stop()
        }
    }
}

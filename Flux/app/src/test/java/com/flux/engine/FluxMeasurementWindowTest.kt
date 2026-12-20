package com.flux.engine

import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Test

class FluxMeasurementWindowTest {

    private companion object {

        const val MIB = 1024L * 1024L

        const val SECOND = 1_000_000_000L

        const val SAMPLE = 128 * 1024
    }

    private class Fixture(
        start: Long = 0L,
        initial: Int = 4,
        maximum: Int = 16,
        adaptive: Boolean = true
    ) {

        val clock = AtomicLong(0L)

        val scheduler = FluxScheduler(
            start,
            512L * MIB,
            initial,
            maximum,
            adaptive,
            clock::get
        )

        val lease = requireNotNull(
            scheduler.acquire(0)
        )

        private var total = start

        fun tick(seconds: Long) {

            clock.addAndGet(
                seconds * SECOND
            )
        }

        fun commit(
            seconds: Long,
            bytes: Int = SAMPLE
        ) {

            tick(seconds)

            val reservation = scheduler.reserve(
                lease,
                bytes
            )

            check(reservation.second == bytes)

            total += bytes.toLong()

            scheduler.committed(
                lease,
                bytes,
                total
            )
        }

        fun close() {
            scheduler.stop()
        }
    }

    @Test
    fun probeBytesDoNotInflateFirstMeasurement() {

        val f = Fixture(
            start = 256L * 1024L
        )

        try {

            repeat(3) {
                f.commit(3L)
            }

            assertEquals(
                "Probe bytes distorted adaptive rate",
                5,
                f.scheduler.workerTarget()
            )

        } finally {
            f.close()
        }
    }

    @Test
    fun largeInitialOffsetDoesNotDistortMeasurement() {

        val f = Fixture(
            start = 8L * MIB
        )

        try {

            repeat(3) {
                f.commit(3L)
            }

            assertEquals(
                5,
                f.scheduler.workerTarget()
            )

        } finally {
            f.close()
        }
    }

    @Test
    fun partialWindowBeforeBackoffIsDiscarded() {

        val f = Fixture(initial = 8)

        try {

            f.commit(
                1L,
                1024 * 1024
            )

            f.scheduler.backoff(1000L)

            assertEquals(
                4,
                f.scheduler.workerTarget()
            )

            f.tick(1L)

            repeat(3) {
                f.commit(3L)
            }

            assertEquals(
                "Old partial bytes contaminated sampling",
                5,
                f.scheduler.workerTarget()
            )

        } finally {
            f.close()
        }
    }

    @Test
    fun backoffClearsPreviousRateHistory() {

        val f = Fixture(initial = 8)

        try {

            f.commit(
                3L,
                1024 * 1024
            )

            f.scheduler.backoff(1000L)

            f.tick(1L)

            f.commit(3L)

            assertEquals(
                "Old throughput caused a second reduction",
                4,
                f.scheduler.workerTarget()
            )

        } finally {
            f.close()
        }
    }

    @Test
    fun retryDelayDoesNotPolluteActiveRate() {

        val f = Fixture(initial = 8)

        try {

            f.scheduler.backoff(20_000L)

            f.tick(20L)

            repeat(3) {
                f.commit(3L)
            }

            assertEquals(
                "Retry delay distorted adaptive rate",
                5,
                f.scheduler.workerTarget()
            )

        } finally {
            f.close()
        }
    }

    @Test
    fun inFlightBackoffProgressIsNotSampled() {

        val f = Fixture(initial = 8)

        try {

            f.scheduler.backoff(10_000L)

            f.commit(
                2L,
                512 * 1024
            )

            f.commit(
                2L,
                512 * 1024
            )

            assertEquals(
                4,
                f.scheduler.workerTarget()
            )

            f.tick(6L)

            repeat(3) {
                f.commit(3L)
            }

            assertEquals(
                5,
                f.scheduler.workerTarget()
            )

        } finally {
            f.close()
        }
    }

    @Test
    fun reorderedWorkerSnapshotsCannotCorruptRate() {

        val f = Fixture()

        try {

            val second = requireNotNull(
                f.scheduler.acquire(1)
            )

            val bytes = SAMPLE

            fun commitOn(
                lease: FluxLease,
                snapshot: Long
            ) {

                val reservation =
                    f.scheduler.reserve(
                        lease,
                        bytes
                    )

                check(
                    reservation.second == bytes
                )

                f.scheduler.committed(
                    lease,
                    bytes,
                    snapshot
                )
            }

            // Two workers report their committed
            // increments in reversed snapshot order.
            f.tick(1L)
            commitOn(second, 2L * bytes)

            f.tick(2L)
            commitOn(f.lease, 1L * bytes)

            // Normal ordering resumes.
            f.tick(1L)
            commitOn(f.lease, 3L * bytes)

            f.tick(2L)
            commitOn(second, 4L * bytes)

            f.tick(1L)
            commitOn(f.lease, 5L * bytes)

            f.tick(2L)
            commitOn(second, 6L * bytes)

            assertEquals(
                "Global snapshot ordering distorted rate",
                5,
                f.scheduler.workerTarget()
            )

        } finally {
            f.close()
        }
    }

    @Test
    fun repeatedBackoffKeepsLongestDeadline() {

        val f = Fixture(initial = 8)

        try {

            f.scheduler.backoff(15_000L)

            f.tick(1L)

            f.scheduler.backoff(1000L)

            repeat(3) {
                f.commit(3L)
            }

            assertEquals(
                "Original retry deadline was shortened",
                2,
                f.scheduler.workerTarget()
            )

            f.tick(5L)

            repeat(3) {
                f.commit(3L)
            }

            assertEquals(
                3,
                f.scheduler.workerTarget()
            )

        } finally {
            f.close()
        }
    }

    @Test
    fun completedBackoffCannotRestoreObsoleteTrial() {

        val f = Fixture(initial = 8)

        try {

            repeat(3) {
                f.commit(3L)
            }

            assertEquals(
                9,
                f.scheduler.workerTarget()
            )

            f.scheduler.backoff(1000L)

            f.tick(1L)

            f.commit(3L)

            assertEquals(
                4,
                f.scheduler.workerTarget()
            )

            assertEquals(
                0,
                f.scheduler.rollbacks()
            )

        } finally {
            f.close()
        }
    }

    @Test
    fun manualConcurrencyRemainsUnchanged() {

        val f = Fixture(
            initial = 8,
            adaptive = false
        )

        try {

            f.scheduler.backoff(2000L)

            f.tick(2L)

            repeat(6) {
                f.commit(3L)
            }

            assertEquals(
                8,
                f.scheduler.workerTarget()
            )

            assertEquals(
                0,
                f.scheduler.rollbacks()
            )

        } finally {
            f.close()
        }
    }
}

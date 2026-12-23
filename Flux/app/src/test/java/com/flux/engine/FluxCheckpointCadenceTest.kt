package com.flux.engine

import com.flux.engine.persistence.FluxCheckpointCadence
import com.flux.engine.persistence.FluxCheckpointCadenceConfig
import kotlin.random.Random
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F4.3 cadence policy (P13 SS09): byte/time triggers, invalid
 * inputs never checkpoint, and the worst-case loss bound
 * (bytes since checkpoint stays below the byte interval
 * unless time forces the checkpoint) holds over randomized
 * write sequences.
 */
class FluxCheckpointCadenceTest {

    private val config = FluxCheckpointCadenceConfig(
        byteInterval = 16L * 1024 * 1024,
        timeIntervalMs = 2_000L
    )

    @Test
    fun byteThresholdTriggers() {
        assertFalse(
            FluxCheckpointCadence.shouldCheckpoint(
                config.byteInterval - 1L, 0L, config
            )
        )
        assertTrue(
            FluxCheckpointCadence.shouldCheckpoint(
                config.byteInterval, 0L, config
            )
        )
    }

    @Test
    fun timeThresholdTriggers() {
        assertFalse(
            FluxCheckpointCadence.shouldCheckpoint(
                0L, config.timeIntervalMs - 1L, config
            )
        )
        assertTrue(
            FluxCheckpointCadence.shouldCheckpoint(
                0L, config.timeIntervalMs, config
            )
        )
    }

    @Test
    fun invalidInputsNeverTrigger() {
        assertFalse(
            FluxCheckpointCadence.shouldCheckpoint(
                -1L, Long.MAX_VALUE, config
            )
        )
        assertFalse(
            FluxCheckpointCadence.shouldCheckpoint(
                Long.MAX_VALUE, -1L, config
            )
        )
    }

    @Test
    fun invalidConfigRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            FluxCheckpointCadenceConfig(byteInterval = 0L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            FluxCheckpointCadenceConfig(timeIntervalMs = 0L)
        }
    }

    @Test
    fun worstCaseLossStaysWithinByteInterval() {

        // Simulate chunked writes under the cadence policy:
        // whenever a checkpoint is taken, the bytes since the
        // previous checkpoint never exceed byteInterval + one
        // chunk (the write that crossed the threshold).
        val random = Random(424242)
        var sinceCheckpoint = 0L
        var maxLoss = 0L

        repeat(10_000) {

            val chunk = random.nextLong(1L, 1024L * 1024L)
            sinceCheckpoint += chunk

            if (
                FluxCheckpointCadence.shouldCheckpoint(
                    sinceCheckpoint, 0L, config
                )
            ) {

                maxLoss = maxOf(maxLoss, sinceCheckpoint)
                sinceCheckpoint = 0L
            }
        }

        assertTrue(
            "worst loss $maxLoss exceeds bound",
            maxLoss < config.byteInterval + 1024L * 1024L
        )
    }
}

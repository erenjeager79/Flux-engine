package com.flux.engine.persistence

import androidx.room.withTransaction
import com.flux.engine.FluxCoverage
import com.flux.engine.FluxCoverageInterval

/**
 * F4.3 checkpoint cadence policy (P13 SS09): checkpoint when
 * either the byte interval or the time interval since the
 * last durable checkpoint is reached. Worst-case recoverable
 * loss is therefore bounded by `byteInterval` bytes (plus
 * bytes written inside one time interval at extreme rates):
 * never sync per packet, never sacrifice gigabytes to save
 * one synchronization. Orderly pause/completion always
 * force a final checkpoint regardless of cadence.
 */
data class FluxCheckpointCadenceConfig(
    val byteInterval: Long = 16L * 1024 * 1024,
    val timeIntervalMs: Long = 2_000L
) {
    init {
        require(byteInterval > 0L)
        require(timeIntervalMs > 0L)
    }
}

object FluxCheckpointCadence {

    fun shouldCheckpoint(
        bytesSinceCheckpoint: Long,
        msSinceCheckpoint: Long,
        config: FluxCheckpointCadenceConfig =
            FluxCheckpointCadenceConfig()
    ): Boolean {

        if (bytesSinceCheckpoint < 0L || msSinceCheckpoint < 0L) {
            return false
        }

        return bytesSinceCheckpoint >= config.byteInterval ||
            msSinceCheckpoint >= config.timeIntervalMs
    }
}

/**
 * Crash-consistent checkpoint protocol (P13 SS08):
 *
 * 1. Snapshot validated durable intervals (caller supplies
 *    only successfully-written unique coverage; the service
 *    normalizes overlaps before persisting).
 * 2. fsync storage FIRST via [syncStorage]. If it throws,
 *    the database is never touched — durable coverage can
 *    never run ahead of storage.
 * 3. One Room transaction: generation/state/revision CAS
 *    checkpoint update, range replacement for the
 *    generation, durable-byte total. Any CAS mismatch
 *    aborts the whole transaction unchanged.
 *
 * If the transaction fails after synchronization, the
 * previously durable database state remains authoritative;
 * the extra physically-written bytes are simply downloaded
 * again on recovery.
 */
class FluxCheckpointService(
    private val db: FluxDatabase,
    private val nowMs: () -> Long = {
        System.currentTimeMillis()
    }
) {

    suspend fun checkpoint(
        taskId: String,
        generation: Long,
        expectedRevision: Long,
        expectedState: String,
        intervals: List<FluxCoverageInterval>,
        syncStorage: () -> Unit
    ): Boolean {

        val normalized = FluxCoverage.normalize(intervals)
        val covered = FluxCoverage.coveredBytes(normalized)

        // STEP C before STEP D: durability before metadata.
        syncStorage()

        return db.withTransaction {

            val updated = db.tasks().updateCheckpoint(
                id = taskId,
                generation = generation,
                expectedRevision = expectedRevision,
                newRevision = expectedRevision + 1L,
                expectedState = expectedState,
                bytes = covered,
                now = nowMs()
            )

            if (updated != 1) {
                return@withTransaction false
            }

            db.ranges().deleteGeneration(taskId, generation)
            db.ranges().insertAll(
                normalized.map { interval ->
                    FluxDurableRangeEntity(
                        taskId = taskId,
                        generation = generation,
                        startInclusive = interval.start,
                        endExclusive = interval.endExclusive
                    )
                }
            )

            true
        }
    }
}

package com.flux.engine.persistence

import androidx.room.withTransaction
import com.flux.engine.FluxCoverage
import com.flux.engine.FluxCoverageInterval

/**
 * F4.5 startup reconciliation (P13 SS10–SS12).
 *
 * On startup, persisted execution claims are never trusted
 * blindly:
 * - Interrupted DOWNLOADING/PAUSING tasks reconcile to the
 *   recoverable resting state PAUSED (no executor owns them).
 * - PAUSED tasks are never auto-resumed; CANCELLED/COMPLETED
 *   tasks are never revived.
 * - Missing stage files invalidate claimed coverage.
 * - Short files trim coverage to proven bytes; long or
 *   preallocated files never auto-accept extra bytes —
 *   only persisted durable coverage counts, and resume
 *   continues exact missing gaps only.
 *
 * Storage facts come from the injected [FluxFileProbe] so
 * the policy is testable without a real filesystem.
 */
data class ProbedFile(
    val exists: Boolean,
    val length: Long
)

fun interface FluxFileProbe {

    fun probe(relativePath: String): ProbedFile
}

class FluxStartupReconciliation(
    private val db: FluxDatabase,
    private val probe: FluxFileProbe,
    private val nowMs: () -> Long = {
        System.currentTimeMillis()
    }
) {

    enum class Outcome {
        READY_TO_RESUME,
        RESTART_REQUIRED,
        LEFT_TERMINAL,
        NOT_FOUND
    }

    data class Result(
        val taskId: String,
        val outcome: Outcome,
        val state: String,
        val durableBytes: Long,
        val missing: List<FluxCoverageInterval>
    )

    suspend fun reconcile(taskId: String): Result {

        val task = db.tasks().get(taskId)
            ?: return Result(
                taskId, Outcome.NOT_FOUND, "UNKNOWN", 0L,
                emptyList()
            )

        if (
            task.state == "CANCELLED" ||
            task.state == "COMPLETED"
        ) {

            // Never revive terminal tasks.
            return Result(
                taskId, Outcome.LEFT_TERMINAL, task.state,
                task.durableBytes, emptyList()
            )
        }

        // Interrupted execution owns nothing: reconcile to the
        // recoverable resting state. PAUSED/QUEUED unchanged.
        if (
            task.state == "DOWNLOADING" ||
            task.state == "PAUSING"
        ) {

            db.tasks().transition(
                taskId, task.generation, task.state,
                "PAUSED", nowMs()
            )
        }

        val generation = task.generation
        val stored = db.ranges()
            .forGeneration(taskId, generation)
            .map {
                FluxCoverageInterval(
                    it.startInclusive, it.endExclusive
                )
            }

        val path = task.stageRelativePath
        val facts = if (path != null) {
            probe.probe(path)
        } else {
            ProbedFile(exists = false, length = 0L)
        }

        // Missing (or unaddressable) stage file: claimed
        // coverage is unsupported and must be invalidated.
        if (!facts.exists) {

            if (stored.isNotEmpty()) {

                invalidateCoverage(task)
            }

            return Result(
                taskId,
                if (stored.isNotEmpty()) {
                    Outcome.RESTART_REQUIRED
                } else {
                    Outcome.READY_TO_RESUME
                },
                db.tasks().get(taskId)?.state ?: "PAUSED",
                0L,
                missingFor(task, emptyList())
            )
        }

        // Short file: trim coverage to proven bytes only.
        // Long/preallocated file: extra bytes are NOT
        // accepted; persisted coverage remains authoritative.
        val trimmed = trimTo(stored, facts.length)

        if (trimmed != stored) {

            persistTrimmedCoverage(task, trimmed)
        }

        val durable = FluxCoverage.coveredBytes(trimmed)

        return Result(
            taskId,
            Outcome.READY_TO_RESUME,
            db.tasks().get(taskId)?.state ?: "PAUSED",
            durable,
            missingFor(task, trimmed)
        )
    }

    suspend fun reconcileAll(
        taskIds: List<String>
    ): List<Result> =
        taskIds.map { reconcile(it) }

    private fun trimTo(
        intervals: List<FluxCoverageInterval>,
        fileLength: Long
    ): List<FluxCoverageInterval> {

        if (fileLength <= 0L) return emptyList()

        return intervals.mapNotNull { interval ->

            when {

                interval.start >= fileLength -> null

                interval.endExclusive > fileLength ->
                    FluxCoverageInterval(
                        interval.start, fileLength
                    )

                else -> interval
            }
        }
    }

    private fun missingFor(
        task: FluxTaskEntity,
        durable: List<FluxCoverageInterval>
    ): List<FluxCoverageInterval> {

        val total = task.expectedBytes ?: run {

            val maxEnd = durable.maxOfOrNull { it.endExclusive }
            return FluxCoverage.missing(
                maxEnd ?: 0L, durable
            )
        }

        return FluxCoverage.missing(total, durable)
    }

    private suspend fun persistTrimmedCoverage(
        task: FluxTaskEntity,
        trimmed: List<FluxCoverageInterval>
    ) {

        db.withTransaction {

            val fresh = db.tasks().get(task.id)
                ?: return@withTransaction

            val updated = db.tasks().updateCheckpoint(
                id = task.id,
                generation = fresh.generation,
                expectedRevision = fresh.checkpointRevision,
                newRevision = fresh.checkpointRevision + 1L,
                expectedState = fresh.state,
                bytes = FluxCoverage.coveredBytes(trimmed),
                now = nowMs()
            )

            if (updated == 1) {

                db.ranges().deleteGeneration(
                    task.id, fresh.generation
                )
                db.ranges().insertAll(
                    trimmed.map { interval ->
                        FluxDurableRangeEntity(
                            taskId = task.id,
                            generation = fresh.generation,
                            startInclusive = interval.start,
                            endExclusive = interval.endExclusive
                        )
                    }
                )
            }
        }
    }

    private suspend fun invalidateCoverage(
        task: FluxTaskEntity
    ) = persistTrimmedCoverage(task, emptyList())
}

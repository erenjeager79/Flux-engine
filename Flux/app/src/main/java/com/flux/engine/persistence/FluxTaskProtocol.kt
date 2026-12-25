package com.flux.engine.persistence

import androidx.room.withTransaction
import com.flux.engine.FluxCoverage
import com.flux.engine.FluxCoverageInterval

/**
 * F4.4 pause/cancel/resume protocols with quiescence
 * (P12 SS09–SS11).
 *
 * Invariants enforced here:
 * - PAUSED is never published before quiescence + a proven
 *   durable checkpoint (fsync-then-transaction, F4.3).
 * - Owned files are never deleted while a writer may still
 *   be active: cancellation invalidates the generation,
 *   awaits the caller's quiescence, and only then deletes.
 * - Resume continues exact durable gaps only, under a new
 *   generation that inherits compatible coverage atomically;
 *   unvalidated identity never appends untrusted bytes.
 *
 * Execution-side stopping (engine workers, network calls)
 * is supplied by the caller as the `quiesce` steps; this
 * service owns the durable state machine and ordering.
 */
class FluxTaskProtocol(
    private val db: FluxDatabase,
    private val checkpoints: FluxCheckpointService,
    private val nowMs: () -> Long = {
        System.currentTimeMillis()
    }
) {

    sealed interface PauseResult {

        /** PAUSED published after quiescence + checkpoint. */
        data object Paused : PauseResult

        /** Task was not DOWNLOADING; nothing happened. */
        data object NotActive : PauseResult

        /**
         * Quiescence reached but checkpoint persistence
         * failed: state remains PAUSING (never PAUSED), the
         * last proven durable checkpoint is preserved, and
         * the storage failure is reported for classification.
         */
        data object CheckpointFailed : PauseResult
    }

    sealed interface CancelResult {

        data object Cancelled : CancelResult

        /** Already in a terminal state; nothing happened. */
        data object AlreadyTerminal : CancelResult

        /** Task not found. */
        data object NotFound : CancelResult
    }

    data class ResumePlan(
        val generation: Long,
        val missing: List<FluxCoverageInterval>,
        val durableBytes: Long
    )

    sealed interface ResumeResult {

        data class Resumed(val plan: ResumePlan) : ResumeResult

        /** Task was not PAUSED; nothing happened. */
        data object NotPaused : ResumeResult

        /** Identity could not be established: state rolled
         *  back to PAUSED, no bytes appended. */
        data object IdentityRejected : ResumeResult

        data object NotFound : ResumeResult
    }

    suspend fun pause(
        taskId: String,
        generation: Long,
        quiesce: suspend () -> List<FluxCoverageInterval>,
        syncStorage: () -> Unit
    ): PauseResult {

        val entered = db.tasks().transition(
            taskId, generation, "DOWNLOADING", "PAUSING", nowMs()
        )
        if (entered != 1) return PauseResult.NotActive

        // Stop allocation/retries, join workers, reconcile
        // exact committed intervals (caller's execution side).
        val intervals = quiesce()

        val current = db.tasks().get(taskId)
            ?: return PauseResult.CheckpointFailed

        val persisted = try {

            checkpoints.checkpoint(
                taskId = taskId,
                generation = generation,
                expectedRevision = current.checkpointRevision,
                expectedState = "PAUSING",
                intervals = intervals,
                syncStorage = syncStorage
            )

        } catch (e: kotlinx.coroutines.CancellationException) {

            throw e

        } catch (e: Exception) {

            // Storage OR database failure classified (F8.1
            // review E-1: Room failures are not IOExceptions;
            // either way the transaction rolled back, the
            // last proven checkpoint stands, and the task
            // honestly stays PAUSING — never PAUSED).
            return PauseResult.CheckpointFailed
        }

        if (!persisted) {
            // Never report PAUSED without a proven checkpoint.
            return PauseResult.CheckpointFailed
        }

        val published = db.tasks().transition(
            taskId, generation, "PAUSING", "PAUSED", nowMs()
        )

        return if (published == 1) {
            PauseResult.Paused
        } else {
            PauseResult.CheckpointFailed
        }
    }

    suspend fun cancel(
        taskId: String,
        generation: Long,
        quiesce: suspend () -> Unit,
        deleteOwnedFiles: () -> Unit
    ): CancelResult {

        val existing = db.tasks().get(taskId)
            ?: return CancelResult.NotFound

        if (
            existing.state == "CANCELLED" ||
            existing.state == "COMPLETED"
        ) {
            return CancelResult.AlreadyTerminal
        }

        // Record intent: enter CANCELLING from any live state.
        var entered = 0
        for (state in listOf("DOWNLOADING", "PAUSING", "QUEUED", "PAUSED")) {
            entered = db.tasks().transition(
                taskId, generation, state, "CANCELLING", nowMs()
            )
            if (entered == 1) break
        }
        if (entered != 1) return CancelResult.AlreadyTerminal

        // Invalidate obsolete execution authorization: stale
        // generation checkpoints/writes must fail from here.
        db.tasks().invalidateGeneration(
            taskId, generation, generation + 1L,
            "CANCELLING", nowMs()
        )

        // Stop writers and await cleanup BEFORE any deletion:
        // never delete under an active writer.
        quiesce()
        deleteOwnedFiles()

        // Confirm cleanup, then publish CANCELLED. (A failing
        // deleteOwnedFiles propagates and leaves CANCELLING
        // as the durable cleanup obligation.)
        val published = db.tasks().transition(
            taskId, generation + 1L,
            "CANCELLING", "CANCELLED", nowMs()
        )

        return if (published == 1) {
            CancelResult.Cancelled
        } else {
            CancelResult.AlreadyTerminal
        }
    }

    suspend fun resume(
        taskId: String,
        validateIdentity: suspend () -> Boolean
    ): ResumeResult {

        val existing = db.tasks().get(taskId)
            ?: return ResumeResult.NotFound

        val oldGeneration = existing.generation
        val newGeneration = oldGeneration + 1L

        val claimed = db.tasks().resumeTransition(
            taskId, oldGeneration, newGeneration, nowMs()
        )
        if (claimed != 1) return ResumeResult.NotPaused

        if (!validateIdentity()) {

            // Do not append untrusted bytes: roll back to
            // PAUSED under the new generation; durable
            // coverage under the old generation is untouched.
            db.tasks().transition(
                taskId, newGeneration,
                "DOWNLOADING", "PAUSED", nowMs()
            )
            return ResumeResult.IdentityRejected
        }

        // Preserve compatible durable coverage across the
        // generation change atomically (P13 SS04), then
        // continue exact missing intervals only.
        val durable = db.ranges()
            .forGeneration(taskId, oldGeneration)
            .map { FluxCoverageInterval(it.startInclusive, it.endExclusive) }

        val copied = db.withTransaction {

            db.ranges().deleteGeneration(taskId, newGeneration)
            db.ranges().insertAll(
                durable.map { interval ->
                    FluxDurableRangeEntity(
                        taskId = taskId,
                        generation = newGeneration,
                        startInclusive = interval.start,
                        endExclusive = interval.endExclusive
                    )
                }
            )
            durable
        }

        val total = existing.expectedBytes ?: 0L
        val missing = if (total > 0L) {
            FluxCoverage.missing(total, copied)
        } else {
            emptyList()
        }

        return ResumeResult.Resumed(
            ResumePlan(
                generation = newGeneration,
                missing = missing,
                durableBytes = FluxCoverage.coveredBytes(copied)
            )
        )
    }
}

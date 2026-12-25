package com.flux.engine.persistence

import com.flux.engine.FluxCoverageInterval
import com.flux.engine.FluxNetworkDecision
import kotlinx.coroutines.flow.first

/**
 * F4.9 process-death / reboot recovery policy (P14 SS12–SS13).
 *
 * Recovery never depends on orderly cleanup callbacks:
 * persisted checkpoints are the only trusted input, stale
 * active states reconcile through F4.5, and every task is
 * classified before anything may run again:
 *
 * - Terminal tasks are NEVER revived.
 * - Manually PAUSED tasks are NEVER auto-resumed — a pause
 *   is durable user intent, not an interruption.
 * - Tasks whose coverage was invalidated (missing stage
 *   file) require an explicit user restart.
 * - Interrupted executions (DOWNLOADING/PAUSING/QUEUED when
 *   the process died) are ELIGIBLE for auto-resume only when
 *   the caller enabled that policy AND the network decision
 *   allows it now. Eligibility is not execution: actually
 *   resuming still requires a user-visible foreground host
 *   start under platform rules (no boot-receiver FGS
 *   evasion, P14 SS06/SS13).
 * - A force-stopped app may require explicit relaunch; this
 *   layer claims nothing beyond honest reconciliation.
 */
enum class FluxRecoveryAction {
    NEVER_REVIVE,
    AWAITING_USER,
    ELIGIBLE_AUTO_RESUME,
    WAITING_FOR_NETWORK,
    WAITING_FOR_WIFI,
    REASSESS
}

data class FluxRecoveryOutcome(
    val taskId: String,
    val action: FluxRecoveryAction,
    val state: String,
    val durableBytes: Long,
    val missing: List<FluxCoverageInterval>
)

object FluxRecoveryPolicy {

    fun decide(
        preReconciliationState: String?,
        outcome: FluxStartupReconciliation.Outcome,
        autoResumeInterrupted: Boolean,
        networkDecision: FluxNetworkDecision
    ): FluxRecoveryAction = when (outcome) {

        FluxStartupReconciliation.Outcome.LEFT_TERMINAL,
        FluxStartupReconciliation.Outcome.NOT_FOUND ->
            FluxRecoveryAction.NEVER_REVIVE

        FluxStartupReconciliation.Outcome.RESTART_REQUIRED ->
            FluxRecoveryAction.AWAITING_USER

        FluxStartupReconciliation.Outcome.READY_TO_RESUME ->
            when {

                // Durable user pause intent survives death.
                preReconciliationState == "PAUSED" ->
                    FluxRecoveryAction.AWAITING_USER

                !autoResumeInterrupted ->
                    FluxRecoveryAction.AWAITING_USER

                else -> when (networkDecision) {

                    FluxNetworkDecision.ALLOW ->
                        FluxRecoveryAction.ELIGIBLE_AUTO_RESUME

                    FluxNetworkDecision.WAIT_FOR_NETWORK ->
                        FluxRecoveryAction.WAITING_FOR_NETWORK

                    FluxNetworkDecision.WAIT_FOR_WIFI ->
                        FluxRecoveryAction.WAITING_FOR_WIFI

                    FluxNetworkDecision.REASSESS ->
                        FluxRecoveryAction.REASSESS
                }
            }
    }
}

/**
 * Orchestrates F4.5 reconciliation + [FluxRecoveryPolicy]
 * for one or all persisted tasks. Performs no execution
 * itself: outcomes tell the host what may happen next.
 */
class FluxProcessRecovery(
    private val db: FluxDatabase,
    private val reconciliation: FluxStartupReconciliation,
    private val networkDecision: () -> FluxNetworkDecision,
    private val autoResumeInterrupted: Boolean
) {

    suspend fun recoverAllPersisted():
        List<FluxRecoveryOutcome> {

        val ids = db.tasks().observeAll().first()
            .map { it.id }

        return recover(ids)
    }

    suspend fun recover(
        taskIds: List<String>
    ): List<FluxRecoveryOutcome> =
        taskIds.map { taskId ->

            val preState = db.tasks().get(taskId)?.state
            val result = reconciliation.reconcile(taskId)

            FluxRecoveryOutcome(
                taskId = taskId,
                action = FluxRecoveryPolicy.decide(
                    preReconciliationState = preState,
                    outcome = result.outcome,
                    autoResumeInterrupted =
                        autoResumeInterrupted,
                    networkDecision = networkDecision()
                ),
                state = result.state,
                durableBytes = result.durableBytes,
                missing = result.missing
            )
        }
}

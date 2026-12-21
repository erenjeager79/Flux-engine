package com.flux.engine

import okhttp3.OkHttpClient

/**
 * F4.1 controller extraction (P12 SS02/SS05): the
 * application-scoped control plane for transfer tasks.
 *
 * Ownership of the active FluxEngine moves out of the
 * Activity: the controller creates tasks via an injectable
 * factory, tracks a monotonically increasing generation,
 * supersedes (cancels) any previous task when a new one
 * starts, and serves diagnostics. The UI is a client only —
 * it polls the returned engine handle and renders state; it
 * no longer creates or destroys transfer ownership, so a
 * configuration-change recreation does not kill a running
 * transfer. Cancellation on genuine finish remains the
 * caller's explicit decision (Activity `isFinishing`).
 */
data class FluxTaskConfig(
    val client: OkHttpClient,
    val learnedWorkers: Int = 4,
    val headerGatedActivation: Boolean = false,
    val adaptiveV2: Boolean = false,
    val rangeV2: Boolean = false,
    val tailPlanV2: Boolean = false,
    val storageGate: Boolean = false
)

class FluxTaskController(
    private val factory: (FluxTaskConfig) -> FluxEngine = { config ->
        FluxEngine(
            config.client,
            config.learnedWorkers,
            config.headerGatedActivation,
            config.adaptiveV2,
            config.rangeV2,
            config.tailPlanV2,
            config.storageGate
        )
    }
) {

    var generation: Long = 0L
        private set

    var active: FluxEngine? = null
        private set

    @Synchronized
    fun start(config: FluxTaskConfig): FluxEngine {

        // A new generation invalidates the previous task:
        // supersede it before registering the new one.
        active?.cancel()

        generation++

        val task = factory(config)
        active = task

        return task
    }

    @Synchronized
    fun finish(task: FluxEngine) {

        if (active === task) {
            active = null
        }
    }

    @Synchronized
    fun cancelActive(): Boolean {

        val task = active ?: return false
        task.cancel()
        return true
    }

    @Synchronized
    fun diagnosticsText(): String {

        val task = active

        return if (task != null) {
            task.diagnosticsText()
        } else {
            FluxDiagnostics.render(
                FluxDiagnostics.snapshot(
                    FluxMetrics(), null, null
                )
            )
        }
    }
}

/**
 * Process-scoped retention point (F4.1): one controller per
 * process, surviving Activity recreation. (A future
 * Application subclass can own this directly; the registry
 * keeps the seam identical.)
 */
object FluxTaskRegistry {

    val controller: FluxTaskController = FluxTaskController()
}

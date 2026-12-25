package com.flux.engine

import com.flux.engine.ui.FluxCardSnapshot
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
    // Null means the download cannot be continued later.
    val recovery: FluxRecovery? = null,
    val maximumAutoWorkers: Int = 16,

    // How long a download with progress outlives an outage.
    val patientOutageMs: Long = FluxNetworkLoss.MAX_NETWORK_WAIT_MS,
    val compareWorkers: Boolean = false,

    // Files of this size or more can change their number of workers.
    val adjustableFrom: Long = Long.MAX_VALUE,

    // Several connections also without a reliable version tag.
    val severalWithoutTag: Boolean = true,

    // Memory for received data while the storage is busy.
    val writeBehind: Long = FluxWriteBehind.reasonable(),

    // Connections over a second network, if there is one.
    val secondConnections: Int = 0,

    // The addresses of the server, if [client] uses them.
    val routes: FluxRoutes? = null,

    // Experiments without a measured gain. The app never sets them.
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
            recovery = config.recovery,
            maximumAuto = config.maximumAutoWorkers,
            patientOutageMs = config.patientOutageMs,
            compareWorkers = config.compareWorkers,
            adjustableFrom = config.adjustableFrom,
            unprovenFrom = if (config.severalWithoutTag) {
                FluxEngine.UNPROVEN_FROM
            } else {
                Long.MAX_VALUE
            },
            writeBehind = config.writeBehind,
            secondConnections = config.secondConnections,
            routes = config.routes,
            headerGatedActivation = config.headerGatedActivation,
            adaptiveV2 = config.adaptiveV2,
            rangeV2 = config.rangeV2,
            tailPlanV2 = config.tailPlanV2,
            storageGate = config.storageGate
        )
    }
) {

    var generation: Long = 0L
        private set

    // Read by the service and the transfer thread.
    @Volatile
    var active: FluxEngine? = null
        private set

    // F4.6: generation-token registry. The controller owns a
    // single-task execution slot today; the token still
    // distinguishes generations so stale cleanup can never
    // unregister a newer execution.
    private val registry = FluxExecutionRegistry()

    private var activeToken: FluxExecutionToken? = null

    // F4.11 owner-device feedback: the last rendered
    // diagnostics text, retained after finish so the
    // Diagnostics action still shows the completed
    // transfer instead of an empty snapshot.
    private var lastDiagnosticsText: String? = null

    @Synchronized
    fun start(config: FluxTaskConfig): FluxEngine {

        // A new generation invalidates the previous task:
        // supersede it before registering the new one.
        active?.cancel()
        activeToken?.let { registry.release(it) }

        generation++

        val task = factory(config)
        val token = FluxExecutionToken(PRIMARY_TASK_ID, generation)
        check(registry.register(token)) {
            "Duplicate execution registration"
        }

        active = task
        activeToken = token

        return task
    }

    @Synchronized
    fun finish(task: FluxEngine) {

        if (active === task) {
            lastDiagnosticsText = task.diagnosticsText()
            activeToken?.let { registry.release(it) }
            active = null
            activeToken = null
        }
    }

    /**
     * F4.6: token-checked finish. A stale completion callback
     * carrying an old generation returns false and leaves the
     * current execution registered and active.
     */
    @Synchronized
    fun finish(token: FluxExecutionToken): Boolean {

        if (!registry.release(token)) {
            return false
        }

        if (activeToken == token) {
            active?.let { lastDiagnosticsText = it.diagnosticsText() }
            active = null
            activeToken = null
        }

        return true
    }

    /** F4.6: current execution token, if any. */
    @Synchronized
    fun currentToken(): FluxExecutionToken? = activeToken

    /** F4.6: callback gate — true only for the live generation. */
    @Synchronized
    fun accepts(token: FluxExecutionToken): Boolean =
        registry.owns(token)

    @Synchronized
    fun cancelActive(): Boolean {

        val task = active ?: return false
        task.cancel()
        return true
    }

    @Synchronized
    fun registryActiveCount(): Int = registry.activeCount()

    /**
     * F5.2 (P16 SS06): authoritative UI snapshot bound to
     * the live execution. Fields the engine does not yet
     * publish (total bytes, rates) stay null and render
     * honestly as indeterminate. F4.11: in-process
     * transport pause/resume is now real on the live
     * generation (canPause/canResume reflect it); the
     * Room pause protocol for process-death durability
     * remains separate and is not claimed here.
     */
    @Synchronized
    fun cardSnapshot(
        displayName: String?
    ): FluxCardSnapshot? {

        val task = active ?: return null
        val token = activeToken ?: return null

        val state = when {

            task.isCancelled() -> "CANCELLED"
            task.publishing -> "PUBLISHING"
            task.isPaused() -> "PAUSED"
            task.isHeld() -> "WAITING_FOR_NETWORK"
            task.mode.contains("Checking") -> "RESOLVING"
            task.mode == "Connecting" -> "CONNECTING"
            else -> "DOWNLOADING"
        }

        return FluxCardSnapshot(
            id = token.taskId.value,
            state = state,
            displayName = displayName,
            downloadedBytes = task.downloaded.get(),
            totalBytes = task.total.takeIf { it > 0L },
            currentBytesPerSecond = null,
            averageBytesPerSecond = null,
            stableBytesPerSecond = null,
            activeWorkers = task.activeWorkers.get(),
            canPause = !task.isPaused(),
            canResume = task.isPaused(),
            canCancel = true,
            canRetry = false,
            canOpen = false
        )
    }

    @Synchronized
    fun diagnosticsText(): String {

        val task = active

        return if (task != null) {
            task.diagnosticsText()
        } else {
            // F4.11: after finish, show the completed
            // transfer's diagnostics rather than zeros.
            lastDiagnosticsText ?: FluxDiagnostics.render(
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

/** Single-task slot identity (multi-task budgets arrive with
 *  the service host, F4.7+); generations distinguish runs. */
private val PRIMARY_TASK_ID = FluxTaskId("primary")

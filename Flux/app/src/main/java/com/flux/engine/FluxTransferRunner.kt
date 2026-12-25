package com.flux.engine

import android.content.ContentValues
import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Runs one download from Start to the published file.
 *
 * It belongs to the app and not to a screen: start, resume, restart
 * by Android, a new link and the queue all use [start], so every one
 * of them recovers saved progress in the same way.
 */
class FluxTransferRunner private constructor(
    private val app: Context
) {

    companion object {

        private const val RESERVE = 16L * 1024 * 1024

        // Smaller rejected files are removed without asking.
        private const val VALUABLE = 64L * 1024 * 1024

        // Smaller files end before another number could matter.
        private const val ADJUSTABLE = 256L * 1024 * 1024
        // An outage of one night must not end a large download.
        private const val PATIENCE_MS = 24L * 60 * 60 * 1000
        private const val LOG_SECONDS = 1L

        // Asking Android for the signal and the heat costs more.
        private const val SLOW_READINGS = 5
        private const val KEEP_READINGS = 30

        // Android's clipboard takes less than 1 MB, and each character
        // needs two bytes. The oldest log is at the end.
        private const val MOST_COPIED = 350_000

        // Mobile connections beside those over Wi-Fi.
        private const val SECOND_CONNECTIONS = 4

        // For smaller files several addresses are not worth the time.
        private const val SPREAD_FROM = 256L * 1024 * 1024

        // Only a number that ran this long is remembered.
        private const val SURE_SECONDS = 10.0

        /** The same as in build.gradle. A test compares them. */
        const val VERSION = "0.9.3"
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Mobile) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/126.0.0.0 Mobile Safari/537.36"

        private var instance: FluxTransferRunner? = null

        /** Lets tests send requests to a local server. */
        internal var configure: (OkHttpClient.Builder) -> Unit = {}

        /** Acts as if Android had ended the app. */
        internal fun forget() {
            instance = null
        }

        @Synchronized
        fun get(context: Context): FluxTransferRunner {

            val app = context.applicationContext

            return instance?.takeIf { it.app === app }
                ?: FluxTransferRunner(app).also { instance = it }
        }

        fun parse(link: String): HttpUrl? =
            link.toHttpUrlOrNull()?.takeIf {
                it.isHttps &&
                    it.username.isEmpty() && it.password.isEmpty()
            }

        fun size(bytes: Long): String =
            if (bytes >= 1_000_000_000L) {
                String.format(Locale.US, "%.2f GB", bytes / 1e9)
            } else {
                String.format(Locale.US, "%.1f MB", bytes / 1e6)
            }
    }

    /** How a download ended. */
    data class Outcome(
        val url: String,
        val published: Boolean,
        val discarded: Boolean,
        val stopped: Boolean,
        val message: String,
        val details: String,
        val name: String,
        val report: String,
        val sha256: String = "",
        val average: Double = 0.0,
        val seconds: Double = 0.0,
        // At the end of the download. Never part of the file name.
        val signal: FluxLink = FluxLink(),
        val signalRange: String = ""
    ) {
        /** The next queued download may start. */
        val drains: Boolean
            get() = published || discarded
    }

    interface Screen {
        fun onEnded(outcome: Outcome)
    }

    private class Job(
        val order: FluxOrder,
        val url: HttpUrl,
        val task: FluxEngine,
        val decision: FluxDecision,
        val network: String,
        val stats: FluxTransportStats,
        val addresses: FluxAddressChoice,
        val path: FluxNetworkPath,
        var destination: Uri?
    ) {
        val started = SystemClock.elapsedRealtime()
        var channel: FileChannel? = null
        var response: Response? = null
        var size = -1L

        @Volatile
        var named = FluxNaming.Named(
            FluxFileNameResolver.resolve(
                null, url.toString(), url.toString(), null
            ),
            "application/octet-stream"
        )

        @Volatile
        var discard = false

        @Volatile
        var ended = false

        @Volatile
        var status = "Connecting..."

        val log = FluxSpeedLog(startedAt = System.currentTimeMillis())

        // Which network does what. Used while holding its own lock.
        val plan = FluxNetworkPlan<android.net.Network>()
        var helper: android.net.Network? = null

        // The network of the normal connections, and its kind.
        var connection: android.net.Network? = null
        var kind: List<Boolean>? = null
        var validated = false
        var offline = false

        // It continued over another network.
        @Volatile
        var moved = false

        // Not the lock of the log: a change of the network writes an
        // event while it holds the plan, and a reading needs the plan.
        val recording = Any()

        // Read by the recorder, which only asks Android sometimes.
        var readings = 0
        var mobile = false
        var heat = 0
        var otherBytes = 0L
        var problems = 0
        var problem: String? = null

        @Volatile
        var link = FluxLink()

        // Weakest and strongest mobile signal, and each one's count.
        val signals = java.util.TreeMap<Int, Int>()
        val estimates = java.util.TreeSet<Int>()

        fun signalRange(): String = synchronized(signals) {

            if (signals.isEmpty()) return ""

            var left = signals.values.sum() / 2
            val middle = signals.entries.first { (_, count) ->
                left -= count
                left < 0
            }.key

            "Signal while downloading: ${signals.firstKey()} to " +
                "${signals.lastKey()} dBm, middle $middle"
        }

        // Steps of the end, on the same clock as the log.
        private val steps = StringBuilder()
        private var step = 0L

        @Synchronized
        fun step(name: String) {

            val now = SystemClock.elapsedRealtime() - started

            if (steps.isEmpty()) {
                steps.append("$name $now ms")
            } else {
                steps.append(", $name +${now - step} ms")
            }

            step = now
        }

        @Synchronized
        fun steps(): String = steps.toString()

        fun event(what: String) = log.event(
            SystemClock.elapsedRealtime() - started, what
        )

        // Mobile data beside Wi-Fi, if the user allows it.
        @Volatile
        var second: FluxSecondNetwork? = null

        /** Why mobile data does not help although it is wanted. */
        @Volatile
        var noSecond: String? = null

        fun secondRefused(why: String) {
            noSecond = why
            event("no second network: $why")
        }

        // Attempts of a phone that was asleep.
        @Volatile
        var wakes = 0

        @Volatile
        var hash: FluxEarlyHash? = null
    }

    val storage = FluxStorage(app)

    val partials: FluxPartialStore
        get() = storage.partials

    val learning = FluxLearning(app)

    val records = File(app.noBackupFilesDir, "transfer-session")

    val orders = FluxOrderStore(records)

    private val main = Handler(Looper.getMainLooper())

    private val controller: FluxTaskController
        get() = FluxTaskRegistry.controller

    @Volatile
    private var job: Job? = null

    /** Told on the main thread when a download ends. */
    @Volatile
    var screen: Screen? = null

    /** Lets the service react at once instead of at its next poll. */
    @Volatile
    var onActivity: (() -> Unit)? = null

    /** The service holds the phone awake for the next attempt. */
    @Volatile
    var onWake: (() -> Unit)? = null

    @Volatile
    var lastOutcome: Outcome? = null
        private set

    private val settings = FluxSettingsStore.create(app)

    @Volatile
    private var maximumAutoWorkers = 16

    /** Compares 8 and 16 connections once in a large download. */
    @Volatile
    var compareWorkers = false
        private set

    /** Downloads over Wi-Fi and mobile data at the same time. */
    @Volatile
    var mobileDataToo = false
        private set

    // Read once, before the first request.
    private val switches = lazy {
        try {
            kotlinx.coroutines.runBlocking {
                settings.settings.first()
            }.let {
                maximumAutoWorkers = it.maximumAutoWorkers
                compareWorkers = it.compareWorkers
                mobileDataToo = it.mobileDataToo
            }
        } catch (_: Exception) {
            journal("SETTINGS_READ_FAILED", "defaults used")
        }
    }
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(false)
        .retryOnConnectionFailure(true)
        // The default keeps only 5 idle connections, fewer than the
        // number of workers.
        .connectionPool(ConnectionPool(32, 5, TimeUnit.MINUTES))
        .also(configure)
        .build()

    private val h1Client by lazy {
        client.newBuilder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectionPool(ConnectionPool(32, 5, TimeUnit.MINUTES))
            .build()
    }

    private val maintenance = lazy {
        try {
            storage.maintain(oldSession())
        } catch (e: Exception) {
            journal("MAINTENANCE_FAILED", e.javaClass.simpleName)
        }
    }

    init {
        CoroutineScope(Dispatchers.IO).launch { switches.value }
    }

    // ---- What a screen or the service may show ----

    val activeOrder: FluxOrder?
        get() = job?.takeIf { controller.active === it.task }?.order

    val displayName: String?
        get() = job?.named?.name ?: lastOutcome?.name

    val status: String
        get() = job?.status ?: "Ready"

    /** Newest unfinished download that can continue. */
    fun unfinished(): List<FluxPartialStore.Entry> {
        val active = activeOrder?.url
        return partials.entries().filter { it.url != active }
    }

    /** Settings of the last attempt for [entry], if remembered. */
    fun orderFor(entry: FluxPartialStore.Entry): FluxOrder {

        val last = orders.load()?.order?.takeIf { it.url == entry.url }

        return (last ?: FluxOrder(entry.url)).copy(link = entry.link)
    }

    // ---- Unfinished file of the older app ----

    /**
     * An unfinished download from app versions that saved progress
     * without flushing the data first, and sometimes listed parts
     * that never arrived. It cannot be continued safely, so it is
     * downloaded again. Its file stays until the user deletes it.
     */
    fun oldSession(): FluxTransferSession? =
        FluxTransferSessionStore.load(records)
            ?: FluxTransferSessionStore.load(
                records, FluxTransferSessionStore.RETIRED_NAME
            )

    fun deleteOldSession() {

        val old = oldSession() ?: return

        File(partials.directory, old.stageFileName).delete()

        old.destinationUri?.let {
            runCatching { storage.discard(Uri.parse(it)) }
        }

        FluxTransferSessionStore.clear(records)
        File(records, FluxTransferSessionStore.RETIRED_NAME).delete()
    }

    // ---- Commands ----

    /** Changes the switches and remembers them. */
    fun changeSettings(
        compareWorkers: Boolean = this.compareWorkers,
        mobileDataToo: Boolean = this.mobileDataToo
    ) {

        // Otherwise the stored values could replace the new ones.
        switches.value

        this.compareWorkers = compareWorkers
        this.mobileDataToo = mobileDataToo

        CoroutineScope(Dispatchers.IO).launch {

            // Works in the running download too. Not on the main
            // thread, because closing a connection uses the network.
            job?.let { updateSecond(it) }

            try {
                // The newest value, even if writes overtake each other.
                settings.update {
                    it.copy(
                        compareWorkers =
                            this@FluxTransferRunner.compareWorkers,
                        mobileDataToo =
                            this@FluxTransferRunner.mobileDataToo
                    )
                }
            } catch (_: Exception) {
                journal("SETTINGS_WRITE_FAILED")
            }
        }
    }

    /** Runs [action] on the main thread once the switches are known. */
    fun whenSettingsAreKnown(action: () -> Unit) {
        CoroutineScope(Dispatchers.IO).launch {
            switches.value
            main.post(action)
        }
    }

    /** Turns mobile data on or off for [job], as the user wants it. */
    @Synchronized
    private fun updateSecond(job: Job) {

        val wanted = mobileDataToo && !job.ended

        if (wanted == (job.second != null)) return

        if (!wanted) {
            job.second?.stop()
            job.second = null
            synchronized(job.plan) { job.plan.allow(false) }

            if (job.ended) {
                job.task.useSecondNetwork(null)
            } else {
                applyPlan(job)
            }
            return
        }

        synchronized(job.plan) { job.plan.allow(true) }

        val request = FluxSecondNetwork(
            app, onProblem = { job.secondRefused(it) }
        ) { network ->

            if (network != null) job.noSecond = null

            journal("SECOND_NETWORK", "usable=${network != null}")

            val any = synchronized(job.plan) {
                job.plan.mobileChanged(network)
                job.plan.any
            }

            applyPlan(job)

            // It can be the only one that is left.
            if (any) job.task.holdForNetwork(false)
        }

        job.second = request

        if (!request.start()) {
            journal("SECOND_NETWORK_REFUSED", job.noSecond.orEmpty())
        }
    }

    /**
     * Lets the connections follow [FluxNetworkPlan]. Returns true if the
     * normal connections have moved to another network.
     */
    private fun applyPlan(job: Job): Boolean = synchronized(job.plan) {

        val plan = job.plan
        val main = plan.main

        job.path.network = plan.bound

        val moved = main != null && job.connection != null &&
            job.connection != main

        if (moved) moveTo(job, kindOf(job, main))

        if (main != null) job.connection = main

        val helper = plan.second

        if (helper != job.helper) {

            job.helper = helper

            job.event(
                if (helper == null) {
                    "the second network ended"
                } else {
                    "${kindOf(job, helper)} helps as second network"
                }
            )

            job.task.useSecondNetwork(helper?.let { over(it, job) })
        }

        moved
    }

    private fun kindOf(job: Job, network: android.net.Network?): String =
        when {
            job.plan.bound == null && network == job.plan.main ->
                learning.network()
            job.plan.isMobile(network) -> "mobile"
            else -> learning.network().takeIf { it != "mobile" } ?: "wifi"
        }

    private fun moveTo(job: Job, kind: String) {

        journal("NETWORK_CHANGED", "to=$kind")
        job.event("continues over $kind")

        job.moved = true
        job.addresses.networkChanged()
        job.task.networkChanged(
            learning.startAfterChange(job.url.host, kind)
        )
    }

    /** A client that only uses [network]. */
    private fun over(
        network: android.net.Network,
        job: Job
    ): OkHttpClient {

        val path = FluxNetworkPath().also { it.network = network }

        // Its first connection finds out whether IPv4 or IPv6 works.
        val addresses = FluxAddressChoice(
            job.url.host, job.url.port, path, spread = { false }
        )

        return (if (job.decision.transport == 1) h1Client else client)
            .newBuilder()
            .socketFactory(path)
            .dns(addresses)
            .addNetworkInterceptor(addresses)
            .connectionPool(
                ConnectionPool(SECOND_CONNECTIONS, 1, TimeUnit.MINUTES)
            )
            .build()
    }

    /** Starts or continues [order]. Returns a reason if it cannot. */
    fun start(order: FluxOrder): String? {

        if (controller.active != null) return "A download is running"

        val url = parse(order.link) ?: return "Invalid HTTPS URL"

        if (
            order.expectedHash.isNotEmpty() &&
            !FluxGuard.validHash(order.expectedHash)
        ) return "Invalid SHA-256: expected 64 hex characters"

        if (!partials.acquire(order.url)) {
            return "The previous attempt is still stopping. Try again."
        }

        val network = learning.network()

        val decision = learning.decide(
            url.host,
            network,
            order.transport,
            order.workers,
            maximumAutoWorkers
        )

        val stats = FluxTransportStats()

        val base = if (decision.transport == 1) h1Client else client

        lateinit var current: Job

        val path = FluxNetworkPath(base.dns, base.socketFactory)

        val addresses = FluxAddressChoice(
            url.host,
            url.port,
            path,
            learning.fasterAddress(url.host, network),
            spread = { current.task.total >= SPREAD_FROM }
        )

        stats.onUnreachable = { name, address ->
            addresses.routes.failed(name, address)
        }

        val task = controller.start(
            FluxTaskConfig(
                client = base.newBuilder()
                    .eventListener(stats)
                    .socketFactory(path)
                    .dns(addresses)
                    .addNetworkInterceptor(addresses)
                    .build(),
                learnedWorkers = decision.workers,
                // Sixteen is the highest setting. Then Auto may test
                // more, and keeps them only for a clear gain.
                maximumAutoWorkers = if (maximumAutoWorkers >= 16) {
                    FluxWorkerSearch.MOST
                } else {
                    maximumAutoWorkers
                },
                patientOutageMs = PATIENCE_MS,
                compareWorkers = compareWorkers,
                adjustableFrom = ADJUSTABLE,
                severalWithoutTag = learning.trusts(url.host),
                secondConnections = SECOND_CONNECTIONS,
                routes = addresses.routes,
                recovery = object : FluxRecovery {

                    override val relinked = order.relinked

                    override fun load() = partials.load(order.url)

                    override fun reopen(
                        response: Response,
                        size: Long
                    ) = open(current, response, size, false)

                    override fun save(snapshot: FluxSnapshot) =
                        partials.save(
                            order.url,
                            snapshot,
                            FluxPartialStore.Place(
                                order.link.takeIf { it != order.url },
                                current.destination?.toString()
                            )
                        )

                    override fun clear() = partials.forget(order.url)
                }
            )
        )

        current = Job(
            order,
            url,
            task,
            decision,
            network,
            stats,
            addresses,
            path,
            partials.entry(order.url)
                ?.place?.destination?.let { Uri.parse(it) }
        )

        val started = current

        task.onEvent = { started.event(it) }
        addresses.routes.onChange = { started.event(it) }

        // Not on the engine's timer, because connections are closed.
        task.onSecondFaster = {
            CoroutineScope(Dispatchers.IO).launch {
                if (synchronized(started.plan) { started.plan.swap() }) {
                    applyPlan(started)
                }
            }
        }

        // Of a download during which Android ended the app.
        runCatching { logs.recover() }

        job = current
        lastOutcome = null

        runCatching { orders.save(order, true) }

        // No longer offered first, but still listed.
        FluxTransferSessionStore.retire(records)

        journal(
            "TRANSFER_START",
            "host=${url.host} relinked=${order.relinked} " +
                "saved=${partials.load(order.url)?.completed ?: 0L}"
        )

        // The service only learns the file name, never the address.
        try {
            app.startForegroundService(
                FluxTransferService.startIntent(app, current.named.name)
            )
        } catch (e: Exception) {
            journal("SERVICE_START_FAILED", e.javaClass.simpleName)
        }

        Thread({ run(current) }, "flux-transfer").start()

        return null
    }

    fun pause() {
        // A row ends here, so that the pause is not mixed with data.
        job?.let { runCatching { record(it) } }
        job?.event("paused")
        controller.active?.pause()
        job?.let { runCatching { orders.save(it.order, false) } }
        onActivity?.invoke()
    }

    fun resume() {
        // The phone may have slept, without any row since the pause.
        job?.let { runCatching { record(it) } }
        job?.event("resumed")
        controller.active?.resume()
        job?.let { runCatching { orders.save(it.order, true) } }
        onActivity?.invoke()
    }

    /** Stops the download. Progress is kept unless [discard]. */
    fun stop(discard: Boolean) {

        job?.discard = discard

        controller.cancelActive()
    }

    /** Continues after Android ended and restarted the app. */
    fun continueInterrupted(): Boolean {

        if (controller.active != null) return false

        val stored = orders.load()?.takeIf { it.running }
            ?: return false

        val entry = partials.entry(stored.order.url)

        return start(
            entry?.let { orderFor(it) } ?: stored.order
        ) == null
    }

    /** Deletes an unfinished download. The user must have agreed. */
    fun delete(url: String): Boolean {

        if (!partials.acquire(url)) return false

        return try {
            partials.discard(url)
            true
        } catch (_: IOException) {
            false
        } finally {
            partials.release(url)
        }
    }

    /** Runs start-up cleaning once. Do not call on the main thread. */
    fun maintain() = maintenance.value

    /** The alarm of a sleeping phone: tries again at once. */
    fun wakeUp() {

        val current = job ?: return

        // First, so the service knows whether there is a network. The
        // phone stays awake until this returns. The service is always
        // told, because it sets the next alarm.
        refreshNetwork()
        onWake?.invoke()

        if (controller.active !== current.task) return
        if (current.task.isPaused()) return

        current.wakes++
        current.task.retryNow()
    }

    /**
     * Changes the number of connections of the running download. 0 lets
     * Auto decide. False if this file does not allow a change.
     */
    fun chooseWorkers(count: Int): Boolean {

        val task = job?.task ?: return false

        journal("WORKERS_CHOSEN", "count=$count")

        return task.chooseWorkers(count).also { accepted ->
            if (accepted) {
                job?.event(
                    "you chose " +
                        if (count == 0) "Auto" else "$count connections"
                )
            }
        }
    }

    /** When the running download started, on Android's clock. */
    val startedAt: Long?
        get() = job?.started

    /** Corrects a network callback that was missed. */
    fun refreshNetwork() {

        val current = job ?: return

        current.task.holdForNetwork(
            !FluxNetworkMonitor.snapshotOf(
                app.getSystemService(ConnectivityManager::class.java)
            ).available &&
                synchronized(current.plan) { !current.plan.any }
        )
    }

    /** Called for every change of Android's default network. */
    private fun networkChanged(
        job: Job,
        snapshot: FluxNetworkSnapshot,
        network: android.net.Network?
    ) {

        val capabilities = network?.let {
            app.getSystemService(ConnectivityManager::class.java)
                ?.getNetworkCapabilities(it)
        }

        val isVpn = capabilities?.hasTransport(
            android.net.NetworkCapabilities.TRANSPORT_VPN
        ) == true

        val any = synchronized(job.plan) {
            job.plan.defaultChanged(
                network, !snapshot.cellularTransport, isVpn
            )
            job.plan.any
        }

        // A second network that still works is enough.
        val available = snapshot.available || any && network == null

        if (!available) {
            if (!job.offline) job.event("no network")
            job.task.holdForNetwork(true)
        }

        val returned = network != null &&
            (job.offline || job.connection != network)

        job.offline = !available

        val moved = applyPlan(job)

        if (network != null) {

            val kind = listOf(
                snapshot.wifiTransport, snapshot.cellularTransport
            )

            // A VPN stays the same network when the one below changes.
            if (
                !moved && job.connection == network &&
                job.kind != null && job.kind != kind &&
                job.kind?.contains(true) == true
            ) moveTo(job, learning.network())

            job.kind = kind
        }

        val works = available && snapshot.validated && !job.validated

        job.validated = snapshot.validated

        if (available) job.task.holdForNetwork(false)

        // The internet came back, perhaps after a long time.
        if (works) job.task.retryNow()

        // Not for every small change: this allows the phone to stay
        // awake for a while.
        if (available && (works || returned)) onActivity?.invoke()
    }

    /** Signal of the running download for the screen, or empty. */
    val link: FluxLink
        get() = job?.link ?: FluxLink()

    /** What mobile data does beside Wi-Fi, or null if nothing is known. */
    fun secondState(): String? {

        val current = job ?: return null

        if (!mobileDataToo) return null

        val used = current.task.secondBytes

        val problem = current.task.secondProblem ?: current.noSecond

        return when {
            problem != null -> "Mobile data does not help: $problem"
            used > 0L -> "Mobile data used: ${size(used)}"
            else -> null
        }
    }

    private fun record(job: Job) = synchronized(job.recording) {

        val task = job.task

        val (network, used) = synchronized(job.plan) {
            kindOf(job, job.plan.main) + (
                job.helper?.let { "+${kindOf(job, it)}" } ?: ""
                ) to listOfNotNull(job.connection, job.helper)
        }

        val mobile = "mobile" in network

        // Also at once when the network has changed.
        if (
            job.readings++ % SLOW_READINGS == 0 ||
            mobile != job.mobile
        ) readSlowly(job, used, mobile)

        job.log.add(
            FluxSpeedLog.Reading(
                SystemClock.elapsedRealtime() - job.started,
                // Saved data of an earlier run is no speed.
                (task.downloaded.get() - task.resumedBytes)
                    .coerceAtLeast(0L),
                task.workerLimit,
                task.activeWorkers.get(),
                network,
                task.retries.get(),
                task.writeNanos.get() / 1_000_000L,
                task.flushMillis,
                android.os.Process.getElapsedCpuTime(),
                job.heat,
                task.isPaused() || task.isHeld(),
                // The second clock stands still while the phone sleeps.
                SystemClock.elapsedRealtime() -
                    SystemClock.uptimeMillis(),
                job.addresses.routes.bytes(),
                task.secondBytes,
                task.silentConnections,
                task.isPaused(),
                job.link.signal,
                task.metrics.payloadBytes.get(),
                job.otherBytes,
                job.stats.opened.count.get(),
                job.stats.opened.millis,
                job.stats.answers.count.get(),
                job.stats.answers.millis,
                job.link.wifi
            )
        )

        if (job.readings % KEEP_READINGS == 0 && !job.ended) {
            logs.keep(job.log.text(facts(job)))
        }
    }

    private fun readSlowly(
        job: Job,
        used: List<android.net.Network>,
        mobile: Boolean
    ) {
        val before = job.link.name
        val now = FluxLink.read(app, used.ifEmpty { listOf(null) }, mobile)

        job.link = now
        job.mobile = mobile

        synchronized(job.signals) {
            now.signal?.let {
                job.signals[it.dbm] = (job.signals[it.dbm] ?: 0) + 1
            }
            if (now.estimate > 0) job.estimates.add(now.estimate)
        }

        // The band and the kind of the network can explain a speed.
        if (before.isNotEmpty() && now.name != before) {
            job.event("network is now ${now.name.ifEmpty { "unknown" }}")
        }

        job.otherBytes = FluxLink.otherBytes()

        job.heat = runCatching {
            app.getSystemService(
                android.os.PowerManager::class.java
            ).currentThermalStatus
        }.getOrDefault(0)
    }

    private fun facts(job: Job) = job.task.let { task ->

        val metrics = task.metrics
        val stats = job.stats

        fun ms(name: String, value: Long): String? =
            if (value < 0L) null else "$name $value ms"

        FluxSpeedLog.Facts(
            Runtime.getRuntime().availableProcessors(),
            task.measured,
            // A single 403 can also be an expired address.
            if (task.refusals > 0) task.serverRefusals else 0,
            task.workerLimit,
            task.maximumWorkers,
            task.comparison,
            task.retryReasons,
            job.wakes,
            task.choice,
            task.secondBytes,
            task.secondProblem ?: job.noSecond,
            job.addresses.report(),
            "Flux $VERSION, Android ${android.os.Build.VERSION.SDK_INT}, " +
                "${android.os.Build.MODEL}, ${job.network}, " +
                "${task.negotiatedProtocol}, " +
                "${task.total / 1_000_000L} MB" +
                if (task.resumedBytes > 0L) {
                    " (${task.resumedBytes / 1_000_000L} MB were saved " +
                        "before)"
                } else {
                    ""
                },
            task.rescues,
            task.rescuesHelped,
            job.addresses.routes.families(),
            start = listOfNotNull(
                "began with ${job.decision.workers} conn",
                if (stats.lookups.count.get() > 0) {
                    ms(
                        "DNS",
                        stats.lookups.millis / stats.lookups.count.get()
                    )
                } else {
                    null
                },
                ms("first answer", stats.firstHeadersMs),
                ms("file confirmed", metrics.probeCompleteMs()),
                ms("first data", metrics.firstProductiveMs()),
                ms("8 connections", metrics.eighthActiveMs())
            ).joinToString(", "),
            end = listOfNotNull(
                ms("95%", metrics.ninetyFiveMs()),
                ms("last byte", metrics.completeMs()),
                job.steps().ifEmpty { null },
                "${task.tailSplits.get()} splits",
                "${task.rescuedEnds} slow ends asked again"
            ).joinToString(", "),
            connections = task.connectionBytes,
            link = listOfNotNull(
                job.link.name.ifEmpty { null },
                synchronized(job.signals) {
                    job.estimates.takeIf { it.isNotEmpty() }?.let {
                        "Android's estimate ${it.first()} to " +
                            "${it.last()} Mbit/s"
                    }
                }
            ).joinToString("; ").ifEmpty { null },
            totals = "server addresses ${stats.addresses()}, " +
                "${metrics.stalls.get()} stalls, longest " +
                "${metrics.longestStall.get()} ms, received " +
                "${metrics.payloadBytes.get() / 1_000_000L} MB, thrown " +
                "away ${metrics.discardedPayloadBytes.get() / 1_000_000L}" +
                " MB, ${task.flushes} flushes",
            problem = job.problem?.let { "${job.problems}x $it" }
        )
    }

    private val logs = FluxSpeedLog.Store(File(records, "speed-logs"))

    /** Speed of the running download without pauses, or null. */
    fun averageWhileDownloading(): Double? = job
        ?.log?.averageWhileDownloading()?.takeIf { it > 0.0 }

    /**
     * Speed logs of the running and the last downloads, newest first,
     * for copying. Logs that were copied before are one line, unless
     * [everything] is wanted.
     */
    fun speedLog(everything: Boolean = false): String? {

        val current = job

        if (current == null) runCatching { logs.recover() }

        val running = current?.let {
            runCatching { it.log.text(facts(it)) }.getOrElse { e ->
                "The log cannot be shown: ${e.javaClass.simpleName}"
            }
        }

        val all = listOfNotNull(running) +
            if (everything) logs.all() else logs.fresh(running != null)

        return all.mapIndexed { index, text ->
            "=== ${index + 1} of ${all.size}, newest first ===\n$text"
        }.joinToString("\n\n").take(MOST_COPIED).ifEmpty { null }
    }

    fun journal(event: String, detail: String = "") {
        FluxLifecycleJournal.append(records, event, detail)
    }

    // ---- One download ----

    private fun run(job: Job) {

        maintain()

        switches.value

        val monitor = FluxNetworkMonitor(app, FluxNetworkAuthority()) {
            snapshot, network ->
            networkChanged(job, snapshot, network)
        }

        val recorder = java.util.concurrent.Executors
            .newSingleThreadScheduledExecutor()

        recorder.scheduleWithFixedDelay(
            {
                try {
                    record(job)
                } catch (e: Exception) {
                    // Without this, a gap in the log has no reason.
                    job.problems++
                    job.problem = e.javaClass.simpleName
                }
            },
            0L, LOG_SECONDS, TimeUnit.SECONDS
        )

        var outcome = Outcome(
            job.order.url, false, false, false,
            "Download failed", "", job.named.name, ""
        )

        try {

            monitor.start()

            updateSecond(job)

            val request = Request.Builder()
                .url(job.url)
                .header("Accept-Encoding", "identity")
                .header("Accept", "*/*")
                .header("User-Agent", USER_AGENT)
                .build()

            val result = job.task.download(
                request, job.order.workers
            ) { response, size ->
                open(job, response, size, true)
            }

            job.status = "Checking and saving..."

            outcome = publish(job, result)

        } catch (e: Exception) {

            outcome = failed(job, e)

        } finally {

            monitor.stop()

            job.ended = true
            updateSecond(job)

            recorder.shutdownNow()
            job.hash?.stop()

            runCatching {
                record(job)
                logs.add(job.log.text(facts(job)))
            }.onFailure {
                journal("SPEED_LOG_FAILED", it.javaClass.simpleName)
            }

            job.channel?.let { runCatching { it.close() } }

            partials.release(job.order.url)

            controller.finish(job.task)

            if (this.job === job) this.job = null

            lastOutcome = outcome

            val ended = outcome

            main.post {

                val visible = screen

                if (visible != null) {
                    visible.onEnded(ended)
                } else if (ended.drains) {
                    startNextQueued()
                }

                onActivity?.invoke()
            }
        }
    }

    /** Used when no screen exists. A visible screen does this itself. */
    private fun startNextQueued() {

        if (controller.active != null) return

        val queue = FluxTransferQueueStore.load(records)
        val next = queue.firstOrNull() ?: return

        if (
            start(
                FluxOrder(next.url, expectedHash = next.expectedHash)
            ) == null
        ) {
            runCatching {
                FluxTransferQueueStore.save(records, queue.drop(1))
            }
        }
    }

    private fun strategy(): FluxStorageStrategy {

        val direct = FluxDirectDestination.isCapable(app)

        return FluxStoragePlanner.choose(
            FluxStorageCapabilities(
                applicationOwned = true,
                pendingVisibilitySupported = direct,
                randomAccessVerified = direct,
                truncationVerified = direct,
                reopeningVerified = direct,
                durabilitySupported = direct,
                recoveryReferencePersistable = direct,
                destinationReadbackSupported = direct
            )
        )
    }

    private fun open(
        job: Job,
        response: Response,
        size: Long,
        fresh: Boolean
    ): FileChannel {

        job.hash?.stop()
        job.hash = null

        job.channel?.close()
        job.channel = null
        job.response = response
        job.size = size

        job.named = FluxNaming.fromHeaders(
            response.header("Content-Disposition"),
            response.header("Content-Type"),
            response.request.url.toString(),
            job.url.toString()
        )

        if (fresh) {
            // Only a new response starts at the first byte.
            job.named = FluxNaming.corrected(
                job.named,
                runCatching {
                    response.peekBody(512L).bytes()
                }.getOrNull()
            )
        }

        // A continued file stays where its first bytes are.
        val direct = when {
            job.destination != null -> true
            fresh -> strategy() ==
                FluxStorageStrategy.DIRECT_PENDING_DESTINATION
            else -> false
        }

        // Truncating first means replaced data is not counted twice.
        val channel = if (direct) {

            val uri = job.destination
                ?: storage.createDestination(
                    job.named.name, job.named.mime
                ).also { job.destination = it }

            // An earlier private copy is being replaced.
            if (fresh) partials.dataFile(job.order.url).delete()

            storage.openDestination(uri, fresh)

        } else {
            storage.openPrivate(job.order.url, fresh)
        }

        job.channel = channel

        // Also when there is a checksum to compare with. Only bytes that
        // Android has accepted are read, from the file itself.
        if (direct && size >= VALUABLE) {
            job.hash = FluxEarlyHash(channel, {
                job.task.finishedPrefix()
            }).start()
        }

        if (size > 0L) {

            val saved = if (fresh) {
                0L
            } else {
                partials.load(job.order.url)?.completed ?: 0L
            }

            requireSpace(
                if (direct) {
                    FluxStorageStrategy.DIRECT_PENDING_DESTINATION
                } else {
                    FluxStorageStrategy.PRIVATE_STAGE
                },
                size - saved.coerceIn(0L, size),
                size
            )
        }

        job.status = if (direct) {
            "Downloading to Downloads/Flux"
        } else {
            "Downloading to private storage first"
        }

        journal(
            "OPEN",
            "direct=$direct fresh=$fresh total=$size"
        )

        return channel
    }

    private fun requireSpace(
        strategy: FluxStorageStrategy,
        remaining: Long,
        size: Long
    ) {

        val free = storage.freeBytes()

        if (
            FluxSpaceGate.decide(
                strategy,
                free.takeIf { it > 0L },
                remaining,
                size,
                RESERVE
            ) == FluxSpaceDecision.INSUFFICIENT
        ) {
            val needed = FluxSpaceGate.requiredBytes(
                strategy, remaining, size, RESERVE
            )
            throw IOException(
                "Not enough free space: needs about " +
                    "${size(needed)}, only ${size(free)} free. " +
                    "Free up space, then try again."
            )
        }
    }

    private fun head(input: InputStream): ByteArray {

        val bytes = ByteArray(512)
        var length = 0

        while (length < bytes.size) {
            val count = input.read(bytes, length, bytes.size - length)
            if (count <= 0) break
            length += count
        }

        return bytes.copyOf(length)
    }

    private fun stored(job: Job): InputStream =
        job.destination?.let {
            app.contentResolver.openInputStream(it)
                ?: throw IOException("Cannot read the downloaded file")
        } ?: FileInputStream(partials.dataFile(job.order.url))

    private fun skip(input: InputStream, bytes: Long) {

        var left = bytes

        while (left > 0L) {
            val count = input.skip(left)
            if (count <= 0L) throw IOException("Stored file is too short")
            left -= count
        }
    }

    private fun checkRunning(job: Job) {
        if (job.task.isCancelled()) throw IOException("Cancelled")
    }

    /**
     * Checks the stored file and makes it visible. The engine has
     * already proven that no range is missing.
     */
    private fun publish(job: Job, result: FluxResult): Outcome {

        val transferred = SystemClock.elapsedRealtime()

        job.step("all received")

        val channel = checkNotNull(job.channel)

        val early = job.hash?.stop()
        job.hash = null
        // A failed flush or close means the data may not be stored.
        channel.force(true)

        job.step("saved")

        val length = channel.size()

        channel.close()
        job.channel = null

        if (
            length != result.bytes ||
            (job.size > 0L && length != job.size)
        ) throw IOException("Stored file has the wrong size")

        checkRunning(job)

        job.named = FluxNaming.corrected(
            job.named, stored(job).use { head(it) }
        )

        val direct = job.destination

        val uri = direct ?: storage.createDestination(
            job.named.name, job.named.mime
        )

        try {

            val integrity = if (direct != null) {
                verify(job, result, null, early)
            } else {
                storage.openDestination(uri, true).use { copy ->
                    verify(
                        job,
                        result,
                        java.nio.channels.Channels.newOutputStream(copy)
                    ).also { copy.force(true) }
                }
            }

            job.step("checked")

            val size = app.contentResolver
                .openFileDescriptor(uri, "r")
                ?.use { it.statSize }

            if (size != result.bytes) {
                throw IOException("Published file has the wrong size")
            }

            checkRunning(job)

            job.task.beginPublish()

            val name = makeVisible(uri, job.named)

            job.step("in Downloads")

            return published(job, result, integrity, name, transferred)

        } catch (e: Exception) {

            // The copy can be made again. Direct data cannot.
            if (direct == null) {
                runCatching {
                    app.contentResolver.delete(uri, null, null)
                }
            }

            throw e
        }
    }

    private fun verify(
        job: Job,
        result: FluxResult,
        output: java.io.OutputStream?,
        early: FluxEarlyHash.Part? = null
    ): IntegrityResult {

        val integrity = stored(job).use {

            if (early != null) skip(it, early.bytes)

            FluxGuard.verify(
                it,
                job.named.name,
                FluxGuard.publicationExpectedSize(
                    job.size, result.bytes
                ),
                job.order.expectedHash,
                output,
                early
            ) { job.task.isCancelled() }
        }

        val stated = job.response
            ?.let { FluxServerChecksum.sha256(it::header) }

        if (stated != null && stated != integrity.sha256) {
            throw IOException(
                "The file does not match the server's checksum. " +
                    "It was not saved. Delete it and download again."
            )
        }

        return integrity
    }

    private fun makeVisible(uri: Uri, named: FluxNaming.Named): String {

        fun update(name: String): Boolean = try {
            app.contentResolver.update(
                uri,
                ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, named.mime)
                    put(MediaStore.Downloads.IS_PENDING, 0)
                },
                null,
                null
            ) == 1
        } catch (_: IllegalStateException) {
            // Another file already has this name.
            false
        }

        if (
            !update(named.name) &&
            !update(FluxStorage.unique(named.name))
        ) throw IOException("Cannot save to Downloads")

        return app.contentResolver.query(
            uri,
            arrayOf(MediaStore.Downloads.DISPLAY_NAME),
            null, null, null
        )?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: named.name
    }

    private fun published(
        job: Job,
        result: FluxResult,
        integrity: IntegrityResult,
        name: String,
        transferred: Long
    ): Outcome {

        val task = job.task

        runCatching {
            // The saved file is now the user's: only forget it.
            if (job.destination != null) {
                partials.forget(job.order.url)
            } else {
                partials.discard(job.order.url)
            }
        }

        orders.clear()

        runCatching {
            FluxDownloadHistoryStore.append(
                records,
                FluxHistoryEntry(
                    url = job.order.url,
                    displayName = name,
                    bytes = result.bytes,
                    sha256 = integrity.sha256,
                    completedAtMillis = System.currentTimeMillis()
                )
            )
        }

        task.finish()

        val now = SystemClock.elapsedRealtime()

        fun average(until: Long) = FluxSessionSpeed.average(
            result.bytes,
            task.resumedBytes,
            (until - job.started).coerceAtLeast(1L)
        )

        val transport = FluxProtocolAttribution
            .learningTransport(result.negotiatedProtocol)

        job.addresses.result?.let {
            runCatching {
                learning.rememberAddress(job.url.host, job.network, it)
            }
        }

        // Interruptions do not matter here: only periods with data are
        // measured. But a weak signal says nothing about the server.
        if (
            job.order.workers == 0 && !task.changedByHand &&
            !job.moved && task.rescues == 0
        ) {
            runCatching {
                FluxBestStart.of(
                    task.measured.filter { it.seconds >= SURE_SECONDS },
                    task.workerLimit.takeIf { task.refusals > 0 }
                )?.takeIf { start ->
                    job.log.isSteady(start) || task.refusals > 0
                }?.let {
                    learning.rememberStart(
                        job.url.host, job.network, it
                    )
                }
            }
        }

        // A resumed or interrupted run does not measure how well a
        // number of connections performs. Nor does one in which the
        // user changed the number.
        if (
            task.resumedBytes == 0L && !task.interrupted &&
            !task.changedByHand && task.secondBytes == 0L &&
            task.rescues == 0
        ) {
            runCatching {
                learning.record(
                    job.url.host,
                    job.network,
                    if (transport >= 1) {
                        transport
                    } else {
                        job.decision.transport
                    },
                    result.dominantWorkers.coerceIn(1, 16),
                    result.bytes,
                    average(transferred),
                    task.retries.get(),
                    (transferred - job.started).coerceAtLeast(1L),
                    transport >= 1 && result.dominantShare >= 0.50
                )
            }
        }

        journal("PUBLISHED", "bytes=${result.bytes}")

        fun stamp(ms: Long) = if (ms < 0L) "--" else "$ms ms"

        return Outcome(
            url = job.order.url,
            published = true,
            discarded = false,
            stopped = false,
            message = if (job.order.expectedHash.isNotEmpty()) {
                "Completed • SHA-256 matched"
            } else {
                "Completed • Size checked"
            },
            details = "Downloads/Flux/$name" +
                if (task.secondBytes > 0L) {
                    "\nMobile data used: ${size(task.secondBytes)}"
                } else {
                    ""
                },
            name = name,
            report = common(job) +
                "\nTransfer average: " +
                "${size(average(transferred).toLong())}/s" +
                "\nPeak connections target: ${result.workers}" +
                "\nMost used connections: ${result.dominantWorkers}" +
                "\nTail splits: ${task.tailSplits.get()}" +
                "\nSlow ends requested again: ${task.rescuedEnds}" +
                "\nRollbacks: ${task.rollbacks}" +
                "\nRepeated bytes: ${size(
                    (
                        task.metrics.payloadBytes.get() -
                            (result.bytes - task.resumedBytes)
                        ).coerceAtLeast(0L)
                )}" +
                "\nFlushes: ${task.flushes} " +
                "(${task.flushMillis} ms)" +
                "\nStart: probe ${stamp(result.startupProbeMs)}, " +
                "first data ${stamp(result.startupFirstWorkerMs)}, " +
                "8 connections ${stamp(result.startupEightWorkersMs)}" +
                "\nType: ${integrity.signature}" +
                "\nChecking and saving: ${now - transferred} ms",
            sha256 = integrity.sha256,
            average = average(now),
            seconds = (now - job.started) / 1000.0,
            signal = job.link,
            signalRange = job.signalRange()
        )
    }

    /** Facts for Diagnostics. Never the address of the file. */
    private fun common(job: Job): String {

        val task = job.task

        return "Host: ${job.url.host}" +
            "\nNetwork: ${job.network}" +
            "\nProtocol: ${task.negotiatedProtocol}" +
            "\nSelection: ${job.decision.reason}" +
            "\nMode: ${task.mode}" +
            "\nExpected bytes: ${task.total}" +
            "\nReceived bytes: ${task.downloaded.get()}" +
            "\nContinued from: ${task.resumedBytes}" +
            "\nInterrupted: ${task.interrupted}" +
            "\nOver mobile data beside Wi-Fi: ${size(task.secondBytes)}" +
            (task.secondProblem?.let { " (ended: $it)" } ?: "") +
            "\nDirect saving: ${job.destination != null}" +
            "\nServer addresses: ${job.stats.addresses()}" +
            (job.addresses.report()?.let { "\nAddresses: $it" }
                ?: "") +
            "\nRequests: ${task.metrics.rangeRequests.get()}" +
            "\nRetries: ${task.retries.get()}" +
            task.retryReasons.entries
                .sortedByDescending { it.value }
                .joinToString("") { "\n  ${it.value} ${it.key}" } +
            "\nStalls: ${task.metrics.stalls.get()}" +
            "\n" + job.stats.report()
    }

    private fun failed(job: Job, e: Exception): Outcome {

        val task = job.task
        val url = job.order.url
        val stopped = task.isCancelled()

        runCatching { job.channel?.close() }
        job.channel = null

        if (
            !stopped && !task.interrupted &&
            (
                e is java.net.SocketTimeoutException ||
                    e is java.net.SocketException ||
                    e is java.io.EOFException
                )
        ) {
            runCatching {
                val transport = FluxProtocolAttribution
                    .learningTransport(task.negotiatedProtocol)

                if (transport >= 1) {
                    learning.failure(
                        job.url.host,
                        job.network,
                        transport,
                        job.decision.workers
                    )
                }
            }
        }

        if (task.differentVersions) learning.distrust(job.url.host)

        val discard = (stopped && job.discard) ||
            (e is FluxRejectedException &&
                task.downloaded.get() < VALUABLE)

        var kept = if (discard) null else partials.load(url)

        val cleaned = runCatching {

            // Without a journal the bytes can never be continued.
            if (kept == null && !unreadable(url)) {

                partials.discard(url)

                job.destination?.let { storage.discard(it) }
            }
        }

        if (discard && cleaned.isFailure) kept = partials.load(url)

        if (discard && cleaned.isSuccess) {
            orders.clear()
        } else {
            runCatching { orders.save(job.order, false) }
        }

        journal(
            "TRANSFER_ENDED",
            "cause=${e.javaClass.simpleName} stopped=$stopped " +
                "discard=$discard kept=${kept?.completed ?: 0L}"
        )

        val message = when {
            stopped && kept != null -> "Stopped; progress saved"
            stopped -> "Cancelled"
            else -> e.message ?: e.javaClass.simpleName
        }

        return Outcome(
            url = url,
            published = false,
            discarded = stopped && discard,
            stopped = stopped,
            message = message,
            details = when {
                cleaned.isFailure ->
                    "Some unfinished data could not be removed"

                kept == null -> "Download not completed"

                kept.missing.isEmpty() ->
                    "Fully downloaded but not saved to Downloads. " +
                        "Tap Resume Download to try again."

                else ->
                    "${size(kept.completed)} of ${size(kept.size)} " +
                        "saved. Tap Resume Download to continue."
            },
            name = job.named.name,
            report = common(job) +
                "\nFailure: ${e.javaClass.simpleName}" +
                "\nReason: $message"
        )
    }

    /** True if progress exists but its file cannot be opened now. */
    private fun unreadable(url: String): Boolean =
        partials.recorded().any { it.url == url } &&
            partials.entry(url) == null
}

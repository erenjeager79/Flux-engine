package com.flux.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.security.MessageDigest

class FluxLearning(
    private val context: Context
) {

    private companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000

        // Routes change more often than servers.
        const val ADDRESS_VALID_MS = DAY_MS

        // Another place has another signal.
        const val MOBILE_VALID_MS = DAY_MS

        // Older versions also stored the results of weak evenings.
        const val START = "start2"
        const val ADDRESS = "address2"
    }

    private val preferences =
        context.getSharedPreferences(
            "flux_intelligence_v5",
            Context.MODE_PRIVATE
        )

    init {
        // Once: afterwards none of these names exists.
        val old = preferences.all.keys.filter {
            it.startsWith("start.") || it.startsWith("address.")
        }

        if (old.isNotEmpty()) {
            preferences.edit()
                .also { edit -> old.forEach { edit.remove(it) } }
                .apply()
        }
    }

    // Expiry and validation rules live in FluxLearnRulesV2 (F1.1).
    // Success and failure timestamps are stored separately
    // ("$p.successTime" / "$p.failureTime") so that a failure can
    // never refresh the expiry of an older successful profile.
    // The legacy shared "$p.time" key is still read as the success
    // timestamp when no successTime key exists (migration), and is
    // still written on success for downgrade compatibility. It is
    // never written by failure().
    //
    // F1.4: expiry timestamps intentionally use wall clock (they
    // must survive reboot/deep-sleep); no durations are derived
    // from them, and rules clamp future stamps as invalid.

    fun network(): String {

        return runCatching {

            val manager =
                context.getSystemService(
                    Context.CONNECTIVITY_SERVICE
                ) as ConnectivityManager

            val active = manager.activeNetwork

            val caps =
                manager.getNetworkCapabilities(active)

            when {

                caps == null -> "unknown"

                caps.hasTransport(
                    NetworkCapabilities.TRANSPORT_VPN
                ) -> "vpn"

                caps.hasTransport(
                    NetworkCapabilities.TRANSPORT_WIFI
                ) -> "wifi"

                caps.hasTransport(
                    NetworkCapabilities.TRANSPORT_CELLULAR
                ) -> "mobile"

                caps.hasTransport(
                    NetworkCapabilities.TRANSPORT_ETHERNET
                ) -> "ethernet"

                else -> "other"
            }

        }.getOrDefault("unknown")
    }

    private fun prefix(
        host: String,
        network: String,
        transport: Int,
        workers: Int
    ): String {

        val value =
            "$host|$network|$transport|$workers"

        return MessageDigest
            .getInstance("SHA-256")
            .digest(value.toByteArray())
            .joinToString("") {
                "%02x".format(it.toInt() and 255)
            }
    }

    private fun rawState(
        host: String,
        network: String,
        transport: Int,
        workers: Int
    ): FluxLearnState {

        val p = prefix(
            host,
            network,
            transport,
            workers
        )

        var successTime =
            preferences.getLong("$p.successTime", 0L)

        if (successTime <= 0L) {

            // Legacy schema: one shared timestamp key.
            successTime =
                preferences.getLong("$p.time", 0L)
        }

        return FluxLearnState(
            successfulSamples =
                preferences.getInt("$p.count", 0),
            failedSamples =
                preferences.getInt("$p.fail", 0),
            speedBytesPerSecond =
                preferences.getFloat(
                    "$p.speed",
                    0f
                ).toDouble(),
            retries =
                preferences.getFloat(
                    "$p.retry",
                    0f
                ).toDouble(),
            lastSuccessMs = successTime,
            lastFailureMs =
                preferences.getLong("$p.failureTime", 0L)
        )
    }

    private fun read(
        host: String,
        network: String,
        transport: Int,
        workers: Int
    ): FluxProfile {

        val normalized = FluxLearnRulesV2.normalize(
            rawState(
                host,
                network,
                transport,
                workers
            ),
            System.currentTimeMillis()
        )

        return FluxProfile(
            transport,
            workers,
            normalized.speedBytesPerSecond,
            normalized.successfulSamples,
            normalized.failedSamples,
            normalized.retries
        )
    }

    /** [name] with a hash instead of the server's address. */
    private fun serverKey(
        host: String,
        network: String,
        name: String
    ): String = "$name." + prefix(host, network, 0, 0)

    /** Remembers the best start for Auto. See [FluxBestStart]. */
    fun rememberStart(host: String, network: String, workers: Int) {

        if (network != network()) return

        val key = serverKey(host, network, START)

        preferences.edit()
            .putInt("$key.workers", workers)
            .putLong("$key.time", System.currentTimeMillis())
            .apply()
    }

    private fun bestStart(host: String, network: String): Int? {

        val key = serverKey(host, network, START)

        val now = System.currentTimeMillis()
        val stored = preferences.getLong("$key.time", 0L)

        if (network == "mobile" && now - stored > MOBILE_VALID_MS) {
            return null
        }

        return FluxBestStart.valid(
            preferences.getInt("$key.workers", 0), stored, now
        )
    }

    /** With how many connections Auto begins after a network change. */
    fun startAfterChange(host: String, network: String): Int =
        bestStart(host, network) ?: 4

    /** Remembers which kind of address was clearly faster. */
    fun rememberAddress(host: String, network: String, isIpv6: Boolean) {

        // The routes of mobile data change with the place and the hour.
        if (network == "mobile" || network != network()) return

        val key = serverKey(host, network, ADDRESS)

        preferences.edit()
            .putBoolean("$key.six", isIpv6)
            .putLong("$key.time", System.currentTimeMillis())
            .apply()
    }

    /** True for IPv6, or null if nothing is known. */
    fun fasterAddress(host: String, network: String): Boolean? {

        val key = serverKey(host, network, ADDRESS)
        val age = System.currentTimeMillis() -
            preferences.getLong("$key.time", 0L)

        return if (age in 0L..ADDRESS_VALID_MS) {
            preferences.getBoolean("$key.six", true)
        } else {
            null
        }
    }

    /**
     * The server sent different files for one address. Without a tag
     * only one connection is used there from now on.
     */
    fun distrust(host: String) {
        preferences.edit()
            .putLong(
                serverKey(host, "", "distrust"),
                System.currentTimeMillis()
            )
            .apply()
    }

    fun trusts(host: String): Boolean {

        val since = preferences.getLong(
            serverKey(host, "", "distrust"), 0L
        )

        return since == 0L ||
            System.currentTimeMillis() - since > FluxBestStart.VALID_MS
    }

    fun decide(
        host: String,
        network: String,
        requestedTransport: Int,
        requestedWorkers: Int,
        maximumAutoWorkers: Int = 16
    ): FluxDecision {

        val profiles = mutableListOf<FluxProfile>()

        for (transport in listOf(1, 2)) {

            for (workers in 1..16) {

                // Round 12: Auto previously never even
                // built profiles above 8 workers, so the
                // policy could not learn/select 9-16 for
                // a host (settings ceiling default is 16).
                // Profiles are only selectable with real
                // samples (FluxPolicy), so cold hosts
                // still start at the default.

                profiles.add(
                    read(
                        host,
                        network,
                        transport,
                        workers
                    )
                )
            }
        }

        val decision = FluxPolicy.choose(
            profiles,
            requestedTransport,
            requestedWorkers,
            maximumAutoWorkers
        )

        val start = bestStart(host, network)
            .takeIf { requestedWorkers == 0 }
            ?: return decision

        return decision.copy(
            workers = minOf(start, maximumAutoWorkers.coerceIn(1, 16)),
            reason = "Best start of the last download from this server"
        )
    }

    @Synchronized
    fun record(
        host: String,
        network: String,
        transport: Int,
        workers: Int,
        bytes: Long,
        speed: Double,
        retries: Int,
        elapsedMs: Long,
        attributionValid: Boolean
    ) {

        if (
            bytes < 8_000_000L ||
            workers !in 1..16 ||
            !speed.isFinite() ||
            speed <= 0.0 ||
            retries < 0
        ) return

        if (network != network()) return

        val key = prefix(
            host,
            network,
            transport,
            workers
        )

        // The sole call site is MainActivity's post-verification,
        // post-publication success path, hence verified/published.
        // Worker attribution is the caller's dominant-productive
        // determination (F1.2): workers here is that dominant
        // count and attributionValid reports majority byte share.
        val observation = FluxLearnObservation(
            usefulBytes = bytes,
            elapsedMs = elapsedMs,
            speedBytesPerSecond = speed,
            retries = retries,
            verified = true,
            published = true,
            speedLimited = false,
            networkUnchanged = true,
            attributionValid = attributionValid
        )

        val updated = FluxLearnRulesV2.success(
            rawState(
                host,
                network,
                transport,
                workers
            ),
            observation,
            System.currentTimeMillis()
        )

        preferences.edit()
            .putFloat(
                "$key.speed",
                updated.speedBytesPerSecond.toFloat()
            )
            .putFloat(
                "$key.retry",
                updated.retries.toFloat()
            )
            .putInt(
                "$key.count",
                updated.successfulSamples
            )
            .putInt(
                "$key.fail",
                updated.failedSamples
            )
            .putLong(
                "$key.successTime",
                updated.lastSuccessMs
            )
            .putLong(
                "$key.failureTime",
                updated.lastFailureMs
            )
            .putLong(
                "$key.time",
                updated.lastSuccessMs
            )
            .apply()
    }

    @Synchronized
    fun failure(
        host: String,
        network: String,
        transport: Int,
        workers: Int
    ) {

        if (workers !in 1..16) return

        val key = prefix(
            host,
            network,
            transport,
            workers
        )

        val updated = FluxLearnRulesV2.failure(
            rawState(
                host,
                network,
                transport,
                workers
            ),
            System.currentTimeMillis()
        )

        // Only failure evidence is written. Speed, sample count,
        // retry average and both success timestamps (including the
        // legacy shared "$key.time") are deliberately untouched, so
        // this failure cannot resurrect expired success evidence.
        preferences.edit()
            .putInt(
                "$key.fail",
                updated.failedSamples
            )
            .putLong(
                "$key.failureTime",
                updated.lastFailureMs
            )
            .apply()
    }

    fun clear() {
        preferences.edit().clear().apply()
    }
}

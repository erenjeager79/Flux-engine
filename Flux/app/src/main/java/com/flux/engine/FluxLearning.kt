package com.flux.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.security.MessageDigest

class FluxLearning(
    private val context: Context
) {

    private val preferences =
        context.getSharedPreferences(
            "flux_intelligence_v5",
            Context.MODE_PRIVATE
        )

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

        return FluxPolicy.choose(
            profiles,
            requestedTransport,
            requestedWorkers,
            maximumAutoWorkers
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

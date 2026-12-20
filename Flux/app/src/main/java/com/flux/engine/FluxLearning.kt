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

    private val lifetime =
        7L * 24 * 60 * 60 * 1000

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

    private fun read(
        host: String,
        network: String,
        transport: Int,
        workers: Int
    ): FluxProfile {

        val p = prefix(
            host,
            network,
            transport,
            workers
        )

        val timestamp =
            preferences.getLong("$p.time", 0L)

        if (
            timestamp <= 0L ||
            System.currentTimeMillis() - timestamp >
            lifetime
        ) {
            return FluxProfile(
                transport,
                workers,
                0.0,
                0,
                0,
                0.0
            )
        }

        return FluxProfile(
            transport,
            workers,
            preferences.getFloat(
                "$p.speed",
                0f
            ).toDouble(),
            preferences.getInt("$p.count", 0),
            preferences.getInt("$p.fail", 0),
            preferences.getFloat(
                "$p.retry",
                0f
            ).toDouble()
        )
    }

    fun decide(
        host: String,
        network: String,
        requestedTransport: Int,
        requestedWorkers: Int
    ): FluxDecision {

        val profiles = mutableListOf<FluxProfile>()

        for (transport in listOf(1, 2)) {

            for (workers in 1..16) {

                // Auto is limited to eight workers.
                if (
                    requestedWorkers == 0 &&
                    workers > 8
                ) continue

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
            requestedWorkers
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
        retries: Int
    ) {

        if (
            bytes < 8_000_000L ||
            workers !in 1..16 ||
            speed <= 0.0
        ) return

        if (network != network()) return

        val old = read(
            host,
            network,
            transport,
            workers
        )

        val key = prefix(
            host,
            network,
            transport,
            workers
        )

        val alpha = when {
            old.samples == 0 -> 1.0
            old.samples < 4 -> 0.40
            else -> 0.22
        }

        val average =
            old.speed * (1.0 - alpha) +
            speed * alpha

        val retryAverage =
            old.retries * (1.0 - alpha) +
            retries * alpha

        preferences.edit()
            .putFloat(
                "$key.speed",
                average.toFloat()
            )
            .putFloat(
                "$key.retry",
                retryAverage.toFloat()
            )
            .putInt(
                "$key.count",
                (old.samples + 1)
                    .coerceAtMost(100)
            )
            .putInt(
                "$key.fail",
                (old.failures - 1)
                    .coerceAtLeast(0)
            )
            .putLong(
                "$key.time",
                System.currentTimeMillis()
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

        val old = read(
            host,
            network,
            transport,
            workers
        )

        val key = prefix(
            host,
            network,
            transport,
            workers
        )

        preferences.edit()
            .putInt(
                "$key.fail",
                (old.failures + 1)
                    .coerceAtMost(20)
            )
            .putLong(
                "$key.time",
                System.currentTimeMillis()
            )
            .apply()
    }

    fun clear() {
        preferences.edit().clear().apply()
    }
}

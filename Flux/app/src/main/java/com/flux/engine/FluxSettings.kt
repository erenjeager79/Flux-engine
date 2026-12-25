package com.flux.engine

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * F5.3 settings (P16 SS11): reference model verbatim,
 * persisted via DataStore Preferences.
 *
 * Ceiling semantics (SS11): [maximumAutoWorkers] is a
 * user-permitted CEILING, not a startup configuration —
 * runtime budgets and AUTO selection may choose fewer
 * workers, never more than the ceiling. Likewise
 * [globalLimitBytesPerSecond] is a ceiling (null =
 * unlimited); the coordinated token-bucket authority that
 * enforces it lands in F5.6, and limited transfers must
 * not contaminate AUTO learning (SS12).
 *
 * Cronet transport is modeled but NOT exposed as
 * functional before the transport exists (SS11).
 */
enum class FluxTransportPreference {
    AUTO,
    HTTP_1_1,
    NEGOTIATED,
    CRONET_EXPERIMENTAL
}

data class FluxSettings(

    val automaticPerformance: Boolean = true,

    val requestedWorkers: Int = 0,

    val maximumAutoWorkers: Int = 16,

    val simultaneousDownloads: Int = 1,

    val wifiOnly: Boolean = false,

    // Compares 8 and 16 workers once in each large download.
    val compareWorkers: Boolean = false,

    // Downloads over Wi-Fi and mobile data at the same time. Costs
    // mobile data, so only the user turns it on.
    val mobileDataToo: Boolean = false,

    val learningEnabled: Boolean = true,

    val retryEnabled: Boolean = true,

    val globalLimitBytesPerSecond: Long? = null,

    val transport: FluxTransportPreference =
        FluxTransportPreference.AUTO

) {

    init {

        require(
            requestedWorkers in
                setOf(0, 1, 2, 4, 8, 16)
        )

        require(maximumAutoWorkers in 1..16)

        require(simultaneousDownloads >= 1)

        require(
            globalLimitBytesPerSecond == null ||
                globalLimitBytesPerSecond > 0L
        )

    }

    /**
     * Applies the workers ceiling to an AUTO/requested
     * choice. The ceiling bounds actual configuration;
     * it never raises it.
     */
    fun effectiveWorkers(choice: Int): Int {

        val wanted = choice.coerceAtLeast(1)
        return minOf(wanted, maximumAutoWorkers)
    }

    /** True when a global throughput ceiling is set. */
    fun hasGlobalLimit(): Boolean =
        globalLimitBytesPerSecond != null
}

/**
 * Tolerant Preferences <-> [FluxSettings] codec. Invalid
 * persisted values (partial writes, future schema drift,
 * manual corruption) fall back to safe defaults instead
 * of crashing startup — settings must fail soft, unlike
 * transfer metadata which fails closed.
 */
object FluxSettingsCodec {

    private val KEY_AUTOMATIC_PERFORMANCE =
        booleanPreferencesKey("automatic_performance")
    private val KEY_REQUESTED_WORKERS =
        intPreferencesKey("requested_workers")
    private val KEY_MAX_AUTO_WORKERS =
        intPreferencesKey("maximum_auto_workers")
    private val KEY_SIMULTANEOUS =
        intPreferencesKey("simultaneous_downloads")
    private val KEY_WIFI_ONLY =
        booleanPreferencesKey("wifi_only")

    private val KEY_COMPARE_WORKERS =
        booleanPreferencesKey("compare_workers")
    private val KEY_MOBILE_DATA_TOO =
        booleanPreferencesKey("mobile_data_too")
    private val KEY_LEARNING_ENABLED =
        booleanPreferencesKey("learning_enabled")
    private val KEY_RETRY_ENABLED =
        booleanPreferencesKey("retry_enabled")
    private val KEY_GLOBAL_LIMIT =
        longPreferencesKey("global_limit_bps")
    private val KEY_TRANSPORT =
        stringPreferencesKey("transport")

    fun fromPreferences(prefs: Preferences): FluxSettings {

        val defaults = FluxSettings()

        val requested = prefs[KEY_REQUESTED_WORKERS]
        val maxAuto = prefs[KEY_MAX_AUTO_WORKERS]
        val simultaneous = prefs[KEY_SIMULTANEOUS]
        val limit = prefs[KEY_GLOBAL_LIMIT]
        val transportName = prefs[KEY_TRANSPORT]

        return FluxSettings(

            automaticPerformance =
                prefs[KEY_AUTOMATIC_PERFORMANCE]
                    ?: defaults.automaticPerformance,

            requestedWorkers =
                if (requested != null &&
                    requested in setOf(0, 1, 2, 4, 8, 16)
                ) {
                    requested
                } else {
                    defaults.requestedWorkers
                },

            maximumAutoWorkers =
                if (maxAuto != null && maxAuto in 1..16) {
                    maxAuto
                } else {
                    defaults.maximumAutoWorkers
                },

            simultaneousDownloads =
                if (simultaneous != null &&
                    simultaneous >= 1
                ) {
                    simultaneous
                } else {
                    defaults.simultaneousDownloads
                },

            wifiOnly =
                prefs[KEY_WIFI_ONLY] ?: defaults.wifiOnly,

            compareWorkers =
                prefs[KEY_COMPARE_WORKERS]
                    ?: defaults.compareWorkers,

            mobileDataToo =
                prefs[KEY_MOBILE_DATA_TOO]
                    ?: defaults.mobileDataToo,

            learningEnabled =
                prefs[KEY_LEARNING_ENABLED]
                    ?: defaults.learningEnabled,

            retryEnabled =
                prefs[KEY_RETRY_ENABLED]
                    ?: defaults.retryEnabled,

            globalLimitBytesPerSecond =
                if (limit != null && limit > 0L) {
                    limit
                } else {
                    null
                },

            transport =
                FluxTransportPreference.values()
                    .firstOrNull {
                        it.name == transportName
                    }
                    ?: defaults.transport
        )
    }

    fun writeSettings(
        prefs: MutablePreferences,
        settings: FluxSettings
    ) {

        prefs[KEY_AUTOMATIC_PERFORMANCE] =
            settings.automaticPerformance
        prefs[KEY_REQUESTED_WORKERS] =
            settings.requestedWorkers
        prefs[KEY_MAX_AUTO_WORKERS] =
            settings.maximumAutoWorkers
        prefs[KEY_SIMULTANEOUS] =
            settings.simultaneousDownloads
        prefs[KEY_WIFI_ONLY] = settings.wifiOnly
        prefs[KEY_COMPARE_WORKERS] = settings.compareWorkers
        prefs[KEY_MOBILE_DATA_TOO] = settings.mobileDataToo
        prefs[KEY_LEARNING_ENABLED] =
            settings.learningEnabled
        prefs[KEY_RETRY_ENABLED] = settings.retryEnabled

        val limit = settings.globalLimitBytesPerSecond
        if (limit != null) {
            prefs[KEY_GLOBAL_LIMIT] = limit
        } else {
            prefs.remove(KEY_GLOBAL_LIMIT)
        }

        prefs[KEY_TRANSPORT] = settings.transport.name
    }
}

/** Convenience top-level form of the codec writer. */
fun MutablePreferences.writeSettings(settings: FluxSettings) {

    FluxSettingsCodec.writeSettings(this, settings)
}

private val Context.fluxSettingsDataStore:
    DataStore<Preferences> by preferencesDataStore(
        name = "flux_settings"
    )

/**
 * Persisted settings access (P16 SS11). The store exposes
 * an observable settings flow and validated updates; it
 * performs no other side effects (learning reset remains
 * owned by FluxLearning and is invoked by the settings UI
 * when it lands).
 */
class FluxSettingsStore(
    private val dataStore: DataStore<Preferences>
) {

    val settings: Flow<FluxSettings> =
        dataStore.data.map { prefs ->
            FluxSettingsCodec.fromPreferences(prefs)
        }

    suspend fun update(
        transform: (FluxSettings) -> FluxSettings
    ) {

        dataStore.edit { prefs ->

            val current =
                FluxSettingsCodec.fromPreferences(prefs)
            prefs.writeSettings(transform(current))
        }
    }

    suspend fun set(settings: FluxSettings) {

        dataStore.edit { prefs ->
            prefs.writeSettings(settings)
        }
    }

    companion object {

        fun create(context: Context): FluxSettingsStore =
            FluxSettingsStore(
                context.applicationContext
                    .fluxSettingsDataStore
            )
    }
}

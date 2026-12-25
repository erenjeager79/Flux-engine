package com.flux.engine

import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F5.3 settings (P16 SS11): reference-model validation,
 * ceiling semantics distinct from actual configuration,
 * and tolerant codec behavior (defaults, roundtrip, and
 * garbage-in fallback instead of startup crashes).
 */
class FluxSettingsTest {

    @Test
    fun defaultsAreValid() {

        val settings = FluxSettings()

        assertTrue(settings.automaticPerformance)
        assertEquals(0, settings.requestedWorkers)
        assertEquals(16, settings.maximumAutoWorkers)
        assertEquals(1, settings.simultaneousDownloads)
        assertFalse(settings.wifiOnly)
        assertTrue(settings.learningEnabled)
        assertTrue(settings.retryEnabled)
        assertNull(settings.globalLimitBytesPerSecond)
        assertEquals(
            FluxTransportPreference.AUTO,
            settings.transport
        )
    }

    @Test
    fun invalidRequestedWorkersRejected() {

        assertThrows(IllegalArgumentException::class.java) {
            FluxSettings(requestedWorkers = 3)
        }
        assertThrows(IllegalArgumentException::class.java) {
            FluxSettings(requestedWorkers = -2)
        }
    }

    @Test
    fun invalidCeilingsRejected() {

        assertThrows(IllegalArgumentException::class.java) {
            FluxSettings(maximumAutoWorkers = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            FluxSettings(maximumAutoWorkers = 17)
        }
        assertThrows(IllegalArgumentException::class.java) {
            FluxSettings(simultaneousDownloads = 0)
        }
    }

    @Test
    fun invalidLimitRejectedUnlimitedAllowed() {

        assertThrows(IllegalArgumentException::class.java) {
            FluxSettings(globalLimitBytesPerSecond = 0L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            FluxSettings(globalLimitBytesPerSecond = -1L)
        }

        val unlimited = FluxSettings()
        assertFalse(unlimited.hasGlobalLimit())

        val limited = FluxSettings(
            globalLimitBytesPerSecond = 1_048_576L
        )
        assertTrue(limited.hasGlobalLimit())
    }

    @Test
    fun ceilingBoundsButNeverRaisesWorkers() {

        val settings = FluxSettings(maximumAutoWorkers = 8)

        // Ceiling caps AUTO's ambition...
        assertEquals(8, settings.effectiveWorkers(16))
        // ...but never inflates a smaller actual choice.
        assertEquals(2, settings.effectiveWorkers(2))
        assertEquals(1, settings.effectiveWorkers(0))
    }

    @Test
    fun codecDefaultsFromEmptyPreferences() {

        assertEquals(
            FluxSettings(),
            FluxSettingsCodec.fromPreferences(
                emptyPreferences()
            )
        )
    }

    @Test
    fun codecRoundtripPreservesAllFields() {

        val original = FluxSettings(

            automaticPerformance = false,
            requestedWorkers = 4,
            maximumAutoWorkers = 8,
            simultaneousDownloads = 3,
            wifiOnly = true,
            learningEnabled = false,
            retryEnabled = false,
            globalLimitBytesPerSecond = 2_097_152L,
            transport = FluxTransportPreference.HTTP_1_1
        )

        val prefs = emptyPreferences().toMutablePreferences()
        prefs.writeSettings(original)

        assertEquals(
            original,
            FluxSettingsCodec.fromPreferences(prefs)
        )
    }

    @Test
    fun codecFallsBackOnCorruptValues() {

        val prefs = emptyPreferences().toMutablePreferences()
        prefs[intPreferencesKey("requested_workers")] = 3
        prefs[intPreferencesKey("maximum_auto_workers")] = 99
        prefs[intPreferencesKey("simultaneous_downloads")] = 0
        prefs[longPreferencesKey("global_limit_bps")] = -5L
        prefs[stringPreferencesKey("transport")] = "BOGUS"

        val decoded = FluxSettingsCodec.fromPreferences(prefs)

        assertEquals(
            FluxSettings(),
            decoded
        )
    }

    @Test
    fun mobileDataIsOnlyUsedAfterTheUserAllowedIt() {

        assertFalse(FluxSettings().mobileDataToo)
        assertFalse(
            FluxSettingsCodec.fromPreferences(emptyPreferences())
                .mobileDataToo
        )

        val stored = emptyPreferences().toMutablePreferences()

        stored.writeSettings(FluxSettings(mobileDataToo = true))

        assertTrue(FluxSettingsCodec.fromPreferences(stored).mobileDataToo)
    }
}
